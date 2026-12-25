# AGENTS.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

3D Print Log is an Apache Cordova hybrid mobile application that serves as a WebView wrapper for https://www.3dprintlog.com. The app handles device initialization, network connectivity checks, and authentication flows (Auth0, Google OAuth) before redirecting to the main web application.

**App ID:** com.hoffmanengineering.printlog
**Version:** 1.3.0
**Repository:** https://github.com/HoffmanEngineering/3d-print-log-app (public, AGPL-3.0-only)
**Platforms:** Android (shipping). iOS is **in progress** (HoffmanEngineering/3d-print-log-ui#19): CI builds it for the simulator, nothing ships yet — see iOS Build Notes.

## Build Commands

```bash
# Build development APK
npm run build:android

# Build signed release bundle (reads keystore config from build.json, which is gitignored)
npm run release:android

# Run on connected device/emulator
npx cordova run android

# iOS needs macOS with Xcode; CI's ios job runs this - see iOS Build Notes
npx cordova build ios --emulator
```

The Cordova CLI is pinned at 13.0.0 in `devDependencies`; `npm install` puts it in
`node_modules/.bin`. Use the npm scripts or `npx cordova`, not a global install.

## CI/CD

GitHub Actions. There is no Azure DevOps remote.

| Workflow                        | Trigger             | Produces                                                       |
| ------------------------------- | ------------------- | -------------------------------------------------------------- |
| `.github/workflows/ci.yml`      | push / PR to `main` | Unsigned debug APK, uploaded as an artifact (14-day retention); an unsigned iOS simulator build (`ios` job, not uploaded) |
| `.github/workflows/release.yml` | push of a `v*` tag  | Signed AAB attached to a GitHub Release                        |

**Cutting a release:** push a `v*` tag, then approve the pending deployment. The
release job runs in the `production` environment, which has a required reviewer,
so it waits at "Waiting" until approved — that is the human gate in front of the
signing key, not a hang. An agent leaves that approval to the user unless they explicitly
ask it to approve that release.

Signing secrets live on the `production` environment, not the repository:
`ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`,
`ANDROID_KEY_PASSWORD`. `release.yml` reconstructs `build.json` from them at run
time. Never commit `build.json` or a `.jks`.

**Nobody can push to `main` — not even admins.** The branch ruleset uses
`bypass_mode: pull_request`, so the maintainer's bypass covers only the
approving-review requirement when merging a PR, never a direct push. A
`git push origin main` is rejected with "Changes must be made through a pull
request." Every change goes through a PR, including version bumps; use the
`/release` skill, which does this for you.

Tags are protected against creation, update, and deletion, with
`bypass_mode: always` for the maintainer — creating a tag is not a PR
operation, so it has no PR path to take instead. This is what lets a release
tag be pushed.

## Architecture

**Framework:** Apache Cordova 13.0.0 with cordova-android 15.1.0 and cordova-ios 8.1.1

**Entry Flow:**

1. `www/index.html` loads as entry point with splash screen
2. `www/js/index.js` handles Cordova `deviceready` event
3. Network connectivity check via cordova-plugin-network-information
4. On success, navigates to https://www.3dprintlog.com. Offline, it shows the offline
   screen in `www/index.html` and continues by itself on the plugin's `online` event or on
   Try again (`test/index_navigation.test.js`). App Review launches in airplane mode, so this
   must never be a dead end.

**Key Plugins:**

- `cordova-plugin-network-information` - Network connectivity detection
- `cordova-plugin-customurlscheme` - Custom URL scheme (com.hoffmanengineering.printlog://) for OAuth callbacks
- `cordova-plugin-dialogs` - Native alert dialogs



**Allowed Navigation Domains (config.xml):**

- `https://www.3dprintlog.com/*`
- `https://*.auth0.com/*`
- `https://*.google.com/*`

## Key Files

- `config.xml` - Cordova configuration (app settings, plugins, permissions, allowed domains)
- `www/index.html` - Entry point HTML
- `www/js/index.js` - Device ready handler and navigation logic
- `.github/workflows/` - CI and release pipelines (see CI/CD above)
- `platforms/android/` - Android platform build files (generated — do not edit directly)
- `platforms/ios/` - iOS platform build files (generated — do not edit directly)
- `build.json` - Code signing config for Android (keystore) and iOS (Team ID, provisioning)
- `hooks/before_compile/patch_camera_permission.js` - Build hook that patches WebView camera permission handling (see Build Notes)

## Build Notes

- Android build uses Gradle with AndroidX enabled
- Release builds require signing with AndroidKeyStore/KeyStore.jks
- User agent is overridden to a string starting "Mozilla/5.0 Google" for Google login compatibility. The full per-platform values are the `OverrideUserAgent` preferences in `config.xml`, and the UI matches them exactly (see below).
- `platforms/android/` is generated — changes there are lost on `cordova platform remove/add`. Use `config.xml`, hooks, or plugins for persistent changes.
- Cordova Android 15.1 handles native camera and microphone permission requests for `getUserMedia()` upstream.
- The `before_compile` hook (`hooks/before_compile/patch_camera_permission.js`) retains the file-input path: it wraps `onShowFileChooser` so `<input type="file" capture="environment">` requests CAMERA runtime permission before opening the chooser. The original body is extracted to `showFileChooserImpl(callback, params, allowCapture)`. If permission is denied, the chooser still opens without the camera option.
- Android build tools 36.0.0 is required (cordova-android 15.1.0 targets SDK 36)
- The `patch_back_navigation.js` hook makes API 36 predictive-back gestures navigate WebView history before exiting; `www/js/index.js` uses `location.replace()` so the local bootstrap page is not retained in that history.
- All Android-specific hooks (`patch_camera_permission.js`, `patch_auth_custom_tab.js`, `patch_back_navigation.js`) have platform guards that skip when not building for Android
- `OverrideUserAgent` in `config.xml` is load-bearing: the UI's `isCordova`
  (`src/app/core/utils/platform.ts`) compares `navigator.userAgent` for exact equality with
  it. Changing the version in that string without the matching UI change silently disables
  every Cordova-specific behavior in the shipped app, including push registration.
  `scripts/check-user-agent-contract.mjs` checks both repos in CI, and reads the UI's actual
  constants rather than a hardcoded copy. Run it locally with
  `PRINT_LOG_UI_PATH=../3d-print-log-ui npm run check:user-agent`.
- **There are two user agents.** The global preference is Android's (`CORDOVA_USER_AGENT`
  in the UI); `<platform name="ios">` overrides it with `PrintLog-iOS/x.y`
  (`CORDOVA_IOS_USER_AGENT`), because App Store rules force iOS-only behavior in the UI
  (no Stripe checkout, a different NFC flow, no `capture` file input). The UI's
  `isCordova` is true for both; `isCordovaAndroid` / `isCordovaIos` tell them apart. The
  contract script reads each value from its own scope (the iOS block comes first in the
  file) and fails if iOS loses its override. **A UA change merges in the UI first**: CI
  checks against the UI's `main`.
- **CI checks the UI repo out as a SIBLING of this one, never inside it.** `ci.yml` needs
  `print-log-ui` so `check:user-agent` can read the UI's real `CORDOVA_USER_AGENT`. This
  repo is therefore checked out into `app/`, the job sets
  `defaults.run.working-directory: app`, and the UI lands next to it at the workspace root
  (`PRINT_LOG_UI_PATH: ../print-log-ui`).

  It used to be checked out *into* the workspace root alongside our own files, which meant
  anything walking the working directory swept it up. A bare `node --test` recursed from the
  repo root and collected the UI's test files as well as ours, running them with the wrong
  cwd. That was invisible until the UI added a test that opens a file by relative path, at
  which point every app PR failed with an ENOENT naming a UI component template — an error
  belonging to neither this repo nor this branch. Keep the two trees separate: two
  `actions/checkout` steps writing into the same tree is the bug, not the symptom.

  Note `path:` on `upload-artifact` is relative to the workspace, not to
  `defaults.working-directory`, because it is an action input rather than a run step.

- **`npm test` targets its own suite: `node --test test/*.test.js`.** Defense in depth
  behind the layout above, and correct in its own right — the script should run this repo's
  tests, not whatever happens to be under the cwd. **Leave the glob unquoted.** CI runs
  Node 20, which takes only file and directory paths; a quoted pattern arrives as a literal
  path it cannot find. Unquoted, the runner's bash expands it first. On Windows npm uses
  cmd, which does not expand it, but local Node is 22 and expands the pattern itself. A bare
  directory argument (`--test test`) is not portable either: Node 22 tries to load it as a
  module.

- **Editing `plugins-local/` alone changes nothing you build.** That tree is the source of
  truth only at `cordova plugin add` time. A plain `cordova build android` compiles the
  *copies*, so an edit there produces a byte-identical APK and any conclusion drawn from
  testing it is void. After editing a local plugin, propagate to every copy:

  | Edited file | Also update |
  | --- | --- |
  | `src/android/*.java` | `platforms/android/app/src/main/java/com/hoffmanengineering/printlog/` **and** `plugins/cordova-plugin-printlog-native/src/android/` |
  | `www/printlog-native.js` | `platforms/android/app/src/main/assets/www/`, `platforms/android/platform_www/`, **and** `plugins/cordova-plugin-printlog-native/www/` |

  The shim is loaded as an Android **asset** (`SHIM_ASSET = "www/printlog-native.js"`), not
  as a Cordova js-module, which is why it has its own separate copies. Re-adding the plugin
  (`cordova plugin remove`/`add`) also works. Verify before trusting a device test — the APK
  is the only thing that counts:

  ```bash
  apk=platforms/android/app/build/outputs/apk/debug/app-debug.apk
  unzip -p $apk assets/www/printlog-native.js | grep -c <your new symbol>
  for d in $(unzip -l $apk | grep -oE "classes[0-9]*\.dex"); do
      unzip -p $apk $d | grep -ac <your new symbol>; done
  ```

- **Notification taps arrive on two different paths, and only one of them sets `tap`.** The
  API sends messages carrying an FCM `notification` block, so whenever the app is
  backgrounded or not running the **system tray** handles them: `onMessageReceived` never
  fires, the SDK posts the card itself, and the tap launches `MainActivity` with the `data`
  map as raw intent extras. firebasex's `OnNotificationReceiverActivity` — the only thing
  that adds a `"tap"` extra — runs on the foreground path only.
  `PrintLogNativePlugin.capturePendingTap` therefore keys off **`notificationId`**, which
  both paths carry. Do not reintroduce a `"tap"` check; it silently drops every tray tap,
  which is the common case for a print finishing while the phone is in a pocket.

- **There is no `resume` event on the remote origin.** `cordova.js` is loaded only by the
  local bootstrap `www/index.html`; once the WebView navigates to `https://www.3dprintlog.com`
  it is gone, so `document.addEventListener('resume', ...)` in the Angular app never fires.
  A tap that arrives while the page is already loaded is delivered by native calling
  `window.PrintLogNative.signalPendingTap()`, which the UI subscribes to via
  `NativeBridgeService.onPendingTap`. The same trap applies to any other Cordova-JS API
  reached from page script — see `docs/superpowers/notes/2026-08-28-firebasex-receiver-contract.md`.

- `google-services.json` is **required for the Android build** — without it Gradle fails at
  `:app:processDebugGoogleServices`. It is gitignored and injected in CI from the
  `GOOGLE_SERVICES_JSON_BASE64` secret (repository secret for `ci.yml`, `production`
  environment for `release.yml`), exactly the way `build.json` is. Dependabot and fork PRs
  get no Actions secrets, so on a `pull_request` run with the secret empty `ci.yml` copies
  `.github/ci/google-services.placeholder.json` instead (dummy project, real package name):
  the APK compiles but cannot receive push. A push to `main` still fails without the real
  file, and `release.yml` never uses the placeholder. For a local build, put
  the real file from the Firebase console at the project root. Full setup, both the client
  file and the API's service account key: `docs/firebase-setup.md`.
- `PrintLogApiUrl` in `config.xml` is the API base URL the native bridge posts device
  registrations to — `https://api.3dprintlog.com`. It is read from config rather than
  supplied by the page on purpose: a page-supplied API base would let compromised page
  script send the user's bearer token to a server of its choosing. If it is ever empty or
  still a placeholder, `cordova-plugin-printlog-native` logs a warning and every
  registration returns `ok:false` — push is off rather than pointed somewhere wrong.

## Push Notifications

`plugins-local/cordova-plugin-printlog-native` bridges the remotely-loaded Angular app to
native push. It exists because `cordova.js` is gone once the WebView navigates to
`https://www.3dprintlog.com`, so the page cannot call plugins the normal way.
`WebViewCompat.addWebMessageListener` restores a channel and — unlike
`addJavascriptInterface` — takes an explicit origin allowlist, which matters because
`config.xml` also permits Auth0 and Google.

Two things are counter-intuitive and were established by reading the firebasex source:

- **The plugin already posts foreground notifications for us.** Its `showNotification` test
  includes `!hasNotificationsCallback()`, and this app can never register that JS callback,
  so it posts every notification itself — on the `channel_id` the API sets. Posting one
  ourselves would double every notification.
- **`FirebasePluginMessageReceiver.sendMessage(Bundle)` never fires here**, for the same
  reason: its only caller returns early when there is no JS callback. Notification taps are
  therefore captured from the main activity's intent extras instead — `pluginInitialize()`
  for a cold start, `onNewIntent()` for a warm one.

The FCM token is never exposed to page script. The page hands native its bearer token and
native performs the `/api/devices` call.

Firebase credentials — the client `google-services.json` and the API's service account key,
which are different credentials with different handling — are covered in
`docs/firebase-setup.md`.

### On iOS (#31)

The same page contract, `window.PrintLogNative`, from `src/ios/PrintLogNativePlugin.swift`.
Not yet run on a device; CI compiles it.

- **The plugin is a Swift package** (`Package.swift`, `package="swift"` in plugin.xml), not
  loose source files: it imports `FirebaseMessaging` and firebasex's message receiver, and
  cordova-ios 8 only links modules a package declares. Its target path is the plugin root so
  both `www/` scripts are package resources (`Bundle.module`), and the shim stays one file for
  both platforms. `exclude` keeps `src/android` out of it.
- **The host object is `www/printlog-native-ios-host.js`.** WKWebView has nothing like
  `addWebMessageListener`, so that script builds `PrintLogNativeHost` over a
  `WKScriptMessageHandler`, and native answers with `__deliver(reply)` through
  `callAsyncJavaScript` arguments, never by building script from reply text. It is injected
  with the shim as a main-frame `WKUserScript` at document start and refuses any origin but
  `https://www.3dprintlog.com`; native checks the sending frame's origin on every message
  again. `test/ios_host.test.js` runs the two scripts together.
- **`PrintLogBridgeRouter.swift` speaks the Java router's protocol** with completions for the
  async actions, and has no UIKit, WebKit or Cordova in it, so CI's `ios` job compiles it
  with `test/ios/main.swift` and runs that with plain `swiftc`.
- **Taps come from firebasex's receiver hook**, `FirebasePluginMessageReceiverManager`. On
  iOS every tap, cold or warm, goes through `userNotificationCenter(_:didReceive:)`, which
  firebasex marks with `tap`, so unlike Android keying off `tap` (plus `notificationId`) is
  right here. Registering any receiver makes firebasex skip its own JS delivery, which this
  app never uses.
- **A foreground notification shows only if its payload carries `notification_foreground`**:
  firebasex's `willPresentNotification` never calls the completion handler without it. That
  key comes from the API, in the APNs payload.
- **The FCM token needs the APNs token first**, so `registerForPush` calls
  `registerForRemoteNotifications` and retries `Messaging.token` for up to 10 s.
- **NFC is session mode** (#32); see "On iOS" under NFC Spool Tags.
- **Login runs in `ASWebAuthenticationSession`** (#30), the counterpart of
  `patch_auth_custom_tab.js`. The plugin answers CDVWebViewEngine's
  `shouldOverrideLoadWithRequest:navigationType:info:` and cancels only a main-frame
  navigation to `https://*.auth0.com/authorize` (`PrintLogAuthRules`); the callback URL
  (scheme `com.hoffmanengineering.printlog`, the UI's `cordovaCallbackUri`) reaches the page
  through `window.handleOpenURL`, as the customurlscheme plugin delivers it on Android.
  **Returning YES from that hook is safe only because every answering plugin must allow a
  navigation and `IntentAndNavigationFilter` is `onload`**, so `allow-navigation` still
  applies. **Ephemeral** (no cookies shared with Safari): iOS shows no "wants to use
  auth0.com" prompt before the sheet, and logout leaves no session behind. The cost is a
  Google or Auth0 sign-in each time, which is rare because the page keeps its own tokens.

## NFC Spool Tags

The same plugin reads the UID of a spool's RFID/NFC tag for the UI's filament picker, the
material page's tag field and the Materials list's Scan spool sheet. Design:
`docs/superpowers/specs/2026-10-15-nfc-filament-tags-design.md` (local, not committed).

- **A session, not a toggle.** The page calls `startTagReading` when a screen starts listening
  and `stopTagReading` when the last one stops (the UI's `TagReaderService` counts listeners).
  Reader mode is on only while a session is open, NFC is on and the activity is resumed:
  `onResume` enables it, `onPause` disables it, and a receiver for
  `NfcAdapter.ACTION_ADAPTER_STATE_CHANGED` catches NFC being toggled from Quick Settings,
  which does not pause the activity. That receiver is **exported** on purpose: the NFC service
  sends the broadcast from its own UID, not the system's, so a `RECEIVER_NOT_EXPORTED`
  receiver never hears it. Every `nfcStatus` call also re-applies reader mode as a backstop.
  Reader mode also pauses tap-to-pay while it is on.
- **The NFC actions run on the UI thread, in posting order.** Push actions go to
  `cordova.getThreadPool()`, which is multi-threaded, so a `stopTagReading` sent just before a
  `startTagReading` (one screen closing as another opens) could run last there and leave the
  reader off. `PrintLogBridgeRouter.UI_THREAD_ACTIONS` is the one list of them, and
  `test/spool_tag_rules.test.js` fails when it and the shim's NFC requests disagree. Each start
  and stop also bumps a session counter the reader callback carries, so a read still in flight
  from the previous screen is dropped.
- **Every full page load ends the session** (`onPageFinished`, before the shim is injected), so
  a reload never leaves reader mode on with nothing listening.
- **Signal-then-fetch, like taps.** Native stores the latest tag, buzzes (two 50 ms pulses through
  `Vibrator`, which needs the install-time `VIBRATE` permission; the `CONFIRM` haptic tick it falls
  back to was too faint to notice against a spool) and calls `signalTag()`; the page claims it
  with `consumeTag()`. The shim accepts only uppercase hex, whole bytes, at most 64 digits, and
  `tech` in `nfca`/`nfcb`/`nfcf`/`nfcv`.
- **Memory reading is opt-in per session.** `startTagReading(config)` takes the reader config
  the UI fetched from the API (`GET /api/FilamentTags/reader-config`, shape
  `{ formats: [{ id, scheme, params }] }`); `null`, a missing config or a rejected one means
  UID-only. The shim only forwards a plain object with a `formats` array of
  at most 8; the plugin takes string `id`/`scheme`/`params` (at most 16 params; more than 8
  formats rejects the whole config), and `ReaderConfig.format` re-validates each format: id
  `^[a-z0-9-]{1,50}$`, the two schemes (`hmac-sha256-sector`, `hkdf-sha256-sectors`), values at
  most 256 chars, hex params in whole-byte pairs, `labelPrefix` printable ASCII, `sectors` 1-16
  (default 16). An invalid format is skipped, not fatal.
- **Signal order for a tag:** `signalTagReading()` first (the page shows "reading"), then
  `TagReader.read` on the reader thread with a 1.5 s budget, then store, buzz, `signalTag()`.
  The page subscribes with `onTagReading(listener)`. Each tag operation is capped at
  min(the tech's platform timeout, max(120 ms, time left)); NFC-V has no timeout setter. Partial
  results are returned, never discarded.
- **What the shim lets through in `memory`:** `kind` `classic`/`type2`/`nfcv`, `data` base64 of
  at most 2800 chars, `keyFormat` (`^[a-z0-9-]{1,50}$`, Classic only) and `unreadable` (at most
  16 ints, 0-15). Beside it, `techs` (the tag's tech list) and `classicUnsupported` (a Classic
  tag on a phone whose NFC chip can't do Classic). Anything invalid is dropped on its own; the
  UID still arrives. Classic is exactly 1024 bytes (unreadable sectors zero-filled), Type 2 at
  most 1024, NFC-V at most 2048. The first configured format whose sector-0 key authenticates
  is the tag's `keyFormat`; none authenticating means no memory.
- **Pure-Java helpers, tested with javac:** `TagKeySchemes`, `ReaderConfig`/`ReaderFormat`,
  `ClassicDump`/`PageDump` and the `TagMemory` test main have no Android imports; their tests
  compile them through `test/helpers/javac.js` (skipped without a JDK; CI has one) and compare
  against Node's `hkdfSync`/`createHmac`. `TagReader` itself is device I/O and has no unit test.
- **Never log memory, keys or config params, and never commit vendor constants.** Tests use
  neutral dummies (salt `00112233445566778899AABBCCDDEEFF`, label `label-`, info `00010203`).
- **Dropped silently, before the buzz:** ISO-DEP tags (payment and transit cards, phones) and
  NFC-A 4-byte UIDs starting `0x08` (random IDs). Platform sounds are off for the same reason.
- **NFC-V UIDs are byte-reversed** so they read in the printed `E0…` order, the same UID
  printer-side readers report. These rules live in `SpoolTagRules.java`, which has no Android
  imports so `test/spool_tag_rules.test.js` can compile and run it with `javac` (skipped when
  there is no JDK; CI has one). Drops and reads log the reason or the tech to logcat, never the UID.
- **The shim is idempotent** and dispatches `printlog-native-ready` on `window`. It usually
  lands after Angular boots, so the UI recomputes "can read tags" on that event. Feature
  detection is the presence of `startTagReading`, never the user agent.

### Writing tags (Android)

The UI writes Anycubic ACE and OpenSpool data onto a blank or app-written NTAG213/215/216. The
API decides what may be written and encodes it (`POST /api/Filaments/{id}/tag-writes`); native
only puts pages on the chip and reads them back. Feature detection is the presence of `writeTag`.

- **`writeTag(uid, pages)`** with `pages` `[{ page, data }]`: integer pages 4-225, `data` 8
  uppercase hex digits, at most 222 entries, no repeats. The shim refuses anything else unposted
  with `invalid-plan` and sends only `page` and `data`. It resolves `{ ok: true, memory }` (the
  read-back, vetted like a read's memory) or `{ ok: false, error }`, with `error` one of
  `no-session`, `tag-gone`, `busy`, `unsupported-chip`, `manufacturer-tag`, `invalid-plan`, `write-failed`,
  `verify-failed`; any other code becomes `write-failed`.
- **Only the tag the session just read.** Each stored read also keeps its `Tag` (`writableTag`);
  unlike `latestTag` it survives `consumeTag`, and session start and stop clear it. A different
  UID, or no held tag, is `tag-gone`.
- **`writeTag` runs on the thread pool**, the one NFC action that does: a full NTAG216 is a
  couple of hundred round trips. It touches only atomics, and `writing` makes a second write
  `busy` and drops reads that arrive meanwhile. `spool_tag_rules.test.js` lists it as the pooled
  exception to `UI_THREAD_ACTIONS`.
- **What `TagWriter` writes:** SAK 0x00 (Type 2) only; `GET_VERSION` must name an NXP NTAG213
  (last user page 39), 215 (129) or 216 (225), else `unsupported-chip`; a plan past the chip's
  user area is `invalid-plan`. Before the first write it reads pages 0-31 and refuses a filament
  maker's Anycubic tag (magic, a SKU and a nonzero speed) with `manufacturer-tag`: the API refuses
  those too, but the plan comes through page script, so native holds the rule itself. Page 4
  (both formats' header) is written last, so a write cut short leaves no valid-looking header. Pages 0-3 and the lock, config and password pages are out of reach,
  so a write can never lock or password-protect a tag. Writes go through `MifareUltralight` when
  the tag reports it, else raw `0xA2` on NfcA. Then `TagReader.readType2` reads the tag back and
  every written page must match (`verify-failed` otherwise; `tag-gone` when nothing came back).
- **`TagWritePlan`** holds those rules with no Android imports; `test/tag_write_plan.test.js`
  runs it with javac. `TagWriter` is device I/O and has no unit test: test it on a device.

### On iOS (#32)

Core NFC, in `src/ios/SpoolTagScanner.swift` with the rules in `SpoolTagRulesIOS.swift`.
Not yet run on a device; CI compiles it and runs the rules.

- **Session mode, not passive.** Core NFC has no reader mode: every read is a user-started
  `NFCTagReaderSession` with a system sheet. So the bridge reports `tagReadingMode: 'session'`
  (Android: `'passive'`), and `startTagReading` only marks a screen as listening. **The sheet
  opens only from `scanTag()`**, which the page must call from a user tap
  (HoffmanEngineering/3d-print-log-ui#365); opening it from `startTagReading` would throw it
  over every screen with a tag picker. Android answers `scanTag` with its status and does
  nothing else, so the contract (and `UI_THREAD_ACTIONS`) stays the same on both.
- **No MIFARE Classic.** Core NFC cannot read it, so the reader config (key formats) is
  ignored and a Classic tag gives at most its UID; Core NFC reports it as family `unknown`,
  so `classicUnsupported` cannot be set. Type 2 (`READ 0x30`) and ISO 15693
  (`READ_MULTIPLE_BLOCKS`) memory is read raw within the same 1.5 s budget and caps as
  Android. DESFire and Plus are ISO-DEP and dropped, as are 4-byte random IDs.
- **NFC-V UIDs are put in `E0…` order from whichever end holds `0xE0`**, because Apple does
  not document the byte order of `NFCISO15693Tag.identifier`.
- **Needs the NFC Tag Reading entitlement and `NFCReaderUsageDescription`** (plugin.xml).
  The App ID must have the capability too, or signing fails.
- A read is stored only if no newer session started meanwhile, and every page load ends the
  session, as on Android.

## iOS Build Notes

**iOS has not shipped.** The plan and its issues are tracked in
HoffmanEngineering/3d-print-log-ui#19. There is no Mac in the workflow: everything
builds on GitHub's macOS runners, which are free only because this repo is public.

What exists today is CI's `ios` job: a fresh `cordova platform add ios@8.1.1` and an
unsigned `cordova build ios --emulator`, after compiling and running the Swift bridge
router's tests. Signing and TestFlight upload (#28) are not built yet. The native plugin
has an iOS side for push, taps and spool tags ("On iOS" under Push Notifications and NFC
Spool Tags), untested on a device.

- **Plugins come in through Swift Package Manager, not CocoaPods.** cordova-ios 8 links
  any plugin that ships a `Package.swift` (firebasex does) into
  `platforms/ios/packages/cordova-ios-plugins`, so an empty Podfile is normal.
- **`deployment-target` is 15.0 because Firebase requires it.** The firebasex 12.x Swift
  packages declare `.iOS(.v15)`, and SwiftPM refuses a dependent package with a lower
  minimum.
- **Change `deployment-target` on a fresh platform only.** cordova-ios 8.1.1's prepare
  rewrites the plugins package's platform only in its `.iOS(.vNN)` form, but create writes
  `.iOS("NN.0")`, so a later prepare never updates it. Locally, after changing it,
  `cordova platform rm ios` and add it again. CI always adds fresh.
- **No `GoogleService-Info.plist` is needed to compile.** firebasex-core ships a
  placeholder and only warns. A build that should receive push needs the real one,
  injected from a secret the way `google-services.json` is.
- `cordova platform add ios` runs on Linux and Windows too, which is enough to inspect
  the generated Xcode project and `App-Info.plist`. Only the build needs macOS.
- Permission descriptions and `ITSAppUsesNonExemptEncryption` live in `config.xml`'s
  `<platform name="ios">`. App Store Connect rejects a build missing a usage string.
- **The iOS icon is `res/ios/icon-1024.png`, not `www/img/logo.png`.** Xcode 26 fails the
  asset catalog on anything smaller than 1024x1024 ("AppIcon did not have any applicable
  content"), and App Store Connect also rejects an alpha channel; `logo.png` is 180x180
  RGBA. It is the same square crop of the brand mark, rendered from the UI's
  `3d_brand_logo` SVG.

## Companion UI Repository

The web UI lives in the `3d-print-log-ui` repo (Angular). When both repos need coordinated changes:

- The UI worktree for in-progress feature work is at `../3d-print-log-ui/.worktrees/<branch-name>/`
- The UI repo is on GitHub at `HoffmanEngineering/3d-print-log-ui` (it also retains an `azure` remote)
- The UI exposes `isCordova` (from `src/app/core/utils/platform`) on components that need Cordova-specific behavior
- Use `capture="environment"` on hidden file inputs to let Android's native chooser offer Camera/Files — no need for a custom mat-menu
