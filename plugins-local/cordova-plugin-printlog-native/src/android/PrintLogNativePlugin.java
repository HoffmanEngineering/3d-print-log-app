package com.hoffmanengineering.printlog;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.provider.Settings;
import android.util.Log;
import android.view.HapticFeedbackConstants;
import android.webkit.WebView;

import androidx.core.content.ContextCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import com.google.android.gms.tasks.Tasks;
import com.google.firebase.messaging.FirebaseMessaging;

import org.apache.cordova.CordovaPlugin;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Bridges the remotely-loaded Angular app to native push and NFC tag reading.
 *
 * The WebView navigates to https://www.3dprintlog.com, after which cordova.js is gone and
 * the page cannot call plugins the normal way. WebViewCompat.addWebMessageListener gives a
 * channel back, and unlike addJavascriptInterface it takes an explicit origin allowlist —
 * which matters because config.xml also permits navigation to Auth0 and Google, and
 * patch_auth_custom_tab.js deliberately leaves some Auth0 URLs in this WebView.
 *
 * Notification handling is deliberately absent. See
 * docs/superpowers/notes/2026-08-28-firebasex-receiver-contract.md: because this page never
 * registers a firebasex JS callback, hasNotificationsCallback() is permanently false, so the
 * plugin posts every notification itself — foreground included — on the channel_id the API
 * sets. Posting one here too would double every notification.
 */
public class PrintLogNativePlugin extends CordovaPlugin implements PrintLogBridgeRouter.Actions {

    private static final String TAG = "PrintLogNative";

    /**
     * Exactly one origin. Never Auth0, never Google: those pages must not be able to
     * register devices or read anything from this bridge.
     */
    private static final Set<String> ALLOWED_ORIGINS =
            Collections.singleton("https://www.3dprintlog.com");

    private static final String BRIDGE_OBJECT = "PrintLogNativeHost";

    /** Off/on pairs in ms for the read-tag buzz: two 50 ms pulses, 70 ms apart. */
    private static final long[] SCAN_BUZZ_TIMINGS_MS = {0, 50, 70, 50};
    private static final int[] SCAN_BUZZ_AMPLITUDES = {0, 255, 0, 255};

    /** FCM data keys, set by the API's PushDispatchService. */
    private static final String KEY_NOTIFICATION_ID = "notificationId";
    private static final String KEY_PRINT_ID = "printId";

    private static final int HTTP_TIMEOUT_MS = 15000;
    private static final long TOKEN_TIMEOUT_SECONDS = 10;

    private PrintLogBridgeRouter router;

    /**
     * The tap waiting to be claimed. Atomic because it is written from the Android main
     * thread (intent callbacks) and read from the Cordova thread pool (bridge requests).
     * A cold-start tap has to survive here until Angular has booted on the remote origin
     * and asks for it — seconds, not milliseconds.
     */
    private final AtomicReference<Bundle> pendingTap = new AtomicReference<>(null);

    private static final int PERMISSION_REQUEST_CODE = 0;

    /**
     * How long to hold a bridge request open while the system permission dialog is up. Long
     * enough for a user who reads it, short enough that a forgotten dialog cannot pin a
     * thread-pool thread for the life of the process.
     */
    private static final long PERMISSION_TIMEOUT_SECONDS = 120;

    /** The bridge request currently waiting on the permission dialog, if any. */
    private final AtomicReference<CountDownLatch> permissionAnswer = new AtomicReference<>(null);

    // ---- NFC tag reading ----
    //
    // The page holds a reading session (startTagReading .. stopTagReading) while a screen is
    // listening for tags. Reader mode is on only while that session is open, NFC is on and the
    // activity is resumed: enableReaderMode requires a resumed activity, and it pauses card
    // emulation (tap-to-pay) for as long as it is on.

    /** Time one tag gets for its memory read. */
    private static final long TAG_READ_BUDGET_MS = 1500;
    /** More params than any known scheme uses; a config past it is not ours. */
    private static final int MAX_PARAMS = 16;
    private static final int READER_FLAGS = NfcAdapter.FLAG_READER_NFC_A
            | NfcAdapter.FLAG_READER_NFC_B
            | NfcAdapter.FLAG_READER_NFC_F
            | NfcAdapter.FLAG_READER_NFC_V
            | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK
            // Dropped tags (payment cards, phones) must make no sound. The haptic is the only
            // feedback, and it fires only for a tag we keep.
            | NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS;

    /** Whether the page has an open reading session. UI thread only. */
    private boolean tagReading;

    /**
     * Bumped on every start and stop. Each reader callback carries the value it was enabled
     * under, so a read still in flight on a binder thread when one screen hands over to the
     * next is dropped instead of landing in the new session. UI thread only.
     */
    private int readSession;

    /** Whether the activity is between onResume and onPause. UI thread only. */
    private boolean resumed;

    /** The latest tag read, as {uid, tech, techs, classicUnsupported?, memory?}. Written on a binder thread, claimed on the UI thread. */
    private final AtomicReference<JSONObject> latestTag = new AtomicReference<>(null);

    /**
     * The tag behind the latest read, kept for writeTag. Unlike latestTag it survives
     * consumeTag, because the page writes only after it has claimed and looked up the read.
     * Cleared when a session starts or stops, so a write never reaches a tag from another screen.
     */
    private final AtomicReference<WritableTag> writableTag = new AtomicReference<>(null);

    /** Set while a write is talking to the tag; reads arriving meanwhile are dropped. */
    private final AtomicBoolean writing = new AtomicBoolean(false);

    private static final class WritableTag {
        final Tag tag;
        final String uid;

        WritableTag(Tag tag, String uid) {
            this.tag = tag;
            this.uid = uid;
        }
    }

    // The session's vetted reader config; null reads the UID only (no config, or a hostile one).
    private volatile List<ReaderFormat> readerFormats = null;

    /**
     * Turning NFC on or off from the Quick Settings shade does not pause the activity, so
     * onResume alone would miss it. Registered while a session is open and the app is in front.
     */
    private BroadcastReceiver nfcStateReceiver;

    @Override
    protected void pluginInitialize() {
        router = new PrintLogBridgeRouter(this);

        // Cold start: the launch intent carries the tap payload, because
        // OnNotificationReceiverActivity copies it onto the launch intent before finishing.
        capturePendingTap(cordova.getActivity().getIntent());

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            // No safe fallback exists. addJavascriptInterface has no origin allowlist, so it
            // would expose this bridge to Auth0 and Google pages too. Push stays unavailable
            // rather than opening a broader interface to a remote origin.
            Log.w(TAG, "WEB_MESSAGE_LISTENER unsupported; the native bridge stays off.");
            return;
        }

        final WebView view = (WebView) this.webView.getView();

        WebViewCompat.addWebMessageListener(
                view, BRIDGE_OBJECT, ALLOWED_ORIGINS,
                (v, message, sourceOrigin, isMainFrame, replyProxy) -> {
                    // Sub-frames on the app origin (ads, embeds) must not reach native.
                    if (!isMainFrame) {
                        return;
                    }

                    final String data = message.getData();

                    // NFC actions run right here, on the UI thread, in the order the page
                    // posted them. See PrintLogBridgeRouter.UI_THREAD_ACTIONS.
                    if (PrintLogBridgeRouter.isUiThreadAction(data)) {
                        replyProxy.postMessage(router.handle(data));
                        return;
                    }

                    // Off the UI thread: registerForPush makes a network call.
                    cordova.getThreadPool().execute(
                            () -> replyProxy.postMessage(router.handle(data)));
                });
    }

    /** Warm start: the app was already running and the tap re-launched it. */
    @Override
    public void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        capturePendingTap(intent);
    }

    private void capturePendingTap(Intent intent) {
        if (intent == null) {
            return;
        }

        Bundle extras = intent.getExtras();
        if (extras == null) {
            return;
        }

        // notificationId, not the "tap" key, is what identifies a tap.
        //
        // A message carrying an FCM `notification` block is handled by the system tray
        // whenever the app is backgrounded or not running: onMessageReceived is never
        // called, the SDK posts the card, and the tap launches this activity with the `data`
        // map as raw extras. OnNotificationReceiverActivity — the only thing that adds
        // "tap" — never runs on that path, which is the common one for a print that
        // finishes while the phone is in a pocket. Keying off "tap" therefore dropped every
        // tray tap on the floor.
        //
        // Both paths carry notificationId, because the API puts it in `data` and both the
        // tray and the plugin copy `data` onto the launch intent verbatim. Nothing else that
        // reaches us — the launcher icon, an OAuth callback — carries it.
        if (extras.getString(KEY_NOTIFICATION_ID) == null) {
            return;
        }

        pendingTap.set(extras);

        // The page may already be loaded, in which case nothing is going to ask us for this
        // tap on its own: the app's `resume` event does not exist on the remote origin.
        notifyPendingTap();
    }

    /**
     * The page injects nothing itself; native evaluates the shim into the page once it has
     * finished loading the allowed origin. Cordova calls this for every page load.
     */
    @Override
    public Object onMessage(String id, Object data) {
        if ("onPageFinished".equals(id) && data instanceof String) {
            String url = (String) data;
            // Any full page load ends a reading session. The page that opened it is gone, so
            // nothing would claim its tags, and reader mode would keep swallowing taps (and
            // tap-to-pay) with no screen listening. Angular route changes are pushState
            // navigations and never reach here.
            stopTagReading();

            for (String origin : ALLOWED_ORIGINS) {
                if (url.startsWith(origin + "/") || url.equals(origin)) {
                    injectShim();
                    break;
                }
            }
        }
        return null;
    }

    /**
     * The shim is shipped as an asset rather than a generated Java string constant, so
     * plugins-local/.../www/printlog-native.js stays the single source of truth — the same
     * file test/bridge_contract.test.js executes.
     */
    private static final String SHIM_ASSET = "www/printlog-native.js";

    private String shimSource;

    private void injectShim() {
        final String source = shimSource();
        if (source == null) {
            return;
        }

        // The shim reads its starting values off the host object, but a WebMessageListener
        // host exposes only postMessage/addEventListener — nothing native can hang a property
        // on. Left to itself the page therefore always began at "default", so Settings
        // reported notifications as disabled even for a user who had granted them, until
        // something called requestPushPermission. Seed the real values at injection instead.
        final String script = source
                + ";(function (b) { if (!b) { return; }"
                + " b.pushPermission = " + JSONObject.quote(currentPermission()) + ";"
                + " b.appVersion = " + JSONObject.quote(appVersion()) + ";"
                + " })(window.PrintLogNative);";

        cordova.getActivity().runOnUiThread(() -> {
            WebView view = (WebView) webView.getView();
            view.evaluateJavascript(script, null);
        });
    }

    /**
     * Tell the page a tap is waiting. Safe to call before the shim is injected: the guard
     * makes it a no-op, and the cold-start path drains the tap when Angular boots instead.
     */
    private void notifyPendingTap() {
        cordova.getActivity().runOnUiThread(() -> {
            WebView view = (WebView) webView.getView();
            view.evaluateJavascript(
                    "window.PrintLogNative && window.PrintLogNative.signalPendingTap();",
                    null);
        });
    }

    private String shimSource() {
        if (shimSource != null) {
            return shimSource;
        }

        try (InputStream in = cordova.getActivity().getAssets().open(SHIM_ASSET)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            shimSource = out.toString(StandardCharsets.UTF_8.name());
            return shimSource;
        } catch (Exception e) {
            Log.e(TAG, "Could not read the bridge shim; the native bridge stays off.", e);
            return null;
        }
    }

    // ---- PrintLogBridgeRouter.Actions ----

    @Override
    public String requestPushPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            // Before Android 13 notifications need no runtime permission.
            return "granted";
        }

        if (hasNotificationPermission()) {
            return "granted";
        }

        // Wait for Android's answer rather than returning "default" immediately. Returning
        // early made the first tap of "Enable Notifications" always report failure: the page
        // cached "default" while the user was still looking at the system dialog, so Settings
        // kept offering to enable something that had in fact just been granted, and only a
        // second tap — which re-read the now-granted state — appeared to work.
        //
        // Blocking is safe here: bridge requests run on cordova.getThreadPool(), never the UI
        // thread, and registerForPush already performs network I/O on it.
        final CountDownLatch answered = new CountDownLatch(1);
        permissionAnswer.set(answered);

        try {
            cordova.requestPermission(this, PERMISSION_REQUEST_CODE, Manifest.permission.POST_NOTIFICATIONS);

            if (!answered.await(PERMISSION_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                // The user walked away from the dialog. Report what is true right now rather
                // than inventing a denial; the next call re-reads it anyway.
                return hasNotificationPermission() ? "granted" : "default";
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return hasNotificationPermission() ? "granted" : "default";
        } finally {
            permissionAnswer.compareAndSet(answered, null);
        }

        return hasNotificationPermission() ? "granted" : "denied";
    }

    /**
     * Cordova delivers the permission dialog's outcome here. The grant state itself is read
     * back from the system rather than from grantResults, so there is one source of truth.
     */
    @Override
    public void onRequestPermissionResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == PERMISSION_REQUEST_CODE) {
            CountDownLatch waiting = permissionAnswer.getAndSet(null);
            if (waiting != null) {
                waiting.countDown();
            }
        }
    }

    /** The page-facing spelling of the current notification permission. */
    private String currentPermission() {
        return hasNotificationPermission() ? "granted" : "default";
    }

    private boolean hasNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return true;
        }
        return ContextCompat.checkSelfPermission(
                cordova.getActivity(), Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public boolean registerForPush(String bearerToken) {
        String apiUrl = apiBaseUrl();
        if (apiUrl == null) {
            return false;
        }

        String fcmToken = currentFcmToken();
        if (fcmToken == null) {
            return false;
        }

        JSONObject body = new JSONObject();
        try {
            body.put("token", fcmToken);
            body.put("platform", 1); // DevicePlatform.Android
            body.put("appVersion", appVersion());
        } catch (Exception e) {
            return false;
        }

        return send(apiUrl + "/api/devices", "POST", body.toString(), bearerToken);
    }

    @Override
    public boolean unregisterForPush(String bearerToken) {
        String apiUrl = apiBaseUrl();
        if (apiUrl == null) {
            return false;
        }

        String fcmToken = currentFcmToken();
        if (fcmToken == null) {
            return false;
        }

        String encoded;
        try {
            encoded = URLEncoder.encode(fcmToken, StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return false;
        }

        return send(apiUrl + "/api/devices/" + encoded, "DELETE", null, bearerToken);
    }

    @Override
    public JSONObject consumePendingTap() {
        // getAndSet, not get-then-clear: the tap is claimed exactly once, so a second call
        // (a resume racing the boot-time call) cannot route the user twice.
        Bundle tap = pendingTap.getAndSet(null);
        if (tap == null) {
            return null;
        }

        try {
            JSONObject json = new JSONObject();
            json.put(KEY_NOTIFICATION_ID, tap.getString(KEY_NOTIFICATION_ID));
            // Raw string. The shim validates it is a plain positive integer before anything
            // acts on it — see printlog-native.js normalizeTap.
            json.put(KEY_PRINT_ID, tap.getString(KEY_PRINT_ID));
            return json;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public String nfcStatus() {
        NfcAdapter adapter = nfcAdapter();
        if (adapter == null) {
            return "unsupported";
        }
        // A backstop for the state receiver: whenever the page asks, bring reader mode in line
        // with what it is about to be told.
        if (tagReading) {
            applyReaderMode();
        }
        return adapter.isEnabled() ? "ready" : "off";
    }

    @Override
    public String startTagReading(JSONObject config) {
        // A tag left over from an earlier session belongs to a screen that is gone.
        readSession++;
        latestTag.set(null);
        writableTag.set(null);
        readerFormats = readerFormats(config);
        tagReading = true;
        if (resumed) {
            registerNfcStateReceiver();
        }
        return nfcStatus();
    }

    @Override
    public void stopTagReading() {
        readSession++;
        tagReading = false;
        latestTag.set(null);
        writableTag.set(null);
        readerFormats = null;
        unregisterNfcStateReceiver();
        applyReaderMode();
    }

    @Override
    public JSONObject consumeTag() {
        return latestTag.getAndSet(null);
    }

    /** Runs on the Cordova thread pool: TagWriter blocks on the tag. */
    @Override
    public JSONObject writeTag(String uid, JSONArray pages) {
        // Only atomics here: this runs on a pool thread, and tagReading is the UI thread's.
        WritableTag target = writableTag.get();
        if (target == null || !target.uid.equals(uid)) {
            return writeError("tag-gone");
        }

        TagWritePlan plan = null;
        if (pages != null && pages.length() <= TagWritePlan.MAX_PAGES) {
            int[] numbers = new int[pages.length()];
            String[] hex = new String[pages.length()];
            boolean wellFormed = true;
            for (int i = 0; i < pages.length() && wellFormed; i++) {
                JSONObject entry = pages.optJSONObject(i);
                Object page = entry == null ? null : entry.opt("page");
                Object data = entry == null ? null : entry.opt("data");
                wellFormed = page instanceof Integer && data instanceof String;
                if (wellFormed) {
                    numbers[i] = (Integer) page;
                    hex[i] = (String) data;
                }
            }
            plan = wellFormed ? TagWritePlan.parse(numbers, hex) : null;
        }
        if (plan == null) {
            return writeError("invalid-plan");
        }

        if (!writing.compareAndSet(false, true)) {
            return writeError("busy");
        }
        try {
            Log.d(TAG, "Writing " + plan.pages.length + " tag pages.");
            return TagWriter.write(target.tag, plan);
        } finally {
            writing.set(false);
        }
    }

    private static JSONObject writeError(String code) {
        JSONObject result = new JSONObject();
        try {
            result.put("ok", false);
            result.put("error", code);
        } catch (JSONException e) {
            // Cannot happen for these literals.
        }
        return result;
    }

    /**
     * The in-app NFC panel where there is one, then the NFC settings screen, then wireless
     * settings: some OEM builds resolve neither of the first two.
     */
    @Override
    public boolean openNfcSettings() {
        List<String> actions = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            actions.add(Settings.Panel.ACTION_NFC);
        }
        actions.add(Settings.ACTION_NFC_SETTINGS);
        actions.add(Settings.ACTION_WIRELESS_SETTINGS);

        Activity activity = cordova.getActivity();
        for (String action : actions) {
            try {
                activity.startActivity(new Intent(action));
                return true;
            } catch (ActivityNotFoundException | SecurityException e) {
                Log.w(TAG, "No activity for " + action);
            }
        }
        return false;
    }

    @Override
    public void onResume(boolean multitasking) {
        super.onResume(multitasking);
        resumed = true;
        if (tagReading) {
            registerNfcStateReceiver();
            applyReaderMode();
            // The user may be back from the NFC settings screen.
            signalNfcStatus();
        }
    }

    @Override
    public void onPause(boolean multitasking) {
        super.onPause(multitasking);
        resumed = false;
        unregisterNfcStateReceiver();
        applyReaderMode();
    }

    @Override
    public void onDestroy() {
        unregisterNfcStateReceiver();
        super.onDestroy();
    }

    private NfcAdapter nfcAdapter() {
        try {
            return NfcAdapter.getDefaultAdapter(cordova.getActivity());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Reader mode on exactly when a session is open, the app is in front and NFC is on. */
    private void applyReaderMode() {
        NfcAdapter adapter = nfcAdapter();
        if (adapter == null) {
            return;
        }

        Activity activity = cordova.getActivity();
        try {
            if (tagReading && resumed && adapter.isEnabled()) {
                final int session = readSession;
                adapter.enableReaderMode(
                        activity, tag -> onTagDiscovered(tag, session), READER_FLAGS, null);
            } else {
                adapter.disableReaderMode(activity);
            }
        } catch (RuntimeException e) {
            // IllegalStateException when the activity is not resumed after all, or an adapter
            // that went away. Either way there is nothing to read with right now.
            Log.w(TAG, "Could not change reader mode: " + e.getMessage());
        }
    }

    private void registerNfcStateReceiver() {
        if (nfcStateReceiver != null || nfcAdapter() == null) {
            return;
        }

        nfcStateReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                int state = intent.getIntExtra(NfcAdapter.EXTRA_ADAPTER_STATE, NfcAdapter.STATE_OFF);
                if (state == NfcAdapter.STATE_ON || state == NfcAdapter.STATE_OFF) {
                    applyReaderMode();
                    signalNfcStatus();
                }
            }
        };

        // Exported: the NFC service sends ACTION_ADAPTER_STATE_CHANGED from its own UID, not
        // the system's, and a not-exported receiver only hears the system UID. It is a
        // protected broadcast, so no other app can send it, and the receiver only re-reads
        // the adapter's state either way.
        ContextCompat.registerReceiver(
                cordova.getActivity(), nfcStateReceiver,
                new IntentFilter(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED);
    }

    private void unregisterNfcStateReceiver() {
        if (nfcStateReceiver == null) {
            return;
        }
        try {
            cordova.getActivity().unregisterReceiver(nfcStateReceiver);
        } catch (IllegalArgumentException e) {
            // Already gone.
        }
        nfcStateReceiver = null;
    }

    /**
     * Runs on the reader-mode thread, not the UI thread: the read takes up to 1.5 s. Tells the
     * page a tag arrived, reads its memory, then stores the tag, buzzes and signals on the UI
     * thread. Nothing from the tag is put into script: the page claims it with consumeTag.
     */
    private void onTagDiscovered(Tag tag, int session) {
        // A write holds the tag: reading it now would fight the writer for the connection.
        if (writing.get()) {
            return;
        }
        // The same drop rules (and log line) as ever, before anything is signaled.
        if (describeSpoolTag(tag) == null) {
            return;
        }
        final List<ReaderFormat> formats = readerFormats;

        cordova.getActivity().runOnUiThread(() -> {
            if (session != readSession) {
                return;
            }
            ((WebView) webView.getView()).evaluateJavascript(
                    "window.PrintLogNative && window.PrintLogNative.signalTagReading"
                            + " && window.PrintLogNative.signalTagReading();",
                    null);
        });

        JSONObject read = TagReader.read(tag, formats, TAG_READ_BUDGET_MS);
        if (read == null) {
            return;
        }
        // The session check and the store run on the UI thread, where start and stop run, so a
        // handover between them can't slip in after the check and receive this screen's tag.
        cordova.getActivity().runOnUiThread(() -> {
            if (session != readSession) {
                Log.d(TAG, "Tag read for a session that has ended; dropped.");
                return;
            }
            Log.d(TAG, "Tag read: " + read.optString("tech"));
            latestTag.set(read);
            writableTag.set(new WritableTag(tag, read.optString("uid")));

            WebView view = (WebView) webView.getView();
            buzzForTag(view);
            view.evaluateJavascript(
                    "window.PrintLogNative && window.PrintLogNative.signalTag"
                            + " && window.PrintLogNative.signalTag();",
                    null);
        });
    }

    /**
     * Two firm pulses for a read tag. The system CONFIRM haptic is a light tick, too faint to notice
     * while holding a phone against a spool. Falls back to that tick on a phone with no vibrator,
     * or if the VIBRATE permission is missing.
     */
    @SuppressWarnings("deprecation")
    private void buzzForTag(WebView view) {
        try {
            Vibrator vibrator = vibrator();
            if (vibrator != null && vibrator.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(vibrator.hasAmplitudeControl()
                            ? VibrationEffect.createWaveform(SCAN_BUZZ_TIMINGS_MS, SCAN_BUZZ_AMPLITUDES, -1)
                            : VibrationEffect.createWaveform(SCAN_BUZZ_TIMINGS_MS, -1));
                } else {
                    vibrator.vibrate(SCAN_BUZZ_TIMINGS_MS, -1);
                }
                return;
            }
        } catch (SecurityException e) {
            Log.w(TAG, "No VIBRATE permission; using the haptic tick.");
        }
        view.performHapticFeedback(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                ? HapticFeedbackConstants.CONFIRM
                : HapticFeedbackConstants.LONG_PRESS);
    }

    @SuppressWarnings("deprecation")
    private Vibrator vibrator() {
        Context context = cordova.getContext();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            VibratorManager manager = context.getSystemService(VibratorManager.class);
            return manager == null ? null : manager.getDefaultVibrator();
        }
        return (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
    }

    /**
     * Vets the page's reader config. Anything malformed, oversized or entirely rejected gives
     * null (UID only); entries that break the caps are dropped by {@link ReaderConfig}. Never
     * logs the config.
     */
    private static List<ReaderFormat> readerFormats(JSONObject config) {
        if (config == null) {
            return null;
        }
        JSONArray entries = config.optJSONArray("formats");
        if (entries == null || entries.length() > ReaderConfig.MAX_FORMATS) {
            return null;
        }
        List<ReaderFormat> candidates = new ArrayList<ReaderFormat>();
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry == null) {
                continue;
            }
            Object id = entry.opt("id");
            Object scheme = entry.opt("scheme");
            JSONObject params = entry.optJSONObject("params");
            if (!(id instanceof String) || !(scheme instanceof String) || params == null
                    || params.length() > MAX_PARAMS) {
                continue;
            }
            Map<String, String> values = new HashMap<String, String>();
            boolean valid = true;
            Iterator<String> keys = params.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                Object value = params.opt(key);
                if (!(value instanceof String)) {
                    valid = false;
                    break;
                }
                values.put(key, (String) value);
            }
            if (valid) {
                candidates.add(ReaderConfig.format((String) id, (String) scheme, values));
            }
        }
        List<ReaderFormat> formats = ReaderConfig.formats(candidates);
        return formats.isEmpty() ? null : formats;
    }

    /**
     * @return {uid, tech} for a tag that could be on a spool, or null for one to drop
     *         silently (no buzz, no signal). The rules live in {@link SpoolTagRules}.
     */
    static JSONObject describeSpoolTag(Tag tag) {
        if (tag == null) {
            return null;
        }

        String[] techs = tag.getTechList();
        byte[] id = tag.getId();
        String tech = SpoolTagRules.spoolTech(techs, id);
        if (tech == null) {
            Log.d(TAG, "Tag dropped: " + SpoolTagRules.dropReason(techs, id));
            return null;
        }

        try {
            JSONObject json = new JSONObject();
            json.put("uid", SpoolTagRules.uid(id, tech));
            json.put("tech", tech);
            return json;
        } catch (Exception e) {
            return null;
        }
    }

    private void signalNfcStatus() {
        cordova.getActivity().runOnUiThread(() -> {
            WebView view = (WebView) webView.getView();
            view.evaluateJavascript(
                    "window.PrintLogNative && window.PrintLogNative.signalNfcStatus"
                            + " && window.PrintLogNative.signalNfcStatus();",
                    null);
        });
    }

    // ---- helpers ----

    /**
     * Read from config.xml rather than accepted from the page. A page-supplied API base
     * would let compromised page script point this bridge — and the user's bearer token —
     * at a server of its choosing.
     */
    private String apiBaseUrl() {
        String url = preferences.getString("PrintLogApiUrl", "");
        if (url == null || url.trim().isEmpty() || url.contains("SET_ME")) {
            Log.w(TAG, "PrintLogApiUrl is not configured; push registration is disabled.");
            return null;
        }
        return url.trim().replaceAll("/+$", "");
    }

    private String appVersion() {
        try {
            return cordova.getActivity().getPackageManager()
                    .getPackageInfo(cordova.getActivity().getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * Re-read on every call rather than cached. The plugin's token-refresh callback only
     * forwards to a JS callback this app cannot register (see the contract note), so
     * re-reading is how token rotation is picked up — the app registers on every
     * authenticated launch.
     */
    private String currentFcmToken() {
        try {
            return Tasks.await(
                    FirebaseMessaging.getInstance().getToken(),
                    TOKEN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            Log.w(TAG, "Could not read the FCM token: " + e.getMessage());
            return null;
        }
    }

    /** @return true only on a 2xx. Runs on the Cordova thread pool, never the UI thread. */
    private boolean send(String url, String method, String body, String bearerToken) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setRequestMethod(method);
            connection.setConnectTimeout(HTTP_TIMEOUT_MS);
            connection.setReadTimeout(HTTP_TIMEOUT_MS);
            connection.setRequestProperty("Authorization", "Bearer " + bearerToken);

            if (body != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }

            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                Log.w(TAG, method + " " + url + " returned " + status);
                return false;
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, method + " " + url + " failed: " + e.getMessage());
            return false;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }
}
