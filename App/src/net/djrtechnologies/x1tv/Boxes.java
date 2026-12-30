// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** ISO BMFF (MP4) box reading and patching for the DVR's writers. Bounds are always checked. */
final class Boxes {
    private Boxes() { }

    static final class Box {
        final String type;
        final int at, size, body;   // at: box start; body: first byte after the header
        Box(String type, int at, int size, int body) { this.type = type; this.at = at; this.size = size; this.body = body; }
        int end() { return at + size; }
    }

    static long u32(byte[] b, int at) {
        return ((b[at] & 0xffL) << 24) | ((b[at + 1] & 0xffL) << 16) | ((b[at + 2] & 0xffL) << 8) | (b[at + 3] & 0xffL);
    }

    static long u64(byte[] b, int at) { return (u32(b, at) << 32) | u32(b, at + 4); }

    static int u16(byte[] b, int at) { return ((b[at] & 0xff) << 8) | (b[at + 1] & 0xff); }

    static void put32(byte[] b, int at, long v) {
        b[at] = (byte) (v >>> 24); b[at + 1] = (byte) (v >>> 16); b[at + 2] = (byte) (v >>> 8); b[at + 3] = (byte) v;
    }

    static void put64(byte[] b, int at, long v) { put32(b, at, v >>> 32); put32(b, at + 4, v); }

    /** The boxes directly inside [from, to), or null if any header is malformed. */
    static List<Box> children(byte[] b, int from, int to) {
        List<Box> out = new ArrayList<>();
        int at = from;
        while (at + 8 <= to) {
            long size = u32(b, at);
            int header = 8;
            if (size == 1) {
                if (at + 16 > to) return null;
                size = u64(b, at + 8);
                header = 16;
            } else if (size == 0) size = to - at;
            if (size < header || at + size > to) return null;
            String type = new String(b, at + 4, 4, StandardCharsets.ISO_8859_1);
            out.add(new Box(type, at, (int) size, at + header));
            at += (int) size;
        }
        return at == to ? out : null;
    }

    /** The top-level boxes of a segment; stops at the first malformed one (a lost moof). */
    static List<Box> top(byte[] b, int n) {
        List<Box> out = new ArrayList<>();
        int at = 0;
        while (at + 8 <= n) {
            long size = u32(b, at);
            int header = 8;
            if (size == 1 && at + 16 <= n) { size = u64(b, at + 8); header = 16; }
            if (size < header || at + size > n) break;
            out.add(new Box(new String(b, at + 4, 4, StandardCharsets.ISO_8859_1), at, (int) size, at + header));
            at += (int) size;
        }
        return out;
    }

    static Box find(List<Box> list, String type) {
        if (list != null) for (Box x : list) if (x.type.equals(type)) return x;
        return null;
    }

    /** Follows a path of nested box types from inside [from, to). */
    static Box path(byte[] b, int from, int to, String... types) {
        Box cur = null;
        for (String t : types) {
            List<Box> kids = children(b, cur == null ? from : cur.body, cur == null ? to : cur.end());
            cur = find(kids, t);
            if (cur == null) return null;
        }
        return cur;
    }

    static byte[] header(String type, int size) {
        byte[] h = new byte[8];
        put32(h, 0, size);
        byte[] t = type.getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(t, 0, h, 4, 4);
        return h;
    }

    /** A box of the given type around body. */
    static byte[] wrap(String type, byte[]... parts) {
        int n = 8;
        for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n];
        System.arraycopy(header(type, n), 0, out, 0, 8);
        int at = 8;
        for (byte[] p : parts) { System.arraycopy(p, 0, out, at, p.length); at += p.length; }
        return out;
    }

    static byte[] slice(byte[] b, Box x) {
        byte[] out = new byte[x.size];
        System.arraycopy(b, x.at, out, 0, x.size);
        return out;
    }

    /** Sample-entry fourcc inside trak/mdia/minf/stbl/stsd, e.g. "hvc1", "encv", "ac-4". */
    static Box sampleEntry(byte[] b, Box trak) {
        Box stsd = path(b, trak.body, trak.end(), "mdia", "minf", "stbl", "stsd");
        if (stsd == null || stsd.body + 8 > stsd.end()) return null;
        List<Box> entries = children(b, stsd.body + 8, stsd.end());   // after version/flags and entry_count
        return entries == null || entries.isEmpty() ? null : entries.get(0);
    }

    /** The track's timescale from mdia/mdhd, or 0. */
    static long timescale(byte[] b, Box trak) {
        Box mdhd = path(b, trak.body, trak.end(), "mdia", "mdhd");
        if (mdhd == null) return 0;
        int v = b[mdhd.body] & 0xff;
        int at = mdhd.body + (v == 1 ? 20 : 12);
        return at + 4 <= mdhd.end() ? u32(b, at) : 0;
    }

    /** "vide" or "soun" from mdia/hdlr. */
    static String handler(byte[] b, Box trak) {
        Box hdlr = path(b, trak.body, trak.end(), "mdia", "hdlr");
        if (hdlr == null || hdlr.body + 12 > hdlr.end()) return "";
        return new String(b, hdlr.body + 8, 4, StandardCharsets.ISO_8859_1);
    }
}
