package com.hoffmanengineering.printlog;

import android.nfc.Tag;
import android.nfc.TagLostException;
import android.nfc.tech.MifareUltralight;
import android.nfc.tech.NfcA;
import android.nfc.tech.TagTechnology;
import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;

/**
 * Writes a vetted {@link TagWritePlan} onto an NTAG213/215/216 and reads it back. Device I/O
 * only; the rules live in TagWritePlan, which has no Android imports and is tested with javac.
 *
 * Runs on a Cordova pool thread, never the UI thread: a full NTAG216 plan is a couple of hundred
 * round trips.
 */
final class TagWriter {
    private static final byte GET_VERSION = 0x60;
    private static final byte READ = 0x30;
    private static final byte WRITE = (byte) 0xA2;
    private static final int ACK = 0x0A;
    private static final long READ_BACK_BUDGET_MS = 2000;

    private TagWriter() {
    }

    /** @return {ok: true, memory} with the read-back memory, or {ok: false, error}. */
    static JSONObject write(Tag tag, TagWritePlan plan) {
        NfcA nfcA = NfcA.get(tag);
        // SAK 0x00 is a Type 2 tag; anything else (Classic, DESFire) is not ours to write.
        if (nfcA == null || nfcA.getSak() != 0x00) {
            return error("unsupported-chip");
        }

        // MifareUltralight.writePage handles the 4-bit ACK properly on every stack; raw NfcA
        // is the fallback for a chip that answers Type 2 commands without reporting that tech.
        MifareUltralight ultralight = MifareUltralight.get(tag);
        TagTechnology tech = ultralight != null ? ultralight : nfcA;
        try {
            tech.connect();
            byte[] version = ultralight != null
                    ? ultralight.transceive(new byte[] {GET_VERSION})
                    : nfcA.transceive(new byte[] {GET_VERSION});
            int lastPage = TagWritePlan.lastUserPage(version);
            if (lastPage < 0) {
                return error("unsupported-chip");
            }
            if (!plan.fits(lastPage)) {
                return error("invalid-plan");
            }
            if (TagWritePlan.isMakersTag(readChecked(ultralight, nfcA))) {
                return error("manufacturer-tag");
            }
            for (int i : plan.writeOrder()) {
                if (ultralight != null) {
                    ultralight.writePage(plan.pages[i], plan.data[i]);
                } else {
                    writeRaw(nfcA, plan.pages[i], plan.data[i]);
                }
            }
        } catch (TagLostException e) {
            return error("tag-gone");
        } catch (IOException | RuntimeException e) {
            // A NAK (a locked or password-protected page) surfaces as an IOException.
            return error("write-failed");
        } finally {
            close(tech);
        }

        JSONObject memory = TagReader.readType2(nfcA, System.currentTimeMillis() + READ_BACK_BUDGET_MS);
        byte[] dump = null;
        if (memory != null) {
            try {
                dump = Base64.decode(memory.optString("data", ""), Base64.DEFAULT);
            } catch (IllegalArgumentException e) {
                dump = null;
            }
        }
        if (!plan.matches(dump)) {
            // Either the tag left mid-read or a page did not take. Writing again is safe.
            return error(dump == null ? "tag-gone" : "verify-failed");
        }

        try {
            JSONObject result = new JSONObject();
            result.put("ok", true);
            result.put("memory", memory);
            return result;
        } catch (JSONException e) {
            return error("verify-failed");
        }
    }

    /** Pages 0-31, four per READ, for the maker-tag check. */
    private static byte[] readChecked(MifareUltralight ultralight, NfcA nfcA) throws IOException {
        byte[] dump = new byte[TagWritePlan.CHECKED_BYTES];
        for (int page = 0; page * TagWritePlan.PAGE_BYTES < dump.length; page += 4) {
            byte[] chunk = ultralight != null
                    ? ultralight.readPages(page)
                    : nfcA.transceive(new byte[] {READ, (byte) page});
            if (chunk == null || chunk.length < 16) {
                throw new IOException("short read");
            }
            System.arraycopy(chunk, 0, dump, page * TagWritePlan.PAGE_BYTES, 16);
        }
        return dump;
    }

    private static void writeRaw(NfcA nfcA, int page, byte[] data) throws IOException {
        byte[] command = new byte[2 + data.length];
        command[0] = WRITE;
        command[1] = (byte) page;
        System.arraycopy(data, 0, command, 2, data.length);
        byte[] reply = nfcA.transceive(command);
        if (reply != null && reply.length > 0 && (reply[0] & 0x0F) != ACK) {
            throw new IOException("NAK " + (reply[0] & 0x0F));
        }
    }

    private static void close(TagTechnology tech) {
        try {
            tech.close();
        } catch (IOException | RuntimeException e) {
            // Already gone.
        }
    }

    private static JSONObject error(String code) {
        JSONObject result = new JSONObject();
        try {
            result.put("ok", false);
            result.put("error", code);
        } catch (JSONException e) {
            // Cannot happen for these literals.
        }
        return result;
    }
}
