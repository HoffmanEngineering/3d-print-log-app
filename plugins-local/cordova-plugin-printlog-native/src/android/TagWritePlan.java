package com.hoffmanengineering.printlog;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The pages the page asked native to write onto an NFC Forum Type 2 tag, vetted. No Android
 * imports, so test/tag_write_plan.test.js compiles and runs it with javac.
 *
 * The bytes come from the API, through page script, so they are untrusted: only user-memory
 * pages of an NTAG213/215/216 are ever written. Pages 0-3 (UID, static lock bytes, capability
 * container) and everything past the chip's user area (dynamic locks, config, password) are out
 * of reach, which also means a plan can never lock or password-protect a tag.
 */
final class TagWritePlan {
    static final int FIRST_PAGE = 4;
    /** The last user page of the largest chip written (NTAG216). */
    static final int LAST_PAGE = 225;
    static final int MAX_PAGES = LAST_PAGE - FIRST_PAGE + 1;
    static final int PAGE_BYTES = 4;

    private static final int NXP = 0x04;
    private static final int NTAG = 0x04;

    final int[] pages;
    final byte[][] data;

    private TagWritePlan(int[] pages, byte[][] data) {
        this.pages = pages;
        this.data = data;
    }

    /**
     * @param pages page numbers
     * @param hex   each page's 4 bytes as 8 uppercase hex digits, matching pages by index
     * @return the plan sorted by page, or null when anything is off
     */
    static TagWritePlan parse(int[] pages, String[] hex) {
        if (pages == null || hex == null || pages.length != hex.length
                || pages.length == 0 || pages.length > MAX_PAGES) {
            return null;
        }
        Integer[] order = new Integer[pages.length];
        for (int i = 0; i < pages.length; i++) {
            if (pages[i] < FIRST_PAGE || pages[i] > LAST_PAGE || !validHex(hex[i])) {
                return null;
            }
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> Integer.compare(pages[a], pages[b]));

        int[] sortedPages = new int[pages.length];
        byte[][] bytes = new byte[pages.length][];
        for (int i = 0; i < order.length; i++) {
            sortedPages[i] = pages[order[i]];
            if (i > 0 && sortedPages[i] == sortedPages[i - 1]) {
                return null;
            }
            bytes[i] = decode(hex[order[i]]);
        }
        return new TagWritePlan(sortedPages, bytes);
    }

    /**
     * The last user page for a GET_VERSION (0x60) reply: header, vendor, type, subtype, major,
     * minor, storage size, protocol. -1 for anything but an NXP NTAG213, 215 or 216.
     */
    static int lastUserPage(byte[] version) {
        if (version == null || version.length < 8
                || (version[1] & 0xFF) != NXP || (version[2] & 0xFF) != NTAG) {
            return -1;
        }
        switch (version[6] & 0xFF) {
            case 0x0F:
                return 39; // NTAG213: 144 bytes
            case 0x11:
                return 129; // NTAG215: 504 bytes
            case 0x13:
                return 225; // NTAG216: 888 bytes
            default:
                return -1;
        }
    }

    /** Bytes of tag memory, from page 0, that must be read before a write: pages 0-31. */
    static final int CHECKED_BYTES = 128;

    /**
     * True when the memory (from page 0) is a filament maker's Anycubic tag, which is never
     * written: the Anycubic magic at page 4, a SKU (bytes 20-39) and a nonzero speed (bytes
     * 92-95). Tags this app or ACE-RFID wrote have no speeds. The API refuses these too, but
     * the plan arrives through page script, so native holds the rule itself. A dump too short
     * to tell counts as a maker's tag.
     */
    static boolean isMakersTag(byte[] dump) {
        if (dump == null || dump.length < CHECKED_BYTES) {
            return true;
        }
        if (dump[16] != 0x7B || dump[17] != 0x00 || dump[18] != 0x65 || dump[19] != 0x00) {
            return false;
        }
        return anyNonZero(dump, 20, 40) && anyNonZero(dump, 92, 96);
    }

    private static boolean anyNonZero(byte[] bytes, int from, int to) {
        for (int i = from; i < to; i++) {
            if (bytes[i] != 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Indexes into pages in write order: ascending, except page 4 goes last. Both formats put
     * their header there (the Anycubic magic, the NDEF TLV), so a write cut short leaves a tag
     * no reader takes for a finished one.
     */
    int[] writeOrder() {
        int[] order = new int[pages.length];
        int next = 0;
        for (int i = 0; i < pages.length; i++) {
            if (pages[i] != FIRST_PAGE) {
                order[next++] = i;
            }
        }
        if (pages[0] == FIRST_PAGE) {
            order[next] = 0;
        }
        return order;
    }

    /** True when every page is within a chip whose last user page is lastUserPage. */
    boolean fits(int lastUserPage) {
        return lastUserPage >= FIRST_PAGE && pages[pages.length - 1] <= lastUserPage;
    }

    /** True when the memory dump (from page 0) holds every written page exactly. */
    boolean matches(byte[] dump) {
        if (dump == null) {
            return false;
        }
        for (int i = 0; i < pages.length; i++) {
            int offset = pages[i] * PAGE_BYTES;
            if (offset + PAGE_BYTES > dump.length
                    || !Arrays.equals(Arrays.copyOfRange(dump, offset, offset + PAGE_BYTES), data[i])) {
                return false;
            }
        }
        return true;
    }

    private static boolean validHex(String hex) {
        if (hex == null || hex.length() != PAGE_BYTES * 2) {
            return false;
        }
        for (int i = 0; i < hex.length(); i++) {
            char c = hex.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F'))) {
                return false;
            }
        }
        return true;
    }

    static byte[] decode(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    /**
     * Command-line entry for test/tag_write_plan.test.js:
     * plan page:hex... | chip versionHex | fits lastPage page:hex... | matches dumpHex page:hex...
     */
    public static void main(String[] args) {
        String mode = args.length > 0 ? args[0] : "";
        if ("maker".equals(mode)) {
            String hex = args.length > 1 ? args[1] : "";
            System.out.println(isMakersTag(decode(hex)));
            return;
        }
        if ("chip".equals(mode)) {
            String hex = args.length > 1 ? args[1] : "";
            System.out.println(lastUserPage(hex.length() % 2 == 0 ? decode(hex) : null));
            return;
        }
        int from = "plan".equals(mode) || "order".equals(mode) ? 1 : 2;
        TagWritePlan plan = parseEntries(Arrays.copyOfRange(args, Math.min(from, args.length), args.length));
        if ("plan".equals(mode)) {
            if (plan == null) {
                System.out.println("invalid");
            } else {
                List<String> list = new ArrayList<String>();
                for (int page : plan.pages) {
                    list.add(String.valueOf(page));
                }
                System.out.println("ok " + String.join(",", list));
            }
        } else if ("order".equals(mode)) {
            List<String> list = new ArrayList<String>();
            for (int i : plan.writeOrder()) {
                list.add(String.valueOf(plan.pages[i]));
            }
            System.out.println(String.join(",", list));
        } else if ("fits".equals(mode)) {
            System.out.println(plan != null && plan.fits(Integer.parseInt(args[1])));
        } else if ("matches".equals(mode)) {
            System.out.println(plan != null && plan.matches(decode(args[1])));
        }
    }

    private static TagWritePlan parseEntries(String[] entries) {
        int[] pages = new int[entries.length];
        String[] hex = new String[entries.length];
        for (int i = 0; i < entries.length; i++) {
            String[] parts = entries[i].split(":", 2);
            pages[i] = Integer.parseInt(parts[0]);
            hex[i] = parts.length > 1 ? parts[1] : "";
        }
        return parse(pages, hex);
    }
}
