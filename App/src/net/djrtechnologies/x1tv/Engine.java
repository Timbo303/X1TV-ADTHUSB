// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import java.nio.ByteBuffer;

/** Thin binding to the native tuner engine (App/jni/engine.c). */
final class Engine {
    static final int VIDEO = 0, AUDIO = 1;
    static final int CODEC_MPEG2 = 1, CODEC_AVC = 2, CODEC_HEVC = 3, CODEC_AC3 = 4, CODEC_EAC3 = 5,
            CODEC_AC4 = 6, CODEC_AAC = 7, CODEC_MPA = 8,
            // engine.h: the rest the box decodes. MPA is MPEG-1/2 audio layers I-III.
            CODEC_MPEG4 = 9, CODEC_AV1 = 10, CODEC_VP9 = 11, CODEC_VC1 = 12, CODEC_AVS = 13, CODEC_AVS2 = 14,
            CODEC_DTS = 15, CODEC_OPUS = 16, CODEC_FLAC = 17, CODEC_ALAC = 18, CODEC_MPEGH = 19, CODEC_IMSC = 20;
    static final int FLAG_KEY = 1, FLAG_START = 2, FLAG_TRACK = 8;   // TRACK: audio restarts on another track
    static final int FLAG_DAMAGED = 16;   // Packets were lost in the last 2 s (weak signal): play everything, like a TV
    /** Multiview outputs beside the main selection: views 1..VIEWS (engine.h X1_MAX_VIEWS). */
    static final int VIEWS = 8;

    static { System.loadLibrary("x1tv"); }

    private final long handle;

    private Engine(long handle) { this.handle = handle; }

    static Engine open(int fd, String[] error) {
        long h = nativeOpen(fd, error);
        return h == 0 ? null : new Engine(h);
    }

    void close() { nativeClose(handle); }

    int select(Channel c) {
        int[] spec = new int[15];
        spec[0] = c.hz; spec[1] = c.standard; spec[2] = c.tsid; spec[3] = c.plps.length;
        for (int i = 0; i < 4 && i < c.plps.length; i++) spec[4 + i] = c.plps[i];
        spec[8] = c.number; spec[9] = c.major; spec[10] = c.minor;
        spec[11] = c.vpid; spec[12] = c.vtype; spec[13] = c.apid; spec[14] = c.atype;
        return nativeSelect(handle, spec, c.name);
    }

    /** Tunes c's multiplex for its signaling and guide only: no audio or video is delivered. */
    int harvest(Channel c) {
        int[] spec = new int[15];
        spec[0] = c.hz; spec[1] = c.standard; spec[2] = c.tsid; spec[3] = c.plps.length;
        for (int i = 0; i < 4 && i < c.plps.length; i++) spec[4 + i] = c.plps[i];
        spec[8] = -1;
        return nativeSelect(handle, spec, "");
    }

    void stop() { nativeStop(handle); }

    /**
     * Shows c in a Multiview output (view 1..VIEWS) from the tuned multiplex, independent of the
     * main selection; null turns the view off. Its audio is queued only while audio is true.
     * Returns the view's serial for Player.expect(); read it with Player(..., view, ...).
     */
    int view(int view, Channel c, boolean audio) {
        int[] spec = c == null ? null : new int[]{c.number, c.vpid, c.vtype, c.apid, c.atype};
        return nativeView(handle, view, spec, audio);
    }

    /** One tuner: Multiview screens must share the multiplex (and ATSC 3.0 PLPs) being received. */
    static boolean sameMultiplex(Channel a, Channel b) {
        return a != null && b != null && a.hz == b.hz && a.standard == b.standard
                && (a.standard != 3 || java.util.Arrays.equals(a.plps, b.plps));
    }

    int broadband(int serial, int service, int kind, byte[] init, byte[] segment) {
        return nativeBroadband(handle, serial, service, kind, init, segment);
    }

    int read(int kind, ByteBuffer buffer, long[] meta, int timeoutMs) {
        return nativeRead(handle, kind, buffer, meta, timeoutMs);
    }

    void presented(int serial, int kind) { nativeMarkPresented(handle, serial, kind); }

    /** See Status for the layout. Reads the demodulator only when signal is true. */
    Status status(boolean signal) {
        return status(signal, false);
    }

    Status status(boolean signal, boolean detailed) {
        double[] v = new double[34];
        int[] m = detailed ? new int[36] : null;
        byte[] data = detailed ? new byte[32 + 8192] : null;
        nativeStatus(handle, signal, v, m, data);
        Status s = new Status(v);
        if (detailed && m[0] != 0) s.report = new SignalReport(m, data);
        return s;
    }

    String scan(int hz) { return nativeScan(handle, hz); }

    /** One audio track of the playing ATSC 1.0 program (from its PMT). kind: engine.c Track kinds. */
    static final class AudioTrack {
        final int pid, codec, kind, layout;
        final String lang;          // ISO 639-2, or "" when not signalled
        final boolean playing;
        AudioTrack(int pid, int codec, int kind, int layout, String lang, boolean playing) {
            this.pid = pid; this.codec = codec; this.kind = kind; this.layout = layout; this.lang = lang; this.playing = playing;
        }
    }

    /**
     * A caption service the broadcast announces: ATSC 1.0 caption_service_descriptor (A/65), or an
     * ATSC 3.0 IMSC1 caption route (imsc; number is the route's TSI).
     */
    static final class CaptionService {
        final int number;           // CEA-708 service number, the CEA-608 field (1 or 2), or a TSI
        final boolean digital, imsc, easyReader, wide;
        final String lang;
        CaptionService(int number, int type, String lang, boolean easyReader, boolean wide) {
            this.number = number; this.digital = type == 1; this.imsc = type == 2; this.lang = lang;
            this.easyReader = easyReader; this.wide = wide;
        }
    }

    /**
     * The playing program's audio tracks and announced caption services. ATSC 1.0: from the PMT;
     * ATSC 3.0: the service's audio and IMSC1 caption routes (pid = TSI), described by its MPD.
     */
    void tracks(java.util.List<AudioTrack> audio, java.util.List<CaptionService> captions) {
        String text = nativeTracks(handle);
        if (text == null) return;
        for (String line : text.split("\n")) {
            String[] f = line.trim().split(" ");
            try {
                if (f.length >= 7 && f[0].equals("A"))
                    audio.add(new AudioTrack(Integer.parseInt(f[1]), Integer.parseInt(f[2]), Integer.parseInt(f[3]),
                            Integer.parseInt(f[4]), lang3(f[5]), f[6].equals("1")));
                else if (f.length >= 6 && f[0].equals("C"))
                    captions.add(new CaptionService(Integer.parseInt(f[1]), Integer.parseInt(f[2]), lang3(f[3]),
                            f[4].equals("1"), f[5].equals("1")));
            } catch (NumberFormatException ignored) { }
        }
    }

    /** ISO 639-2 (three letters) for a language code: MPDs may give two-letter codes (RFC 5646). */
    private static String lang3(String code) {
        if (code.equals("-")) return "";
        if (code.length() != 2) return code;
        try { return new java.util.Locale(code).getISO3Language(); } catch (java.util.MissingResourceException e) { return code; }
    }

    /** Plays another audio track of the playing program (its PID, ATSC 3.0 its TSI; 0 = the broadcast's first). */
    boolean selectAudio(int pid) { return nativeSelectAudio(handle, pid) != 0; }

    /** ATSC 3.0: delivers this IMSC1 caption route (TSI) of the playing service; 0 = none. */
    void captionRoute(int tsi) { nativeText(handle, tsi); }

    /** One IMSC1 document of that route. meta: [0] its pts (us), [1] its serial. 0 on timeout. */
    /**
     * An ATSC 3.0 channel's media headers as its init segment carries them, in the clear even on
     * a protected service: kind VIDEO its parameter sets (Annex B), AUDIO its decoder configuration
     * (AC-4: the dac4). byte 0 is the codec (CODEC_*). Null until the multiplex has carried them.
     */
    byte[] headers(Channel c, int kind) {
        return c == null || c.standard != 3 ? null : nativeHeaders(handle, c.number, kind == AUDIO ? 1 : 0);
    }

    /** ATSC 1.0: per-PID statistics of the tuned multiplex (engine.c x1e_pids); "" otherwise. */
    String pids() { return nativePids(handle); }

    int readText(ByteBuffer buffer, long[] meta, int timeoutMs) { return nativeReadText(handle, buffer, meta, timeoutMs); }

    /** Recording: one program of the tuned multiplex (X1 TV's DVR). See engine.h x1e_record. */
    static final int REC_TS = 8, REC_INIT = 0x10, REC_DAMAGED = 0x20;

    void record(Channel c) { nativeRecord(handle, c.standard, c.number); }

    void stopRecording() { nativeRecord(handle, 0, 0); }

    /** LAN stream taps 1..TAPS-1, independent of the DVR's (tap 0). Same units as recordRead. */
    static final int TAPS = 4;
    void tap(int tap, Channel c) { nativeRecordTap(handle, tap, c == null ? 0 : c.standard, c == null ? 0 : c.number); }
    int tapRead(int tap, ByteBuffer buffer, long[] meta, int timeoutMs) {
        return nativeRecordTapRead(handle, tap, buffer, meta, timeoutMs);
    }

    /** Next recorded unit: bytes, 0 when none, negative when buffer needs that many. meta: type, toi, dropped. */
    int recordRead(ByteBuffer buffer, long[] meta, int timeoutMs) {
        return nativeRecordRead(handle, buffer, meta, timeoutMs);
    }

    /** A delivered file (ESG, SLS, PSIP EIT/ETT JSON, LLS table) or null when none is waiting. */
    static final class Delivered {
        final String name, type;
        final int service, rf;
        final byte[] data;

        Delivered(String name, String type, int service, int hz, byte[] data) {
            this.name = name; this.type = type; this.service = service; this.data = data;
            int channel = 2;
            while (channel <= Channel.MAX_RF && Channel.hzFor(channel) != hz) channel++;
            rf = channel <= Channel.MAX_RF ? channel : 0;
        }
    }

    Delivered nextObject() {
        String[] meta = new String[2];
        int[] ids = new int[2];
        byte[] data = nativeNextObject(handle, meta, ids);
        return data == null ? null : new Delivered(meta[0], meta[1], ids[0], ids[1], data);
    }

    static final class Status {
        SignalReport report;
        final int serial, standard, tsid, programs, msTuned, msVideo, msAudio;
        final boolean locked, snrValid, rssiValid, sameMultiplex, sqValid;
        final double snr, rssi, sq;   // sq: symbol quality, percent of error-free data after FEC
        final long bytes, continuityErrors;
        final long sampleNs;
        final double tsBps;
        final String multicast, signaling;

        Status(double[] v) {
            serial = (int) v[0]; standard = (int) v[1]; locked = v[2] != 0; snrValid = v[3] != 0; snr = v[4];
            rssiValid = v[5] != 0; rssi = v[6]; tsid = (int) v[7]; programs = (int) v[8]; msTuned = (int) v[9];
            msVideo = (int) v[10]; msAudio = (int) v[11]; sameMultiplex = v[12] != 0; bytes = (long) v[13];
            continuityErrors = (long) v[14];
            sampleNs = (long)v[15];
            tsBps = v[16];
            String video = endpoint((long)v[17], (int)v[18]), audio = endpoint((long)v[19], (int)v[20]);
            multicast = video.equals(audio) ? video : video.isEmpty() ? audio : audio.isEmpty() ? video
                    : "V " + video + "\nA " + audio;
            signaling = endpoint((long)v[21], (int)v[22]);
            sqValid = v.length > 24 && v[23] != 0;
            sq = v.length > 24 ? v[24] : 0;
            if (v.length > 31) {
                rateAll = v[25]; ratePayload = v[26]; rateVideo = v[27]; rateAudio = v[28]; rateSignaling = v[29];
                rateSeconds = v[30]; rateClock = (int) v[31];
            }
            mediaVideo = v.length > 33 ? v[32] : -1;
            mediaAudio = v.length > 33 ? v[33] : -1;
        }

        // Live bitrates, bits/s over the last 1 s window (native bitrate.h); rateClock 0 = none yet,
        // 1 = timed by the stream's PCR (ATSC 1.0), 2 = timed by arrival on USB transfer boundaries (ATSC 3.0).
        double rateAll, ratePayload, rateVideo, rateAudio, rateSignaling, rateSeconds;
        int rateClock;
        // Media bitrates, bits/s per 1 s of presentation time: each frame's size as broadcast, spread
        // over its own duration (native bitrate.h X1MediaRate). -1 = not measured yet.
        double mediaVideo = -1, mediaAudio = -1;

        static String endpoint(long ip, int port) {
            if ((ip >>> 28) != 14 || port <= 0 || port > 65535) return "";
            return (ip >>> 24) + "." + ((ip >>> 16) & 255) + "." + ((ip >>> 8) & 255) + "." + (ip & 255) + ":" + port;
        }
    }

    private static native long nativeOpen(int fd, String[] error);
    private static native void nativeClose(long h);
    private static native int nativeSelect(long h, int[] spec, String name);
    private static native void nativeStop(long h);
    private static native String nativeTracks(long h);
    private static native int nativeSelectAudio(long h, int pid);
    private static native void nativeText(long h, int tsi);
    private static native byte[] nativeHeaders(long h, int service, int kind);
    private static native String nativePids(long h);
    private static native int nativeReadText(long h, ByteBuffer buffer, long[] meta, int timeoutMs);
    private static native int nativeView(long h, int view, int[] spec, boolean audio);
    private static native int nativeBroadband(long h, int serial, int service, int kind, byte[] init, byte[] segment);
    private static native int nativeRead(long h, int kind, ByteBuffer buffer, long[] meta, int timeoutMs);
    private static native void nativeMarkPresented(long h, int serial, int kind);
    private static native void nativeStatus(long h, boolean signal, double[] out, int[] monitor, byte[] data);
    private static native String nativeScan(long h, int hz);
    private static native byte[] nativeNextObject(long h, String[] meta, int[] ids);
    private static native int nativeRecord(long h, int standard, int number);
    private static native int nativeRecordRead(long h, ByteBuffer buffer, long[] meta, int timeoutMs);
    private static native int nativeRecordTap(long h, int tap, int standard, int number);
    private static native int nativeRecordTapRead(long h, int tap, ByteBuffer buffer, long[] meta, int timeoutMs);

    /**
     * Sets how many buffers a window's queue may hand out at once (jni.c); the new count, or -1.
     * For the GPU deinterlacer, after a decoder that drew on the same window left it with fewer.
     */
    static int surfaceBuffers(android.view.Surface s, int dequeued) {
        try { return nativeSurfaceBuffers(s, dequeued); } catch (UnsatisfiedLinkError e) { return -1; }
    }
    private static native int nativeSurfaceBuffers(android.view.Surface s, int dequeued);
}
