// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The DVR's file writers. Nothing here decodes: ATSC 1.0 transport packets are
 * stored as sent (.ts); ATSC 3.0's DASH segments are re-wrapped into one file, .mp4 (both
 * tracks under one moov, the broadcast's own fragments kept byte for byte) or .mkv (the same
 * samples as Matroska blocks). Only clear services are recorded.
 */
final class DvrWriters {
    private DvrWriters() { }

    interface Writer {
        /** One unit from Engine.recordRead: type (Engine.REC_*), bytes. */
        void unit(int type, byte[] data, int n) throws IOException;
        /** Closes the file, writing its seek index. */
        void finish() throws IOException;
        long bytes();
        /** Seconds of media written so far. */
        double seconds();
        /** Segments that couldn't be used (lost on air). */
        int skipped();
    }

    // -------------------------------------------------------------- .ts ----

    static final class Ts implements Writer {
        private final RandomAccessFile out;
        private long bytes;
        private final long started = System.currentTimeMillis();

        Ts(File f) throws IOException { out = new RandomAccessFile(f, "rw"); out.setLength(0); }

        @Override public void unit(int type, byte[] data, int n) throws IOException {
            if (type != Engine.REC_TS) return;
            out.write(data, 0, n);
            bytes += n;
        }
        @Override public void finish() throws IOException { out.close(); }
        @Override public long bytes() { return bytes; }
        @Override public double seconds() { return (System.currentTimeMillis() - started) / 1000.0; }
        @Override public int skipped() { return 0; }
    }

    // ------------------------------------------------------- fragments ----

    /** One track's sample in a media segment. */
    static final class Sample {
        int kind, size, offset;   // offset: within the segment's bytes
        long dts, duration;
        int cto;
        boolean sync;
    }

    /** What a track's init segment says that fragments rely on. */
    static final class Track {
        byte[] init;
        Boxes.Box trak, entry;
        long timescale, defDuration, defSize, defFlags;
        String fourcc = "";
        int width, height, channels, rate;

        static Track parse(byte[] init) {
            List<Boxes.Box> top = Boxes.top(init, init.length);
            Boxes.Box moov = Boxes.find(top, "moov");
            if (moov == null) return null;
            List<Boxes.Box> kids = Boxes.children(init, moov.body, moov.end());
            Boxes.Box trak = Boxes.find(kids, "trak");
            if (trak == null) return null;
            Track t = new Track();
            t.init = init;
            t.trak = trak;
            t.timescale = Boxes.timescale(init, trak);
            t.entry = Boxes.sampleEntry(init, trak);
            if (t.timescale <= 0 || t.entry == null) return null;
            t.fourcc = t.entry.type;
            if (t.fourcc.equals("encv") || t.fourcc.equals("enca")) return null;   // protected: never recorded
            if (Boxes.handler(init, trak).equals("vide") && t.entry.body + 28 <= t.entry.end()) {
                t.width = Boxes.u16(init, t.entry.body + 24);
                t.height = Boxes.u16(init, t.entry.body + 26);
            } else if (t.entry.body + 28 <= t.entry.end()) {
                t.channels = Boxes.u16(init, t.entry.body + 16);
                t.rate = (int) (Boxes.u32(init, t.entry.body + 24) >>> 16);
            }
            Boxes.Box trex = Boxes.path(init, moov.body, moov.end(), "mvex", "trex");
            if (trex != null && trex.body + 24 <= trex.end()) {
                t.defDuration = Boxes.u32(init, trex.body + 12);
                t.defSize = Boxes.u32(init, trex.body + 16);
                t.defFlags = Boxes.u32(init, trex.body + 20);
            }
            return t;
        }

        boolean video() { return Boxes.handler(init, trak).equals("vide"); }
    }

    /** A moof + its mdat, with the moof's samples. */
    static final class Fragment {
        Boxes.Box moof, mdat;
        long baseTime = -1, duration;
        final List<Sample> samples = new ArrayList<>();
    }

    /** The moof/mdat pairs of a segment, or an empty list when its structure was lost. */
    static List<Fragment> fragments(byte[] b, int n, Track t, int kind) {
        List<Fragment> out = new ArrayList<>();
        List<Boxes.Box> top = Boxes.top(b, n);
        for (int i = 0; i + 1 < top.size(); i++) {
            Boxes.Box moof = top.get(i), mdat = top.get(i + 1);
            if (!moof.type.equals("moof") || !mdat.type.equals("mdat")) continue;
            Fragment f = new Fragment();
            f.moof = moof;
            f.mdat = mdat;
            List<Boxes.Box> kids = Boxes.children(b, moof.body, moof.end());
            Boxes.Box traf = Boxes.find(kids, "traf");
            if (traf == null) continue;
            List<Boxes.Box> tk = Boxes.children(b, traf.body, traf.end());
            Boxes.Box tfhd = Boxes.find(tk, "tfhd"), tfdt = Boxes.find(tk, "tfdt"), trun = Boxes.find(tk, "trun");
            if (tfhd == null || trun == null) continue;
            int hf = (int) (Boxes.u32(b, tfhd.body) & 0xffffff), at = tfhd.body + 8;
            long base = moof.at, defDur = t.defDuration, defSize = t.defSize, defFlags = t.defFlags;
            if ((hf & 1) != 0) { base = Boxes.u64(b, at); at += 8; }
            if ((hf & 2) != 0) at += 4;
            if ((hf & 8) != 0) { defDur = Boxes.u32(b, at); at += 4; }
            if ((hf & 0x10) != 0) { defSize = Boxes.u32(b, at); at += 4; }
            if ((hf & 0x20) != 0) defFlags = Boxes.u32(b, at);
            if (tfdt != null) {
                int v = b[tfdt.body] & 0xff;
                f.baseTime = v == 1 ? Boxes.u64(b, tfdt.body + 4) : Boxes.u32(b, tfdt.body + 4);
            }
            int rf = (int) (Boxes.u32(b, trun.body) & 0xffffff), rv = b[trun.body] & 0xff;
            long count = Boxes.u32(b, trun.body + 4);
            int p = trun.body + 8;
            long dataAt = base;
            if ((rf & 1) != 0) { dataAt = base + (int) Boxes.u32(b, p); p += 4; }
            long first = -1;
            if ((rf & 4) != 0) { first = Boxes.u32(b, p); p += 4; }
            int per = Integer.bitCount(rf & 0xf00) * 4;
            if (count < 0 || count > 100_000 || p + count * per > trun.end()) continue;
            long dts = Math.max(0, f.baseTime);
            boolean ok = true;
            for (int s = 0; s < count; s++) {
                Sample x = new Sample();
                x.kind = kind;
                x.duration = (rf & 0x100) != 0 ? Boxes.u32(b, p) : defDur; if ((rf & 0x100) != 0) p += 4;
                x.size = (int) ((rf & 0x200) != 0 ? Boxes.u32(b, p) : defSize); if ((rf & 0x200) != 0) p += 4;
                long flags = (rf & 0x400) != 0 ? Boxes.u32(b, p) : (s == 0 && first >= 0 ? first : defFlags);
                if ((rf & 0x400) != 0) p += 4;
                if ((rf & 0x800) != 0) { x.cto = rv == 0 ? (int) Boxes.u32(b, p) & 0x7fffffff : (int) Boxes.u32(b, p); p += 4; }
                x.sync = (flags & 0x10000) == 0;
                x.dts = dts;
                x.offset = (int) dataAt;
                dts += x.duration;
                dataAt += x.size;
                if (x.size < 0 || dataAt > n) { ok = false; break; }
                f.samples.add(x);
            }
            if (!ok) continue;
            f.duration = dts - Math.max(0, f.baseTime);
            out.add(f);
            i++;
        }
        return out;
    }

    // ------------------------------------------------------------- .mp4 ----

    /**
     * Fragmented MP4. Both tracks' init segments become one moov (track IDs 1 video, 2 audio);
     * every moof+mdat is copied as sent, with only its sequence number and track ID rewritten.
     * A reserved 'free' box after the moov
     * becomes a sidx at the end, so players can seek.
     */
    static final class Mp4 implements Writer {
        private static final int RESERVE = 256 * 1024;
        private final RandomAccessFile out;
        private final Track[] track = new Track[2];
        private final ArrayDeque<byte[]> pending = new ArrayDeque<>();
        private long pendingBytes, pos, reserveAt = -1, dataStart, videoEnd = -1, firstTime = -1;
        private int sequence = 1, skipped, pendingVideo, pendingAudio;
        private boolean header;
        private double origin = -1;   // broadcast time (s) the file's timeline starts at: tfdt is rebased to it
        private final List<long[]> refs = new ArrayList<>();   // {file offset of a video moof, its time}

        private final java.io.OutputStream stream;   // live to a LAN client: no reserve, no sidx, no seeking

        Mp4(File f) throws IOException { out = new RandomAccessFile(f, "rw"); out.setLength(0); stream = null; }

        /** A live fragmented MP4 to a LAN client (DLNA): moov, then each moof+mdat as it comes. */
        Mp4(java.io.OutputStream s) { out = null; stream = s; }

        @Override public void unit(int type, byte[] data, int n) throws IOException {
            if (type == Engine.REC_TS) return;
            int kind = type & 1;
            byte[] copy = Arrays.copyOf(data, n);
            if ((type & Engine.REC_INIT) != 0) {
                if (track[kind] == null) track[kind] = Track.parse(copy);   // the first one defines the file
                if (!header) maybeHeader(false);
                return;
            }
            if (!header) {
                byte[] tagged = new byte[n + 1];
                tagged[0] = (byte) type;
                System.arraycopy(copy, 0, tagged, 1, n);
                pending.add(tagged);
                pendingBytes += n;
                if (kind == 0) pendingVideo++; else pendingAudio++;
                maybeHeader(pendingBytes > (32 << 20) || pendingVideo > 4 || pendingAudio > 8);
                return;
            }
            segment(kind, copy, n);
        }

        private void maybeHeader(boolean force) throws IOException {
            if (!(track[0] != null && track[1] != null) && !(force && (track[0] != null || track[1] != null))) return;
            writeHeader();
            header = true;
            for (byte[] t : pending) {   // start the timeline at the earliest buffered fragment of either track
                int k = t[0] & 1;
                if (track[k] == null) continue;
                for (Fragment f : fragments(Arrays.copyOfRange(t, 1, t.length), t.length - 1, track[k], k))
                    if (f.baseTime >= 0) origin = origin < 0 ? f.baseTime / (double) track[k].timescale
                            : Math.min(origin, f.baseTime / (double) track[k].timescale);
            }
            while (!pending.isEmpty()) {
                byte[] t = pending.poll();
                segment(t[0] & 1, Arrays.copyOfRange(t, 1, t.length), t.length - 1);
            }
            pendingBytes = 0;
        }

        private int id(int kind) { return track[0] == null ? 1 : kind + 1; }

        private void writeHeader() throws IOException {
            ByteArrayOutputStream moov = new ByteArrayOutputStream();
            Track first = track[0] != null ? track[0] : track[1];
            byte[] fi = first.init;
            Boxes.Box fmoov = Boxes.find(Boxes.top(fi, fi.length), "moov");
            Boxes.Box mvhd = Boxes.find(Boxes.children(fi, fmoov.body, fmoov.end()), "mvhd");
            byte[] mv = Boxes.slice(fi, mvhd);
            int next = 8 + ((mv[8] & 0xff) == 1 ? 108 : 96);
            if (next + 4 <= mv.length) Boxes.put32(mv, next, 3);
            moov.write(mv);
            ByteArrayOutputStream mvex = new ByteArrayOutputStream();
            for (int k = 0; k < 2; k++) {
                Track t = track[k];
                if (t == null) continue;
                byte[] trak = Boxes.slice(t.init, t.trak);
                Boxes.Box tkhd = Boxes.find(Boxes.children(trak, 8, trak.length), "tkhd");
                if (tkhd != null) Boxes.put32(trak, tkhd.body + ((trak[tkhd.body] & 0xff) == 1 ? 20 : 12), id(k));
                moov.write(trak);
                Boxes.Box m = Boxes.find(Boxes.top(t.init, t.init.length), "moov");
                for (Boxes.Box x : Boxes.children(t.init, m.body, m.end())) {
                    if (x.type.equals("mvex"))
                        for (Boxes.Box y : Boxes.children(t.init, x.body, x.end()))
                            if (y.type.equals("trex")) {
                                byte[] trex = Boxes.slice(t.init, y);
                                Boxes.put32(trex, 12, id(k));
                                mvex.write(trex);
                            }
                }
            }
            moov.write(Boxes.wrap("mvex", mvex.toByteArray()));
            byte[] ftyp = Boxes.wrap("ftyp", "iso6".getBytes(StandardCharsets.ISO_8859_1), new byte[4],
                    "iso6isommp41dashcmfc".getBytes(StandardCharsets.ISO_8859_1));
            write(ftyp);
            write(Boxes.wrap("moov", moov.toByteArray()));
            if (stream != null) { dataStart = pos; return; }
            reserveAt = pos;
            byte[] free = new byte[RESERVE];
            System.arraycopy(Boxes.header("free", RESERVE), 0, free, 0, 8);
            write(free);
            dataStart = pos;
        }

        private void write(byte[] b) throws IOException { write(b, 0, b.length); }

        private void write(byte[] b, int at, int n) throws IOException {
            if (stream != null) stream.write(b, at, n); else out.write(b, at, n);
            pos += n;
        }

        private void segment(int kind, byte[] b, int n) throws IOException {
            Track t = track[kind];
            if (t == null) { skipped++; return; }
            List<Fragment> frags = fragments(b, n, t, kind);
            if (frags.isEmpty()) { skipped++; return; }
            for (Fragment f : frags) {
                byte[] moof = Arrays.copyOfRange(b, f.moof.at, f.moof.end());
                long moofAt = pos;
                if (origin < 0 && f.baseTime >= 0) origin = f.baseTime / (double) t.timescale;
                long shift = origin < 0 ? 0 : Math.round(origin * t.timescale);
                long time = f.baseTime < 0 ? -1 : Math.max(0, f.baseTime - shift);
                for (Boxes.Box x : Boxes.children(moof, 8, moof.length)) {
                    if (x.type.equals("mfhd")) Boxes.put32(moof, x.body + 4, sequence++);
                    if (!x.type.equals("traf")) continue;
                    for (Boxes.Box y : Boxes.children(moof, x.body, x.end())) {
                        if (y.type.equals("tfdt") && time >= 0) {   // decode time only; samples untouched
                            if ((moof[y.body] & 0xff) == 1) Boxes.put64(moof, y.body + 4, time);
                            else Boxes.put32(moof, y.body + 4, time);
                        }
                        if (!y.type.equals("tfhd")) continue;
                        Boxes.put32(moof, y.body + 4, id(kind));
                        if ((Boxes.u32(moof, y.body) & 1) != 0)   // explicit base offset: move it with the moof
                            Boxes.put64(moof, y.body + 8, moofAt + (Boxes.u64(moof, y.body + 8) - f.moof.at));
                    }
                }
                write(moof);
                write(b, f.mdat.at, f.mdat.size);
                if (stream != null) stream.flush();
                if (kind == 0 || track[0] == null) {
                    if (firstTime < 0) firstTime = time;
                    refs.add(new long[]{moofAt, time});
                    videoEnd = time + f.duration;
                }
            }
        }

        @Override public void finish() throws IOException {
            try {
                if (!header && (track[0] != null || track[1] != null)) maybeHeader(true);
                if (stream == null && header && !refs.isEmpty() && refs.get(0)[1] >= 0) writeSidx();
            } finally { if (out != null) out.close(); }
        }

        private void writeSidx() throws IOException {
            int max = (RESERVE - 8 - 40) / 12;
            List<long[]> r = new ArrayList<>(refs);   // merge neighbours until they fit
            while (r.size() > max) {
                List<long[]> m = new ArrayList<>();
                for (int i = 0; i < r.size(); i += 2) m.add(r.get(i));
                r = m;
            }
            int count = r.size(), size = 40 + 12 * count;
            byte[] s = new byte[size];
            System.arraycopy(Boxes.header("sidx", size), 0, s, 0, 8);
            s[8] = 1;                                         // version 1
            Boxes.put32(s, 12, 1);                            // reference_ID: the first track
            Track t = track[0] != null ? track[0] : track[1];
            Boxes.put32(s, 16, t.timescale);
            Boxes.put64(s, 20, Math.max(0, r.get(0)[1]));
            Boxes.put64(s, 28, RESERVE - size);               // anchor (after sidx) to the first media byte
            s[38] = (byte) (count >> 8); s[39] = (byte) count;
            for (int i = 0; i < count; i++) {
                long from = i == 0 ? dataStart : r.get(i)[0], to = i + 1 < count ? r.get(i + 1)[0] : pos;
                long dur = (i + 1 < count ? r.get(i + 1)[1] : videoEnd) - r.get(i)[1];
                Boxes.put32(s, 40 + 12 * i, Math.min(0x7fffffffL, to - from));
                Boxes.put32(s, 44 + 12 * i, Math.max(0, Math.min(0xffffffffL, dur)));
                Boxes.put32(s, 48 + 12 * i, 0x90000000L);     // starts with SAP, type 1
            }
            out.seek(reserveAt);
            out.write(s);
            out.write(Boxes.header("free", RESERVE - size));
        }

        @Override public long bytes() { return pos; }
        @Override public double seconds() {
            Track t = track[0] != null ? track[0] : track[1];
            return t == null || firstTime < 0 || videoEnd < 0 ? 0 : (videoEnd - firstTime) / (double) t.timescale;
        }
        @Override public int skipped() { return skipped; }
    }

    // ------------------------------------------------------------- .mkv ----

    /**
     * Matroska for clear ATSC 3.0 services. The broadcast's samples become SimpleBlocks in
     * clusters that start at video keyframes, interleaved by time, with Cues for seeking. HEVC is
     * V_MPEGH/ISO/HEVC (CodecPrivate: the hvcC record). AC-4 has no registered Matroska codec ID;
     * it's stored as A_AC4 with its dac4 record, which X1 TV reads but most other players won't.
     */
    static final class Mkv implements Writer {
        private final RandomAccessFile out;
        private final Track[] track = new Track[2];
        private final ArrayDeque<Object[]>[] queue = newQueues();   // {Sample, byte[] data} by kind
        private long segmentStart, seekHeadAt, durationAt, infoAt, tracksAt, pos;
        private long clusterTime = -1, lastMs, firstMs = -1, base = -1;
        private int skipped;
        private boolean header;
        private ByteArrayOutputStream cluster;
        private long clusterAt;
        private final List<long[]> cues = new ArrayList<>();   // {ms, cluster offset from segment start}

        @SuppressWarnings("unchecked")
        private static ArrayDeque<Object[]>[] newQueues() { return new ArrayDeque[]{new ArrayDeque<>(), new ArrayDeque<>()}; }

        Mkv(File f) throws IOException { out = new RandomAccessFile(f, "rw"); out.setLength(0); }

        @Override public void unit(int type, byte[] data, int n) throws IOException {
            if (type == Engine.REC_TS) return;
            int kind = type & 1;
            byte[] b = Arrays.copyOf(data, n);
            if ((type & Engine.REC_INIT) != 0) {
                if (track[kind] == null) {
                    Track t = Track.parse(b);
                    track[kind] = t;
                }
                return;
            }
            Track t = track[kind];
            if (t == null) { skipped++; return; }
            List<Fragment> frags = fragments(b, n, t, kind);
            if (frags.isEmpty()) { skipped++; return; }
            for (Fragment f : frags)
                for (Sample s : f.samples) queue[kind].add(new Object[]{s, Arrays.copyOfRange(b, s.offset, s.offset + s.size)});
            drain(false);
        }

        private long ms(Sample s) {
            Track t = track[s.kind];
            return (s.dts + s.cto) * 1000 / t.timescale;
        }

        /** Writes samples in time order while both tracks have some (or either, at the end). */
        private void drain(boolean all) throws IOException {
            for (;;) {
                boolean hv = !queue[0].isEmpty(), ha = !queue[1].isEmpty();
                boolean v = track[0] != null, a = track[1] != null;
                if (!hv && !ha) return;
                int k;
                if (hv && ha) k = ms((Sample) queue[0].peek()[0]) <= ms((Sample) queue[1].peek()[0]) ? 0 : 1;
                else if (all || !(v && a) || (hv ? queue[0].size() > 600 : queue[1].size() > 900)) k = hv ? 0 : 1;
                else return;
                Object[] x = queue[k].poll();
                block((Sample) x[0], (byte[]) x[1]);
            }
        }

        private void block(Sample s, byte[] data) throws IOException {
            if (!header) {
                if (s.kind == 0 && !s.sync) return;   // start on a keyframe
                writeHeader();
                header = true;
            }
            long raw = ms(s);
            if (base < 0) base = raw;                 // the file's timeline starts at zero
            long ms = Math.max(0, raw - base);
            if (firstMs < 0) firstMs = ms;
            boolean videoKey = s.kind == 0 && s.sync;
            if (cluster == null || (videoKey && ms - clusterTime >= 1000) || ms - clusterTime > 30000 || ms < clusterTime - 30000) {
                flushCluster();
                cluster = new ByteArrayOutputStream();
                clusterTime = ms;
                clusterAt = pos;
                Ebml.uint(cluster, 0xE7, ms);   // Timestamp
                if (videoKey || track[0] == null) cues.add(new long[]{ms, clusterAt - segmentStart});
            }
            int rel = (int) (ms - clusterTime);
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            b.write(0x80 | (s.kind + 1));
            b.write(rel >> 8);
            b.write(rel);
            b.write(s.sync ? 0x80 : 0);
            b.write(data);
            Ebml.element(cluster, 0xA3, b.toByteArray());   // SimpleBlock
            lastMs = Math.max(lastMs, ms + (s.duration * 1000 / track[s.kind].timescale));
        }

        private void flushCluster() throws IOException {
            if (cluster == null) return;
            ByteArrayOutputStream c = new ByteArrayOutputStream();
            Ebml.element(c, 0x1F43B675, cluster.toByteArray());
            write(c.toByteArray());
            cluster = null;
        }

        private void write(byte[] b) throws IOException { out.write(b); pos += b.length; }

        private void writeHeader() throws IOException {
            ByteArrayOutputStream h = new ByteArrayOutputStream();
            ByteArrayOutputStream e = new ByteArrayOutputStream();
            Ebml.uint(e, 0x4286, 1); Ebml.uint(e, 0x42F7, 1); Ebml.uint(e, 0x42F2, 4); Ebml.uint(e, 0x42F3, 8);
            Ebml.string(e, 0x4282, "matroska"); Ebml.uint(e, 0x4287, 4); Ebml.uint(e, 0x4285, 2);
            Ebml.element(h, 0x1A45DFA3, e.toByteArray());
            Ebml.id(h, 0x18538067);                           // Segment, size patched at the end
            h.write(new byte[]{0x01, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF});
            write(h.toByteArray());
            segmentStart = pos;
            seekHeadAt = pos;
            write(Ebml.voidElement(96));                      // becomes the SeekHead
            infoAt = pos;
            ByteArrayOutputStream info = new ByteArrayOutputStream();
            Ebml.uint(info, 0x2AD7B1, 1_000_000);             // TimestampScale: 1 ms
            Ebml.string(info, 0x4D80, "X1 TV");
            Ebml.string(info, 0x5741, "X1 TV DVR");
            ByteArrayOutputStream inf = new ByteArrayOutputStream();
            Ebml.id(inf, 0x1549A966);
            Ebml.size8(inf, info.size() + 11);
            long infoBody = pos + inf.size();
            inf.write(info.toByteArray());
            durationAt = infoBody + info.size() + 3;
            Ebml.id(inf, 0x4489);                             // Duration (float, patched)
            inf.write(0x88);
            inf.write(new byte[8]);
            write(inf.toByteArray());
            tracksAt = pos;
            ByteArrayOutputStream tracks = new ByteArrayOutputStream();
            for (int k = 0; k < 2; k++) if (track[k] != null) tracks.write(trackEntry(k));
            ByteArrayOutputStream tr = new ByteArrayOutputStream();
            Ebml.element(tr, 0x1654AE6B, tracks.toByteArray());
            write(tr.toByteArray());
        }

        private byte[] trackEntry(int k) throws IOException {
            Track t = track[k];
            ByteArrayOutputStream e = new ByteArrayOutputStream();
            Ebml.uint(e, 0xD7, k + 1);
            Ebml.uint(e, 0x73C5, k + 1);
            Ebml.uint(e, 0x83, k == 0 ? 1 : 2);
            Ebml.uint(e, 0x9C, 0);                            // FlagLacing
            String id;
            byte[] priv = null;
            Boxes.Box entry = t.entry;
            int inner = entry.body + (k == 0 ? 78 : 28);
            List<Boxes.Box> boxes = inner <= entry.end() ? Boxes.children(t.init, inner, entry.end()) : null;
            switch (t.fourcc) {
                case "hvc1": case "hev1": id = "V_MPEGH/ISO/HEVC"; priv = body(t.init, Boxes.find(boxes, "hvcC")); break;
                case "avc1": case "avc3": id = "V_MPEG4/ISO/AVC"; priv = body(t.init, Boxes.find(boxes, "avcC")); break;
                case "ac-4": id = "A_AC4"; priv = body(t.init, Boxes.find(boxes, "dac4")); break;
                case "ec-3": id = "A_EAC3"; break;
                case "ac-3": id = "A_AC3"; break;
                case "mp4a": id = "A_AAC"; priv = aacConfig(t.init, Boxes.find(boxes, "esds")); break;
                default: id = k == 0 ? "V_UNKNOWN/" + t.fourcc : "A_UNKNOWN/" + t.fourcc;
            }
            Ebml.string(e, 0x86, id);
            if (priv != null) Ebml.element(e, 0x63A2, priv);
            if (k == 0) {
                ByteArrayOutputStream v = new ByteArrayOutputStream();
                Ebml.uint(v, 0xB0, t.width);
                Ebml.uint(v, 0xBA, t.height);
                Ebml.uint(v, 0x54B0, Math.round(t.height * 16 / 9f));   // display 16:9
                Ebml.uint(v, 0x54BA, t.height);
                Ebml.element(e, 0xE0, v.toByteArray());
            } else {
                ByteArrayOutputStream a = new ByteArrayOutputStream();
                Ebml.floatValue(a, 0xB5, t.rate > 0 ? t.rate : 48000);
                Ebml.uint(a, 0x9F, t.channels > 0 ? t.channels : 2);
                Ebml.element(e, 0xE1, a.toByteArray());
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Ebml.element(out, 0xAE, e.toByteArray());
            return out.toByteArray();
        }

        private static byte[] body(byte[] b, Boxes.Box x) {
            return x == null ? null : Arrays.copyOfRange(b, x.body, x.end());
        }

        /** AudioSpecificConfig from esds' DecoderSpecificInfo (tag 5). */
        private static byte[] aacConfig(byte[] b, Boxes.Box esds) {
            if (esds == null) return null;
            for (int i = esds.body + 4; i + 2 < esds.end(); i++) {
                if (b[i] != 5) continue;
                int len = 0, at = i + 1;
                for (int k = 0; k < 4 && at < esds.end(); k++) {
                    int c = b[at++] & 0xff;
                    len = len << 7 | (c & 0x7f);
                    if ((c & 0x80) == 0) break;
                }
                if (len > 0 && len < 64 && at + len <= esds.end()) return Arrays.copyOfRange(b, at, at + len);
            }
            return null;
        }

        @Override public void finish() throws IOException {
            try {
                drain(true);
                flushCluster();
                if (!header) return;
                long cuesAt = pos;
                ByteArrayOutputStream cs = new ByteArrayOutputStream();
                for (long[] c : cues) {
                    ByteArrayOutputStream point = new ByteArrayOutputStream(), positions = new ByteArrayOutputStream();
                    Ebml.uint(point, 0xB3, c[0]);
                    Ebml.uint(positions, 0xF7, track[0] != null ? 1 : 2);
                    Ebml.uint(positions, 0xF1, c[1]);
                    Ebml.element(point, 0xB7, positions.toByteArray());
                    Ebml.element(cs, 0xBB, point.toByteArray());
                }
                ByteArrayOutputStream cuesBox = new ByteArrayOutputStream();
                Ebml.element(cuesBox, 0x1C53BB6B, cs.toByteArray());
                write(cuesBox.toByteArray());
                // SeekHead in the reserved space: Info, Tracks, Cues.
                ByteArrayOutputStream seeks = new ByteArrayOutputStream();
                long[][] targets = {{0x1549A966, infoAt}, {0x1654AE6B, tracksAt}, {0x1C53BB6B, cuesAt}};
                for (long[] t : targets) {
                    ByteArrayOutputStream seek = new ByteArrayOutputStream(), sid = new ByteArrayOutputStream();
                    Ebml.id(sid, (int) t[0]);
                    Ebml.element(seek, 0x53AB, sid.toByteArray());
                    Ebml.uint(seek, 0x53AC, t[1] - segmentStart);
                    Ebml.element(seeks, 0x4DBB, seek.toByteArray());
                }
                ByteArrayOutputStream sh = new ByteArrayOutputStream();
                Ebml.element(sh, 0x114D9B74, seeks.toByteArray());
                byte[] head = sh.toByteArray();
                if (head.length + 2 <= 96) {
                    out.seek(seekHeadAt);
                    out.write(head);
                    out.write(Ebml.voidElement(96 - head.length));
                }
                out.seek(durationAt);
                out.writeDouble(Math.max(0, lastMs - Math.max(0, firstMs)));
                out.seek(segmentStart - 8);
                long size = pos - segmentStart;
                byte[] s8 = new byte[8];
                s8[0] = 0x01;
                for (int i = 1; i < 8; i++) s8[i] = (byte) (size >>> (8 * (7 - i)));
                out.write(s8);
            } finally { out.close(); }
        }

        @Override public long bytes() { return pos + (cluster == null ? 0 : cluster.size()); }
        @Override public double seconds() { return firstMs < 0 ? 0 : (lastMs - firstMs) / 1000.0; }
        @Override public int skipped() { return skipped; }
    }

    /** EBML (Matroska) element encoding. */
    static final class Ebml {
        static void id(ByteArrayOutputStream o, int id) {
            if ((id & 0xFF000000) != 0) o.write(id >>> 24);
            if ((id & 0xFFFF0000) != 0) o.write(id >>> 16);
            if ((id & 0xFFFFFF00) != 0) o.write(id >>> 8);
            o.write(id);
        }
        static void size(ByteArrayOutputStream o, long n) {
            int len = 1;
            while (len < 8 && n >= (1L << (7 * len)) - 1) len++;
            for (int i = len - 1; i >= 0; i--) {
                int v = (int) (n >>> (8 * i)) & 0xff;
                if (i == len - 1) v |= 0x100 >> len;
                o.write(v);
            }
        }
        static void size8(ByteArrayOutputStream o, long n) {
            o.write(0x01);
            for (int i = 6; i >= 0; i--) o.write((int) (n >>> (8 * i)));
        }
        static void element(ByteArrayOutputStream o, int id, byte[] body) {
            id(o, id);
            size(o, body.length);
            o.write(body, 0, body.length);
        }
        static void uint(ByteArrayOutputStream o, int id, long v) {
            int len = 1;
            while (len < 8 && (v >>> (8 * len)) != 0) len++;
            byte[] b = new byte[len];
            for (int i = 0; i < len; i++) b[i] = (byte) (v >>> (8 * (len - 1 - i)));
            element(o, id, b);
        }
        static void string(ByteArrayOutputStream o, int id, String s) { element(o, id, s.getBytes(StandardCharsets.UTF_8)); }
        static void floatValue(ByteArrayOutputStream o, int id, double v) {
            long bits = Double.doubleToLongBits(v);
            byte[] b = new byte[8];
            for (int i = 0; i < 8; i++) b[i] = (byte) (bits >>> (8 * (7 - i)));
            element(o, id, b);
        }
        static byte[] voidElement(int total) {   // total bytes, >= 2
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.write(0xEC);
            if (total - 2 < 127) { o.write(0x80 | (total - 2)); o.write(new byte[total - 2], 0, total - 2); }
            else { o.write(0x40 | ((total - 3) >> 8)); o.write(total - 3); o.write(new byte[total - 3], 0, total - 3); }
            return o.toByteArray();
        }
    }
}
