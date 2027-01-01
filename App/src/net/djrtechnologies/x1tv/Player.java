// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.graphics.SurfaceTexture;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Plays the engine's access units. Video: hardware MediaCodec to a Surface,
 * first frame of every channel change rendered immediately. Audio: Dolby
 * bitstreams straight to the platform (MS12) when it accepts them, otherwise
 * decoded with MediaCodec. A shared clock starts when matching audio is ready.
 */
final class Player {
    interface Listener {
        void onFirstFrame(int serial);
        void onVideoSize(int width, int height);
        void onAspect(float displayAspect);
        void onPlaying(int serial, boolean withAudio);
        /** Whether the pictures are progressive: HEVC/H.264 SPS, MPEG-2 sequence extension. */
        default void onScan(int serial, boolean progressive) {}
        /** The picture size the stream itself signals (sequence header / SPS), before or without decoding. */
        default void onStreamSize(int serial, int codec, int width, int height) {}
        /** This box can't decode the channel's video (codec or size beyond its decoders). */
        default void onUnsupported(int serial, String why) {}
        /** This box can't play the channel's sound. */
        default void onAudioUnsupported(int serial, String why) {}
        /**
         * Closed caption data (CEA-608/708 cc_data triples: type, byte 1, byte 2; valid ones only),
         * handed over as its picture is shown, in presentation order. Main screen only. On the video thread.
         */
        default void onCaptions(int serial, byte[] triples) {}
        /**
         * One ATSC 3.0 IMSC1 caption document (TTML) of the route Engine.captionRoute chose, as it
         * arrives (ahead of its pictures): ptsUs is its start on the video's timeline. On its own thread.
         */
        default void onCaptionDocument(int serial, long ptsUs, byte[] ttml) {}
        /** The codec actually playing, as a label (kind: Engine.VIDEO or Engine.AUDIO). */
        default void onCodec(int serial, int kind, String label) {}
        /** The picture's dynamic range as the stream signals it (Hdr.hevc): "HDR10", "HLG"..., "" for SDR. */
        default void onHdr(int serial, String label) {}
    }

    private static final String TAG = "X1Player";
    private int hdrSerial = -1;
    private String hdrLabel = "";
    private static final long AUDIO_WAIT_NS = 2_500_000_000L;   // Then start silent.
    // Direct (offload) tracks start once their buffer fills, so the buffer is the start latency:
    // 12 KB is ~0.25 s of 384 kb/s AC-3 and still holds several of the largest E-AC-3 frames.
    private static final int DIRECT_BUFFER = 12 * 1024;

    private final Engine engine;
    private final Surface surface;
    private final Listener listener;
    private final int view;                  // 0: the main selection; 1..Engine.VIEWS: Multiview
    private volatile boolean running = true;
    private final Thread videoThread, audioThread;
    private volatile boolean muted;
    private volatile boolean audioWanted;    // false: video only, on its own clock
    private volatile long frameInterval;     // Multiview pacing: shortest gap between pictures, us (0 = all)
    private volatile boolean crowded;        // Multiview with many screens: field-coded SD skips B-frames
    private volatile boolean audioRestart;   // Video moved the clock back: start the sound again on it

    // Clock, guarded by "this".
    private int clockSerial = -1;
    private boolean clockRunning, expectVideo = true;
    private long basePts, baseNanos, firstVideoPts = Long.MIN_VALUE, firstVideoNanos;

    Player(Engine engine, Surface surface, Listener listener) {
        this(engine, surface, listener, 0, true);
    }

    /** A player for one engine output: view 0 is the main selection, 1..Engine.VIEWS Multiview. */
    Player(Engine engine, Surface surface, Listener listener, int view, boolean audio) {
        this.engine = engine;
        this.surface = surface;
        this.listener = listener;
        this.view = view;
        this.audioWanted = audio;
        videoThread = new Thread(this::videoLoop, view == 0 ? "x1-video" : "x1-video-" + view);
        audioThread = new Thread(this::audioLoop, view == 0 ? "x1-audio" : "x1-audio-" + view);
        videoThread.setPriority(Thread.MAX_PRIORITY);
        audioThread.setPriority(Thread.MAX_PRIORITY);
        videoThread.start();
        audioThread.start();
    }

    /** Called right after Engine.select() with the serial it returned. */
    synchronized void expect(int serial, boolean hasVideo) {
        if (serial == clockSerial) { expectVideo = hasVideo; return; }
        if (clockSerial != -1 && serial - clockSerial < 0) return;   // Older than what is playing.
        reset(serial, hasVideo);
    }

    /** The selection the screen is changing to (or showing). */
    private synchronized int wanted() { return clockSerial; }

    /** A thread saw output of a newer selection before expect() ran. */
    private synchronized void adopt(int serial) {
        if (clockSerial == -1 || serial - clockSerial > 0) reset(serial, true);
    }

    private void reset(int serial, boolean hasVideo) {
        clockSerial = serial;
        clockRunning = false;
        expectVideo = hasVideo;
        firstVideoPts = Long.MIN_VALUE;
    }

    void setMuted(boolean m) { muted = m; }

    /**
     * Multiview: whether this player owns the sound. Without it the audio output is closed
     * (the platform's Dolby path takes one stream) and video runs on its own clock. Views
     * also need Engine.view(..., audio) so the engine queues their audio.
     */
    void setAudio(boolean on) { audioWanted = on; }

    /**
     * Multiview: shows at most one picture per interval (us), evenly, dropping the rest. The X1's
     * video composer merges the extra screens and has a fixed budget of pictures per second.
     */
    void setFrameInterval(long us) { frameInterval = us; }

    void setCrowded(boolean c) { crowded = c; }

    private volatile MultiviewCanvas.Slot gl;

    /** Multiview: the GPU screen this player decodes into, told when pictures are interlaced. */
    void setGl(MultiviewCanvas.Slot g) { gl = g; }

    /** Starts stopping without waiting, so several players can be released together. */
    void halt() { running = false; }

    void release() {
        running = false;
        try {
            videoThread.join(1500);
            audioThread.join(1500);
            Thread t = textThread;
            if (t != null) t.join(1500);
        } catch (InterruptedException ignored) {
        }
    }

    // ---------------------------------------------------------------- ATSC 3.0 caption documents

    private volatile Thread textThread;
    private volatile boolean textWanted;

    /** Main screen: hands caption documents to the listener (onCaptionDocument) while on. */
    synchronized void readCaptions(boolean on) {
        textWanted = on;
        if (on && textThread == null && view == 0 && running) {
            textThread = new Thread(this::textLoop, "x1-text");
            textThread.start();
        }
    }

    private void textLoop() {
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocateDirect(512 * 1024);
        long[] meta = new long[2];
        while (running) {
            if (!textWanted) {
                try { Thread.sleep(150); } catch (InterruptedException e) { return; }
                continue;
            }
            int n = engine.readText(buf, meta, 200);
            if (n <= 0 || !running) continue;              // 0: none yet; -1: too big (dropped)
            byte[] doc = new byte[n];
            buf.position(0);
            buf.get(doc, 0, n);
            if (textWanted) listener.onCaptionDocument((int) meta[1], meta[0], doc);
        }
    }

    // ---------------------------------------------------------------- clock

    private synchronized void videoShown(int serial, long pts) {
        if (serial == clockSerial && firstVideoPts == Long.MIN_VALUE) {
            firstVideoPts = pts;
            firstVideoNanos = System.nanoTime();
        }
    }

    private synchronized boolean startClock(int serial, long pts, long nanos) {
        if (serial != clockSerial || clockRunning) return false;
        clockRunning = true;
        basePts = pts;
        baseNanos = nanos;
        return true;
    }

    /** Render time for a PTS; Long.MAX_VALUE while the clock is held. */
    private synchronized long renderNanos(int serial, long pts) {
        if (serial != clockSerial) return Long.MIN_VALUE;   // Stale: drop.
        if (!clockRunning) {
            if (firstVideoPts != Long.MIN_VALUE && (!audioWanted || System.nanoTime() - firstVideoNanos > AUDIO_WAIT_NS)) {
                clockRunning = true;          // No usable (or wanted) audio: run on video alone.
                basePts = pts;
                baseNanos = System.nanoTime();
                listener.onPlaying(serial, false);
            } else return Long.MAX_VALUE;
        }
        return baseNanos + (pts - basePts) * 1000;
    }

    /** Video-only playback that fell behind (decoder stall, slow composer): catch up to now. */
    private synchronized boolean rebase(int serial, long pts, long nanos) {
        if (serial != clockSerial || !clockRunning || audioWanted) return false;
        basePts = pts;
        baseNanos = nanos;
        return true;
    }

    private synchronized long clockPts(int serial, long nanos) {
        if (serial != clockSerial || !clockRunning) return Long.MIN_VALUE;
        return basePts + (nanos - baseNanos) / 1000;
    }

    private synchronized long firstVideo(int serial) {
        return serial == clockSerial ? firstVideoPts : Long.MIN_VALUE;
    }

    private synchronized boolean wantsVideo(int serial) { return serial == clockSerial && expectVideo; }

    /** Moves the video clock toward the audio actually heard: fully the first time, gently after. */
    private synchronized void nudge(int serial, long errorUs, boolean full) {
        if (serial == clockSerial && clockRunning) baseNanos += full ? errorUs * 1000 : errorUs * 1000 / 8;
    }

    /**
     * The broadcast's time jumped (an encoder restart, a timestamp wrap after a retune):
     * pts is shown at nanos from now on. Unlike a hole, elapsed time and PTS no longer agree,
     * so the clock is set again instead of waiting (video would freeze, or drop every picture).
     */
    private synchronized boolean rejoin(int serial, long pts, long nanos) {
        if (serial != clockSerial || !clockRunning) return false;
        basePts = pts;
        baseNanos = nanos;
        return true;
    }

    /**
     * Pictures the decoder can't bring back onto the clock (the clock started ahead of where the
     * video can arrive, e.g. audio sent well before its video): move the clock back by us so they
     * play, and have the sound start again on it.
     */
    private synchronized boolean slip(int serial, long us) {
        if (serial != clockSerial || !clockRunning) return false;
        baseNanos += us * 1000;
        audioRestart = true;
        return true;
    }

    /**
     * Weak signal: the last unit (picture or sound) the engine marked damaged. For 3 s after one,
     * playback shows everything the decoder makes, errors and all, like a TV: late pictures are
     * shown and the clock follows them, the decoder gets longer before it counts as hung, and the
     * sound neither closes on short gaps nor moves the picture. A clean signal never sets it, so
     * nothing changes there (2026-12-30: 25.1 at 13.9 dB froze for seconds instead).
     */
    private volatile long damagedNanos;

    private boolean damaged(long now) { return damagedNanos != 0 && now - damagedNanos < 3_000_000_000L; }

    /** A jump in PTS beyond this, against the running clock, is a discontinuity, not a hole. */
    private static final long JUMP_US = 5_000_000L;
    private volatile long audioWrittenNanos;   // Last audio handed to the output (0: none)

    // ---------------------------------------------------------------- video
 private static ByteBuffer extractVideoCsd(int codec, ByteBuffer b, int n) {
        if (codec != Engine.CODEC_HEVC && codec != Engine.CODEC_AVC) return null;
        int end = -1;
        for (int i = 0; i + 4 < n; i++) {
            if (b.get(i) != 0 || b.get(i + 1) != 0 || b.get(i + 2) != 1) continue;
            int h = b.get(i + 3) & 0xff;
            int type = codec == Engine.CODEC_HEVC ? ((h >> 1) & 0x3f) : (h & 0x1f);
            boolean isParam = codec == Engine.CODEC_HEVC ? (type >= 32 && type <= 34) : (type == 7 || type == 8);
            if (!isParam && end >= 0) break;
            if (isParam) end = i;
        }
        if (end < 0) return null;
        int limit = n;
        for (int i = end + 4; i + 3 < n; i++) {
            if (b.get(i) == 0 && b.get(i + 1) == 0 && (b.get(i + 2) == 1 || (b.get(i + 2) == 0 && b.get(i + 3) == 1))) {
                limit = i;
                break;
            }
        }
        byte[] out = new byte[limit];
        for (int i = 0; i < limit; i++) out[i] = b.get(i);
        return ByteBuffer.wrap(out);
    }


    private static String videoMime(int codec) {
        switch (codec) {
            case Engine.CODEC_MPEG2: return MediaFormat.MIMETYPE_VIDEO_MPEG2;
            case Engine.CODEC_AVC: return MediaFormat.MIMETYPE_VIDEO_AVC;
            case Engine.CODEC_HEVC: return MediaFormat.MIMETYPE_VIDEO_HEVC;
            case Engine.CODEC_MPEG4: return MediaFormat.MIMETYPE_VIDEO_MPEG4;
            case Engine.CODEC_AV1: return MediaFormat.MIMETYPE_VIDEO_AV1;
            case Engine.CODEC_VP9: return MediaFormat.MIMETYPE_VIDEO_VP9;
            case Engine.CODEC_VC1: return "video/vc1";               // the box's own names (media_codecs_ext.xml)
            case Engine.CODEC_AVS: return "video/avs";
            case Engine.CODEC_AVS2: return "video/avs2";
            default: return null;
        }
    }

    private void videoLoop() {
        ByteBuffer in = ByteBuffer.allocateDirect(4 << 20);
        long[] meta = new long[6];
        MediaCodec codec = null;
        String mime = null;
        int serial = -1, size = 0;
        boolean staged = false, shown = false;
        long pts = 0;
        // Main screen only: a stream that says it is interlaced, on which the box's decoder chose
        // not to deinterlace (one picture out per frame, not per field), goes through Deinterlacer.
        Deinterlacer deint = null;
        boolean deintOn = false, lastFields = false;
        // The deinterlacer goes on or off with a new decoder at the next keyframe: moving a running
        // decoder to another surface (setOutputSurface) hung the box's decoder for good (2026-12-29,
        // fast zapping through 51.x: the video thread never came back from that call).
        boolean deintWanted = false, rebuild = false;
        int rebuildSerial = -1, rebuilds = 0;
        // A decoder restarted mid-channel (below) keeps the channel's deinterlacing decision.
        int resumeSerial = -1;
        boolean resumeDeint = false;
        // MPEG-2: B-pictures right after a decoder start refer to a picture from before it (open
        // GOP) and decode as green blocks; they are skipped until the first P or I.
        boolean leadingB = false;
        // A channel whose decoder hands the GPU deinterlacer unfilled pictures (solid green) plays
        // without it from then on.
        int deintBlockedSerial = -1;
        // A decoder that takes pictures and gives none back is restarted at the next keyframe.
        long lastOutNanos = System.nanoTime();
        int inSinceOut = 0, stallSerial = -1, stalls = 0;
        // Pictures still late after the clock was moved back (all slips used): shown late, not dropped.
        int tolerantSerial = -1, statBehind = 0;
        // Pictures that keep coming late get a fresh decoder first, once per channel: one decoder
        // is kept across channel changes (flushed, for fast zaps), and on 2026-12-29 one turned slow
        // on 7.2 and stayed slow on every channel after until the app was restarted.
        int freshSerial = -1;
        int interlacedSerial = -1, decidedSerial = -1;
        boolean interlacedStream = false;
        int videoW = 0, videoH = 0;
        int maxW = 0, maxH = 0;                  // What the running decoder was configured for
        int fedW = 0, fedH = 0;                  // The picture size the running decoder was last fed
        int sizedSerial = -1, refusedSerial = -1;
        int flags = 0;
        ArrayDeque<long[]> pending = new ArrayDeque<>();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int failures = 0, late = 0;
        Retimer retimer = new Retimer();
        long offClockSince = 0;                  // When pictures started arriving far off the clock
        long nextDue = Long.MIN_VALUE;           // Pacing: earliest PTS for the next shown picture
        // Late pictures: per-second window (moving the clock when they stay late) and a 10 s report.
        long windowStart = 0, windowWorst = 0, statStart = 0, statWorst = 0;
        int windowLate = 0, lateWindows = 0, slips = 0, slipSerial = -1, statShown = 0, statLate = 0;
        while (running) {
            try {
                boolean progress = false;
                if (!staged) {
                    int n = engine.read(Engine.VIDEO + 2 * view, in, meta, pending.isEmpty() && codec == null ? 20 : 2);
                    if (n < 0) {
                        in = ByteBuffer.allocateDirect((int) meta[4] + (1 << 20));
                        continue;
                    }
                    if (n > 0) {
                        progress = true;
                        staged = true;
                        size = n;
                        pts = meta[0];
                        flags = (int) meta[2];
                        if ((flags & Engine.FLAG_DAMAGED) != 0) damagedNanos = System.nanoTime();
                        if ((flags & Engine.FLAG_KEY) != 0 && meta[1] == Engine.CODEC_MPEG2) reportAspect(in, n);
                        if (view == 0 && (flags & Engine.FLAG_KEY) != 0 && scanSerial != (int) meta[3]
                                && (meta[1] == Engine.CODEC_HEVC || meta[1] == Engine.CODEC_AVC || meta[1] == Engine.CODEC_MPEG2)) {
                            // MPEG-2: the sequence extension's progressive_sequence (1080i and 480i are 0, 720p is 1).
                            int prog = meta[1] == Engine.CODEC_HEVC ? hevcProgressive(in, n)
                                    : meta[1] == Engine.CODEC_AVC ? avcProgressive(in, n) : mpeg2Progressive(in, n);
                            if (prog >= 0) {
                                scanSerial = (int) meta[3];
                                listener.onScan(scanSerial, prog == 1);
                                interlacedSerial = scanSerial;
                                interlacedStream = prog == 0 && meta[1] != Engine.CODEC_HEVC;   // HEVC fields are separate pictures
                            }
                        }
                        if (view == 0 && meta[1] == Engine.CODEC_HEVC && (flags & Engine.FLAG_KEY) != 0) {
                            String hdr = Hdr.hevc(in, n);   // each keyframe: programs switch between SDR and HDR
                            if (hdr != null && ((int) meta[3] != hdrSerial || !hdr.equals(hdrLabel))) {
                                hdrSerial = (int) meta[3];
                                hdrLabel = hdr;
                                listener.onHdr(hdrSerial, hdr);
                            }
                        }
                        if (view == 0) {
                            byte[] cc = CaptionData.extract((int) meta[1], in, n);
                            if (cc != null) captionQueue.add((int) meta[3], pts, cc);
                        }
                        MultiviewCanvas.Slot g = gl;
                        if (g != null && (flags & Engine.FLAG_KEY) != 0) {
                            int prog = meta[1] == Engine.CODEC_MPEG2 ? mpeg2Progressive(in, n) : 1;
                            if (prog >= 0) g.setInterlaced(prog == 0);
                        }
                        // A crowded Multiview can't decode field-coded SD (two pictures per frame) in
                        // real time beside the rest, so those screens skip B-frames, which nothing
                        // refers to: always, so the screen never switches between two speeds.
                        if (view != 0 && retimer.fields && crowded && meta[1] == Engine.CODEC_MPEG2
                                && (int) meta[3] == serial && (flags & Engine.FLAG_START) == 0 && mpeg2PictureType(in, n) == 3) {
                            staged = false;
                            continue;
                        }
                        if (leadingB && (int) meta[3] == serial && meta[1] == Engine.CODEC_MPEG2
                                && (flags & (Engine.FLAG_START | Engine.FLAG_KEY)) == 0) {
                            int type = mpeg2PictureType(in, n);
                            if (type == 3) { staged = false; continue; }
                            if (type == 1 || type == 2) leadingB = false;
                        }
                        int s = (int) meta[3];
                        int[] streamSize = null;
                        if ((flags & Engine.FLAG_KEY) != 0 && (s != serial || sizedSerial != s)) {
                            streamSize = VideoSupport.size((int) meta[1], in, n);
                            if (streamSize != null && sizedSerial != s) {
                                sizedSerial = s;
                                listener.onStreamSize(s, (int) meta[1], streamSize[0], streamSize[1]);
                            }
                        }
                        if (refusedSerial == s) { staged = false; continue; }
                        boolean switching = rebuild && s == serial && (flags & Engine.FLAG_KEY) != 0;
                        if (s != serial || (flags & Engine.FLAG_START) != 0 || switching) {
                            String m = videoMime((int) meta[1]);
                            if (s != serial) {   // decided again for each channel, but not after a decoder restart
                                // Zapping between interlaced channels: the new one starts in the GPU
                                // deinterlacer if the last one used it, instead of starting on the
                                // screen and changing decoders ~2 s later (a ~1.4 s freeze each time).
                                boolean carry = (deintOn || GPU_DEINT_MIMES.contains(m)) && view == 0 && gl == null
                                        && interlacedSerial == s && interlacedStream
                                        && (MediaFormat.MIMETYPE_VIDEO_MPEG2.equals(m) || MediaFormat.MIMETYPE_VIDEO_AVC.equals(m));
                                deintWanted = (s == resumeSerial && resumeDeint || carry) && s != deintBlockedSerial;
                                rebuild = false;
                                resumeSerial = -1;
                            }
                            if (switching) rebuild = false;
                            // A decoder starts at a keyframe (also after a failure mid-stream).
                            if ((flags & Engine.FLAG_KEY) == 0) { staged = false; continue; }
                            String why = VideoSupport.refuse((int) meta[1], m, streamSize);
                            if (why != null) {
                                refusedSerial = s;
                                staged = false;
                                Log.w(TAG, "view " + view + ": " + why);
                                listener.onUnsupported(s, why);
                                continue;
                            }
                            if (view == 0 && s != serial) listener.onCodec(s, Engine.VIDEO, VideoSupport.codecName((int) meta[1]));
                            // A stream bigger than the running decoder was set up for gets its own.
                            boolean bigger = streamSize != null && (streamSize[0] > maxW || streamSize[1] > maxH);
                            // Any other size change too: kept across channels, this box's MPEG-2 decoder
                            // took ~2 s to change picture size (1080 to 480) where a new one takes ~50 ms
                            // (2026-12-29, fast zapping: 4.3 s to a picture).
                            if (streamSize != null && fedW > 0 && (streamSize[0] != fedW || streamSize[1] != fedH)) bigger = true;
                            if (streamSize != null) { fedW = streamSize[0]; fedH = streamSize[1]; }
                            for (long[] p : pending) codec.releaseOutputBuffer((int) p[0], false);
                            pending.clear();
                            long fieldUs = retimer.step > 0 ? retimer.step / 2 : 16_683;
                            if (codec == null || !m.equals(mime) || bigger
                                    || switching || deintOn != deintWanted) {
                                long t0 = System.nanoTime();
                                if (codec != null) codec.release();
                                long t1 = System.nanoTime();
                                if (deintOn) { deint.detach(); deintOn = false; }   // The new decoder draws on the surface itself.
                                long t2 = System.nanoTime();
                                if (t2 - t0 > 150_000_000L) Log.i(TAG, "view " + view + ": old decoder released in " + (t1 - t0) / 1_000_000
                                        + " ms, deinterlacer let go of the screen in " + (t2 - t1) / 1_000_000 + " ms");
                                codec = null; mime = null; serial = -1;
                                // Every decoder reserves frame buffers for its configured size from
                                // one 432 MB pool. Multiview screens use the stream's own size
                                // (MPEG-2 sequence header) so nine of them fit.
                                int[] dims = view == 0 || meta[1] != Engine.CODEC_MPEG2 ? null : mpeg2Size(in, size);
                                // The main screen: HD buffers, or the stream's own size when it is bigger (4K).
                                int w = 1920, h = 1088;
                                if (dims == null && streamSize != null) { w = Math.max(w, streamSize[0]); h = Math.max(h, streamSize[1]); }
                                MediaFormat f = MediaFormat.createVideoFormat(m, dims != null ? dims[0] : streamSize != null ? streamSize[0] : 1920,
                                        dims != null ? dims[1] : streamSize != null ? streamSize[1] : 1080);
                                f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, dims != null ? 1 << 20 : w * h > 1920 * 1088 ? 8 << 20 : 4 << 20);
                                if (dims == null) {
                                    f.setInteger(MediaFormat.KEY_MAX_WIDTH, w);
                                    f.setInteger(MediaFormat.KEY_MAX_HEIGHT, h);
                                }
                                maxW = dims != null ? dims[0] : w;
                                maxH = dims != null ? dims[1] : h;
                                f.setInteger(MediaFormat.KEY_PRIORITY, 0);
                                ByteBuffer csd = extractVideoCsd((int) meta[1], in, size);
                                // The GPU deinterlacer takes the screen before the decoder starts, and
                                // the decoder draws into it from its first picture.
                                Surface target = surface;
                                if (deintWanted) {
                                    try {
                                        if (deint == null) liveDeint = deint = new Deinterlacer(surface);
                                        deint.setSize(videoW, videoH);
                                        deint.setFieldUs(fieldUs);
                                        if (deint.attach()) {
                                            target = deint.input;
                                            deintOn = true;
                                            Log.i(TAG, "view 0: interlaced stream the decoder doesn't deinterlace; deinterlacing on the GPU");
                                        } else {
                                            deintWanted = false;
                                            Log.w(TAG, "view 0: GPU deinterlacer couldn't take the screen");
                                        }
                                    } catch (Exception e) {
                                        Log.w(TAG, "deinterlacer", e);
                                        if (deint != null) { deint.release(); deint = null; liveDeint = null; }
                                        deintWanted = false;
                                    }
                                } else if (switching) {
                                    Log.i(TAG, "view 0: decoder deinterlaces or the stream is progressive; GPU deinterlacer off");
                                }
                                long t3 = System.nanoTime();
                                codec = MediaCodec.createDecoderByType(m);
                                long t4 = System.nanoTime();
                                codec.configure(f, target, null, 0);
                                codec.start();
                                long t5 = System.nanoTime();
                                if (t5 - t3 > 150_000_000L) Log.i(TAG, "view " + view + ": new decoder created in " + (t4 - t3) / 1_000_000
                                        + " ms, configured and started in " + (t5 - t4) / 1_000_000 + " ms");
                                mime = m;
                            } else {
                                codec.flush();
                            }
                            lastOutNanos = System.nanoTime();
                            inSinceOut = 0;
                            serial = s;
                            shown = false;
                            retimer.reset();
                            adopt(s);
                            leadingB = MediaFormat.MIMETYPE_VIDEO_MPEG2.equals(mime);
                        }
                    }
                }
                if (codec == null) continue;
                if (staged) {
                    int idx = codec.dequeueInputBuffer(staged && pending.isEmpty() ? 4000 : 0);
                    if (idx >= 0) {
                        int inputFlags = (flags & Engine.FLAG_KEY) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                        ByteBuffer b = codec.getInputBuffer(idx);
                        b.clear();
                        in.limit(size).position(0);
                        b.put(in);
                        in.clear();
                        codec.queueInputBuffer(idx,0,size,pts,inputFlags);
                        retimer.input(pts);
                        staged = false;
                        progress = true;
                        inSinceOut++;
                    }
                }
                int out;
                while ((out = codec.dequeueOutputBuffer(info, 0)) != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat f = codec.getOutputFormat();
                        int w = f.getInteger(MediaFormat.KEY_WIDTH), h = f.getInteger(MediaFormat.KEY_HEIGHT);
                        if (f.containsKey("crop-right")) w = f.getInteger("crop-right") - f.getInteger("crop-left") + 1;
                        if (f.containsKey("crop-bottom")) h = f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1;
                        listener.onVideoSize(w, h);
                        videoW = w; videoH = h;
                        if (deint != null) deint.setSize(w, h);
                        MultiviewCanvas.Slot g = gl;
                        if (g != null) g.setCodedHeight(f.getInteger(MediaFormat.KEY_HEIGHT));
                    } else if (out >= 0) {
                        progress = true;
                        lastOutNanos = System.nanoTime();
                        inSinceOut = 0;
                        pending.add(new long[]{out, info.presentationTimeUs});
                        retimer.output(info.presentationTimeUs, view);
                    }
                }
                if (deint != null) {
                    // Only once the decoder's timing is settled: a wrong early guess showed woven pictures.
                    deint.passThrough = retimer.settled() && retimer.fields;
                    if (retimer.known && retimer.step > 0) deint.setFieldUs(retimer.step / 2);
                }
                if (view == 0) {
                    expStepUs = retimer.known ? retimer.step : 0;
                    expMode = deintOn ? 2 : retimer.fields ? 1 : 0;
                    expInterlaced = interlacedSerial == serial && interlacedStream;
                }
                if (view == 0 && gl == null && retimer.settled() && (decidedSerial != serial || lastFields != retimer.fields)) {
                    decidedSerial = serial;
                    lastFields = retimer.fields;
                    boolean want = deintBlockedSerial != serial && interlacedSerial == serial && interlacedStream && (!retimer.fields || deintOn || deintWanted)
                            && (MediaFormat.MIMETYPE_VIDEO_MPEG2.equals(mime) || MediaFormat.MIMETYPE_VIDEO_AVC.equals(mime));
                    // A change waits for the next keyframe and a new decoder (see deintWanted); twice
                    // per channel at most, so a decoder that changes its mind can't loop.
                    if (rebuildSerial != serial) { rebuildSerial = serial; rebuilds = 0; }
                    // Remembered for the app's life: later interlaced channels in this format start in
                    // the GPU deinterlacer straight away (or don't), instead of switching ~2 s in.
                    if (interlacedSerial == serial && interlacedStream && mime != null) {
                        if (want) GPU_DEINT_MIMES.add(mime);
                        else if (retimer.fields && !deintOn) GPU_DEINT_MIMES.remove(mime);
                    }
                    if (want != deintOn && !rebuild && rebuilds < 2) {
                        rebuilds++;
                        deintWanted = want;
                        rebuild = true;
                        Log.i(TAG, "view 0: GPU deinterlacer " + (want ? "on" : "off") + " from the next keyframe");
                    }
                }
                // The deinterlacer has had only unfilled pictures for 1.5 s: the decoder doesn't fill
                // the buffers it hands this surface (2026-12-29, 19.1 TVO 1080i: a green screen).
                if (deintOn && deintBlockedSerial != serial && deint.emptyMs() > 1500) {
                    deintBlockedSerial = serial;
                    deintWanted = false;
                    if (mime != null) GPU_DEINT_MIMES.remove(mime);
                    rebuild = true;
                    Log.w(TAG, "view 0: the decoder gives the GPU deinterlacer empty pictures; playing without it from the next keyframe");
                }
                // The decoder took pictures and gave none back: restart it at the next keyframe
                // instead of showing a frozen picture until the viewer leaves (2026-12-29).
                if (serial != -1 && inSinceOut >= 6 && pending.size() <= 4
                        && System.nanoTime() - lastOutNanos > 8_000_000_000L) {
                    if (stallSerial != serial) { stallSerial = serial; stalls = 0; }
                    if (stalls < 3) {
                        stalls++;
                        Log.w(TAG, "view " + view + ": the decoder took " + inSinceOut + " pictures and gave none back in "
                                + (System.nanoTime() - lastOutNanos) / 1_000_000 + " ms; restarting it");
                        try { codec.release(); } catch (Exception ignored) { }
                        resumeSerial = serial;
                        resumeDeint = deintOn || deintWanted;
                        if (deintOn) { deint.detach(); deintOn = false; }
                        codec = null; mime = null; serial = -1;
                        pending.clear(); staged = false; in.clear();
                        retimer.reset();
                        continue;
                    }
                }
                while (!pending.isEmpty()) {
                    long[] p = pending.peek();
                    if (!shown) {
                        codec.releaseOutputBuffer((int) p[0], true);   // Picture now, before the clock runs.
                        pending.poll();
                        if (view == 0) captionQueue.release(serial, retimer.map(p[1]), listener);
                        shown = true;
                        nextDue = Long.MIN_VALUE;
                        failures = 0;
                        videoShown(serial, retimer.map(p[1]));
                        if (view == 0) engine.presented(serial, Engine.VIDEO);
                        listener.onFirstFrame(serial);
                        continue;
                    }
                    if (!retimer.known && pending.size() < 3) break;         // Learning the decoder's timing.
                    long when = renderNanos(serial, retimer.map(p[1])), now = System.nanoTime();
                    if (when == Long.MAX_VALUE) break;                       // Holding for audio.
                    // Far off the clock: the broadcast's time jumped. The audio thread rejoins it
                    // when sound is playing; without sound, video does.
                    // Only when it lasts: a picture left over from before a signal loss is just late.
                    boolean off = when != Long.MIN_VALUE && Math.abs(when - now) > JUMP_US * 1000;
                    if (!off) offClockSince = 0;
                    else if (offClockSince == 0) offClockSince = now;
                    if (off && now - offClockSince > 1_000_000_000L
                            && (!audioWanted || now - audioWrittenNanos > 2_000_000_000L)
                            && rejoin(serial, retimer.map(p[1]), now)) {
                        Log.i(TAG, "view " + view + ": video time jumped " + (when - now) / 1_000_000 + " ms; rejoining the clock");
                        offClockSince = 0;
                        when = now;
                    } else if (when < now - 300_000_000L && pending.size() <= 2 && rebase(serial, retimer.map(p[1]), now)) {
                        Log.i(TAG, "view " + view + ": " + (now - when) / 1_000_000 + " ms behind with no sound; resyncing");
                        when = now;
                    } else if (when == Long.MIN_VALUE) {                    // From the last channel.
                        codec.releaseOutputBuffer((int) p[0], false);
                        pending.poll();
                        if (view == 0) captionQueue.release(serial, retimer.map(p[1]), listener);
                        continue;
                    } else if (damaged(now) && when < now - 25_000_000L) {
                        // Weak signal: show it now, errors and all; far behind, the clock comes to it.
                        if (when < now - 150_000_000L) rejoin(serial, retimer.map(p[1]), now);
                        codec.releaseOutputBuffer((int) p[0], now);
                        pending.poll();
                        if (view == 0) captionQueue.release(serial, retimer.map(p[1]), listener);
                        statShown++;
                        statBehind++;
                        if (view == 0) shownCount++;
                        nextDue = Long.MIN_VALUE;
                        progress = true;
                        continue;
                    } else if (when < now - 25_000_000L && when >= now - 250_000_000L) {
                    codec.releaseOutputBuffer((int) p[0], now);
                    pending.poll();
                    if (view == 0) captionQueue.release(serial, retimer.map(p[1]), listener);
                    statShown++;
                    statBehind++;
                    if (view == 0) shownCount++;
                    progress = true;
                    continue;
                    } else if (when < now - (audioWanted ? 250_000_000L : 150_000_000L)) {   // Silent screens: lip sync can't suffer.
                        codec.releaseOutputBuffer((int) p[0], false);
                        pending.poll();
                        if (view == 0) captionQueue.release(serial, retimer.map(p[1]), listener);
                        long behind = (now - when) / 1000;
                        windowLate++;
                        statLate++;
                        if (view == 0) droppedCount++;
                        windowWorst = Math.max(windowWorst, behind);
                        statWorst = Math.max(statWorst, behind);
                        if (late++ % 300 == 0) Log.i(TAG, "view " + view + ": video late by " + behind / 1000 + " ms (" + late + " dropped)");
                        continue;
                    }
                    // Weak signal: the decoder's timestamps on damaged pictures can't be trusted (25.1
                    // retimed to 5.9 ms frames, 2026-12-30), and a picture held as "early" keeps the
                    // decoder's output full: show it now and bring the clock to it.
                    if (damaged(now) && when > now + 100_000_000L) {
                        rejoin(serial, retimer.map(p[1]), now);
                        when = now;
                    }
                    if (when > now + 50_000_000L) break;                     // Not due yet.
                    if (gl != null && when > now + 4_000_000L) break;   // A texture shows at once: hand it over when due.
                    // The deinterlacer draws both fields ahead, each with its own presentation
                    // time: handed over only when due, the first field was already late and the
                    // screen dropped it (~42 of 60 fields a second, 2026-12-29, 23.1).
                    if (deintOn && when > now + 24_000_000L) break;
                    long interval = frameInterval, t = retimer.map(p[1]);
                    if (interval > 0) {
                        if (nextDue != Long.MIN_VALUE && t < nextDue - 3_000 && t > nextDue - 4 * interval) {
                            codec.releaseOutputBuffer((int) p[0], false);   // Over the budget: skip evenly.
                            pending.poll();
                        if (view == 0) captionQueue.release(serial, retimer.map(p[1]), listener);
                            continue;
                        }
                        nextDue = nextDue == Long.MIN_VALUE || t > nextDue + interval || t < nextDue - 4 * interval
                                ? t + interval : nextDue + interval;
                    }
                    codec.releaseOutputBuffer((int) p[0], when);
                    pending.poll();
                        if (view == 0) captionQueue.release(serial, retimer.map(p[1]), listener);
                    statShown++;
                    if (view == 0) shownCount++;
                    progress = true;
                }
                long tick = System.nanoTime();
                if (windowStart == 0 || tick - windowStart > 3_000_000_000L) { windowStart = tick; windowLate = 0; windowWorst = 0; }
                else if (tick - windowStart >= 1_000_000_000L) {
                    // A few late pictures every second, two seconds running, while sound plays: the
                    // decoder won't catch up by itself (it only gets the video in real time), and
                    // dropping them forever is the stutter. Move the clock back to the picture.
                    lateWindows = windowLate >= 6 && !damaged(tick) ? lateWindows + 1 : 0;
                    if (slipSerial != serial) { slipSerial = serial; slips = 0; }
                    // Still late with every slip used (2026-12-29, 51.3 after a GC pause: each restarted
                    // passthrough output pulled the clock ~25 ms ahead of where the decoder can deliver,
                    // and one picture in six was dropped from then on): show late pictures instead.
                    if (lateWindows >= 2 && audioWanted && freshSerial != serial) {
                        freshSerial = serial;
                        windowStart = tick; windowLate = 0; windowWorst = 0; lateWindows = 0;
                        Log.w(TAG, "view " + view + ": pictures keep coming late; starting a fresh decoder at the next keyframe");
                        try { codec.release(); } catch (Exception ignored) { }
                        resumeSerial = serial;
                        resumeDeint = deintOn || deintWanted;
                        if (deintOn) { deint.detach(); deintOn = false; }
                        codec = null; mime = null; serial = -1;
                        pending.clear(); staged = false; in.clear();
                        retimer.reset();
                        continue;
                    }
                    // Still late with a fresh decoder: show late pictures (lip sync stays within
                    // ~0.1 s) instead of dropping them, and leave the sound alone; restarting it
                    // moved the clock but never caught the pictures up (51.3, 7.2, 23.1).
                    if (lateWindows >= 2 && audioWanted && tolerantSerial != serial) {
                        tolerantSerial = serial;
                        Log.i(TAG, "view " + view + ": pictures stay late with a fresh decoder; showing them late instead of dropping them");
                    }
                    if (lateWindows >= 2 && audioWanted && tick - audioWrittenNanos < 500_000_000L && slips < 3 && tolerantSerial != serial) {
                        long by = Math.min(windowWorst + 20_000, 3_000_000L);
                        if (slip(serial, by)) {
                            slips++;
                            lateWindows = 0;
                            Log.i(TAG, "view " + view + ": " + windowLate + " pictures late in 1 s (up to " + windowWorst / 1000
                                    + " ms); moving the clock back " + by / 1000 + " ms to the picture and restarting sound");
                        }
                    }
                    windowStart = tick; windowLate = 0; windowWorst = 0;
                }
                if (statStart == 0) statStart = tick;
                else if (tick - statStart >= 10_000_000_000L) {
                    if (statLate > 0 || statBehind > 0)
                        Log.i(TAG, "view " + view + ": last 10 s " + statShown + " pictures shown"
                                + (statBehind > 0 ? " (" + statBehind + " of them late)" : "") + ", " + statLate
                                + " dropped late (up to " + statWorst / 1000 + " ms)");
                    statStart = tick; statShown = statLate = statBehind = 0; statWorst = 0;
                }
                // Input full and the next picture not due: wait instead of polling the codec.
                if (!progress) Thread.sleep(2);
            } catch (Exception e) {
                Log.w(TAG, "video", e);
                if (codec != null) { try { codec.release(); } catch (Exception ignored) { } }
                if (deintOn) { deint.detach(); deintOn = false; }
                in.clear();
                codec = null;
                mime = null;
                pending.clear();
                retimer.reset();
                staged = false;
                serial = -1;
                // Usually the decoder pool is full: give the other screens room before retrying.
                failures++;
                long wait = Math.min(50L << Math.min(failures, 6), 3000L);
                long until = System.nanoTime() + wait * 1_000_000L;
                while (running && System.nanoTime() < until) {
                    try { Thread.sleep(20); } catch (InterruptedException ignored) { }
                }
            }
        }
        if (codec != null) {
            try { codec.stop(); } catch (Exception ignored) { }
            codec.release();
        }
        liveDeint = null;
        if (deint != null) deint.release();
    }

    /**
     * The X1's MPEG-2 decoder stamps some interlaced SD streams' output frames twice as far
     * apart as the broadcast does (66.7 ms for 29.97 frame/s), which plays them in slow motion.
     * This learns one frame's duration from the PTS going in and, when the first output frames
     * span about twice that, maps the decoder's timeline back onto the broadcast's. Decoders
     * that keep the broadcast's timing (or output one picture per field) pass through.
     */
    private static final class Retimer {
        boolean known, halve, fields;   // fields: one output picture per field (twice the decoding)
        long step;
        private long lastIn, maxIn, firstOut, anchorOut, anchorTrue, checkOut;
        private int outputs;
        // The broadcast times of the pictures fed in, to give each picture out its own: the decoder
        // returns them in display order, so a picture out is the next one fed in after the last one
        // out, the one nearest where its own timestamps put it. Re-anchoring on a guess ("3 frames
        // behind the newest in") left 1080i a few frames off the sound for the whole channel when
        // the decoder ran deeper than that (2026-12-29, 23.1 through the GPU deinterlacer).
        private final java.util.TreeSet<Long> fed = new java.util.TreeSet<>();
        private final java.util.HashMap<Long, Long> trueOf = new java.util.HashMap<>();
        private final ArrayDeque<Long> trueOrder = new ArrayDeque<>();
        private long lastTrue, lastOutPts;

        Retimer() { reset(); }

        void reset() {
            known = halve = fields = false;
            step = 0;
            lastIn = maxIn = Long.MIN_VALUE;
            outputs = 0;
            fed.clear();
            trueOf.clear();
            trueOrder.clear();
            lastTrue = lastOutPts = Long.MIN_VALUE;
        }

        /** The broadcast time of the picture the decoder returned with timestamp pts. */
        private long pair(long pts) {
            Long pick = null;
            if (lastTrue == Long.MIN_VALUE || !known) {
                pick = lastTrue == Long.MIN_VALUE ? (fed.isEmpty() ? null : fed.first()) : fed.higher(lastTrue);
            } else {
                long predicted = lastTrue + (pts - lastOutPts) / (halve ? 2 : 1);
                Long hi = fed.ceiling(predicted), lo = fed.floor(predicted);
                if (lo != null && lo <= lastTrue) lo = null;
                if (hi != null && lo != null) pick = hi - predicted < predicted - lo ? hi : lo;
                else pick = hi != null ? hi : lo;
                if (pick != null && step > 0 && Math.abs(pick - predicted) > step) pick = null;   // a jump: fall back
                if (pick == null) pick = fed.higher(lastTrue);
            }
            long t = pick != null ? pick : lastTrue == Long.MIN_VALUE ? pts : lastTrue + Math.max(step, 1);
            lastTrue = t;
            lastOutPts = pts;
            while (!fed.isEmpty() && fed.first() < t - 2_000_000) fed.pollFirst();   // older than 2 s
            trueOf.put(pts, t);
            trueOrder.add(pts);
            while (trueOrder.size() > 64) trueOf.remove(trueOrder.poll());
            return t;
        }

        void input(long pts) {
            lastIn = pts;
            if (pts > maxIn) maxIn = pts;
            fed.add(pts);
            while (fed.size() > 256) fed.pollFirst();
            // One frame: the smallest gap between pictures in display order. (The smallest gap in
            // decode order is two frames in an I B P B P stream, which made 7.4's fields 33 ms long,
            // its decoder look like it gave every field, and its pictures go out uncombed: 2026-12-29.)
            Long lo = fed.lower(pts), hi = fed.higher(pts);
            if (lo != null) learn(pts - lo);
            if (hi != null) learn(hi - pts);
        }

        private void learn(long d) {
            if (d > 5_000 && d < 200_000 && (step == 0 || d < step)) step = d;
        }

        void output(long pts, int view) {
            pair(pts);
            if (outputs++ == 0) { firstOut = anchorOut = anchorTrue = pts; }
            if (!known && outputs >= 4) {
                known = true;
                halve = step > 0 && pts - firstOut > 1.6 * (outputs - 1) * step;
                fields = step > 0 && pts - firstOut < 0.7 * (outputs - 1) * step;
                if (halve) Log.i(TAG, "view " + view + ": decoder timestamps run at half speed; retiming to " + step + " us frames");
                if (fields) Log.i(TAG, "view " + view + ": decoder outputs every field");
            }
            // The first guess can be wrong (reordering at the start). Check again over many
            // pictures: how far the decoder's timestamps move per picture against one frame.
            if (outputs == 8) checkOut = pts;
            if ((outputs == 48 || outputs == 168) && step > 0) {
                double r = (double) (pts - checkOut) / ((outputs - 8) * step);
                boolean h = r > 1.6, f = r < 0.7;
                if (h != halve || f != fields) {
                    long t = map(pts);
                    halve = h;
                    fields = f;
                    anchorOut = pts;
                    anchorTrue = h ? t : pts;
                    Log.i(TAG, "view " + view + ": decoder timestamps run at " + Math.round(100 / r) + "% speed; " +
                            (h ? "retiming" : f ? "decoder outputs every field" : "no retiming"));
                }
            }
            if (!halve) return;
            // Stay with the broadcast if the decoder's timeline ever jumps.
            long t = anchorTrue + (pts - anchorOut) / 2;
            if (maxIn != Long.MIN_VALUE && (t > maxIn + 500_000 || t < maxIn - 3_000_000)) {
                anchorOut = pts;
                anchorTrue = maxIn - 3 * step;
            }
        }

        long map(long pts) {
            if (!halve) return pts;
            Long t = trueOf.get(pts);
            return t != null ? t : anchorTrue + (pts - anchorOut) / 2;
        }

        /** Enough pictures out (the 48-picture check) to trust fields/halve. */
        boolean settled() { return known && outputs >= 48; }
    }

    private final CaptionData.Queue captionQueue = new CaptionData.Queue();

    private volatile Deinterlacer liveDeint;

    /** Video formats whose interlaced pictures this box's decoder leaves combed: the GPU deinterlacer takes them. */
    private static final java.util.Set<String> GPU_DEINT_MIMES =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    /** What the player has learned about GPU deinterlacing, to save across launches (comma-separated formats). */
    static String gpuDeinterlaceFormats() {
        synchronized (GPU_DEINT_MIMES) { return String.join(",", new java.util.TreeSet<>(GPU_DEINT_MIMES)); }
    }

    /**
     * What an earlier launch learned: the first channel then starts in the GPU deinterlacer instead of
     * on the screen and switching ~2 s in (a freeze and a flash at every launch, 2026-12-29).
     */
    static void rememberGpuDeinterlace(String saved) {
        if (saved == null) return;
        for (String m : saved.split(",")) if (!m.isEmpty()) GPU_DEINT_MIMES.add(m);
    }

    // Signal Info's "Frames" row: pictures put on screen and dropped (main screen), and what the
    // stream calls for (its frame interval; fields when deinterlaced).
    private volatile long shownCount, droppedCount, expStepUs;
    private volatile int expMode;            // 0 frames, 1 fields from the decoder, 2 fields from the GPU deinterlacer
    private volatile boolean expInterlaced;
    private long repAt, repShown, repDropped, repFields;
    private String repText = "—";

    /** How many pictures a second reach the screen against how many the stream calls for. */
    synchronized String frameReport() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (repAt != 0 && now - repAt < 900) return repText;
        Deinterlacer d = liveDeint;
        long fields = d != null ? d.fieldsShown : 0, shown = shownCount, dropped = droppedCount, step = expStepUs;
        int mode = expMode;
        if (step <= 0) repText = "—";
        else if (repAt != 0) {
            double seconds = (now - repAt) / 1000.0;
            double got = (mode == 2 ? fields - repFields : shown - repShown) / seconds;
            double want = (mode == 0 ? 1e6 : 2e6) / step;
            long lost = dropped - repDropped;
            String how = mode == 2 ? "  ·  GPU deinterlaced" : mode == 1 ? "  ·  decoder deinterlaced"
                    : expInterlaced ? "  ·  not deinterlaced" : "";
            String verdict = lost > 0 ? lost + " dropped" : got >= want * 0.98 ? "full rate" : "short of the stream";
            repText = String.format(Locale.US, "%.1f of %.2f %s a second", got, want, mode == 0 ? "frames" : "fields")
                    + how + "  ·  " + verdict;
        }
        repAt = now; repShown = shown; repDropped = dropped; repFields = fields;
        return repText;
    }

    /** The video surface changed size: the GPU deinterlacer, if it draws, redraws at the new size. */
    void surfaceResized() {
        Deinterlacer d = liveDeint;
        if (d != null) d.redraw();
    }

    /** Presentation time (us) of the picture the main screen is showing, or Long.MIN_VALUE. */
    long shownPts(int serial) {
        return captionQueue.lastSerial == serial ? captionQueue.lastShown : Long.MIN_VALUE;
    }

    private int scanSerial = -1;

    /** The first SPS's bytes as RBSP (emulation prevention removed), from just after its NAL header. */
    private static byte[] spsRbsp(ByteBuffer b, int n, boolean hevc) {
        for (int i = 0; i + 4 < n; i++) {
            if (b.get(i) != 0 || b.get(i + 1) != 0 || b.get(i + 2) != 1) continue;
            int h = b.get(i + 3) & 0xff;
            boolean sps = hevc ? ((h >> 1) & 0x3f) == 33 && (b.get(i + 4) & 0xf8) == 0 : (h & 0x1f) == 7 && (h & 0x80) == 0;
            if (!sps) continue;
            int from = i + 3 + (hevc ? 2 : 1);
            byte[] out = new byte[Math.min(512, Math.max(0, n - from))];
            int k = 0, zeros = 0;
            for (int j = from; j < n && k < out.length; j++) {
                int v = b.get(j) & 0xff;
                if (zeros >= 2 && v == 3) { zeros = 0; continue; }
                if (zeros >= 2 && v <= 2) break;           // the next start code
                zeros = v == 0 ? zeros + 1 : 0;
                out[k++] = (byte) v;
            }
            return java.util.Arrays.copyOf(out, k);
        }
        return null;
    }

    /** HEVC profile_tier_level: 1 progressive source, 0 interlaced source, -1 unknown or mixed. */
    static int hevcProgressive(ByteBuffer b, int n) {
        byte[] r = spsRbsp(b, n, true);
        // vps id, sub layers, nesting (1) · profile space, tier, idc (1) · compatibility flags (4)
        if (r == null || r.length < 7) return -1;
        boolean progressive = (r[6] & 0x80) != 0, interlaced = (r[6] & 0x40) != 0;
        return progressive == interlaced ? -1 : progressive ? 1 : 0;
    }

    /** H.264 SPS frame_mbs_only_flag: 1 progressive, 0 field or MBAFF coding, -1 unknown. */
    private static int avcProgressive(ByteBuffer b, int n) {
        byte[] r = spsRbsp(b, n, false);
        if (r == null || r.length < 4) return -1;
        try {
            int[] at = {24};
            int profile = r[0] & 0xff;
            ue(r, at);                                    // seq_parameter_set_id
            if (profile == 100 || profile == 110 || profile == 122 || profile == 244 || profile == 44 || profile == 83
                    || profile == 86 || profile == 118 || profile == 128 || profile == 138 || profile == 139
                    || profile == 134 || profile == 135) {
                int chroma = ue(r, at);
                if (chroma == 3) bit(r, at);              // separate_colour_plane
                ue(r, at); ue(r, at); bit(r, at);         // bit depths, qpprime_y_zero_transform_bypass
                if (bit(r, at) == 1) {                    // seq_scaling_matrix_present: step over the lists
                    for (int i = 0; i < (chroma != 3 ? 8 : 12); i++) {
                        if (bit(r, at) == 0) continue;
                        int last = 8, next = 8;
                        for (int j = 0; j < (i < 6 ? 16 : 64); j++) {
                            if (next != 0) next = (last + se(r, at) + 256) % 256;
                            last = next == 0 ? last : next;
                        }
                    }
                }
            }
            ue(r, at);                                    // log2_max_frame_num_minus4
            int poc = ue(r, at);
            if (poc == 0) ue(r, at);
            else if (poc == 1) {
                bit(r, at); se(r, at); se(r, at);
                for (int i = ue(r, at); i > 0; i--) se(r, at);
            }
            ue(r, at); bit(r, at); ue(r, at); ue(r, at);  // refs, gaps, width, height
            return bit(r, at);
        } catch (ArrayIndexOutOfBoundsException e) {
            return -1;
        }
    }

    private static int bit(byte[] r, int[] at) { int v = (r[at[0] >> 3] >> (7 - (at[0] & 7))) & 1; at[0]++; return v; }

    private static int ue(byte[] r, int[] at) {
        int zeros = 0;
        while (bit(r, at) == 0) if (++zeros > 31) throw new ArrayIndexOutOfBoundsException();
        int v = 0;
        for (int i = 0; i < zeros; i++) v = (v << 1) | bit(r, at);
        return (1 << zeros) - 1 + v;
    }

    private static int se(byte[] r, int[] at) { int k = ue(r, at); return (k & 1) != 0 ? (k + 1) / 2 : -(k / 2); }

    /** MPEG-2 sequence header size (16-pixel aligned), or null when the unit has none. */
    /** MPEG-2 sequence extension progressive_sequence: 1, 0 (interlaced), or -1 if absent. */
    private static int mpeg2Progressive(ByteBuffer b, int n) {
        for (int i = 0; i + 5 < n; i++) {
            if (b.get(i) != 0 || b.get(i + 1) != 0 || b.get(i + 2) != 1 || (b.get(i + 3) & 0xff) != 0xb5) continue;
            if (((b.get(i + 4) & 0xff) >> 4) != 1) continue;        // Not the sequence extension.
            return (b.get(i + 5) >> 3) & 1;
        }
        return -1;
    }

    /** MPEG-2 picture_coding_type of the first picture: 1 = I, 2 = P, 3 = B; 0 if none. */
    private static int mpeg2PictureType(ByteBuffer b, int n) {
        for (int i = 0; i + 5 < n; i++) {
            if (b.get(i) != 0 || b.get(i + 1) != 0 || b.get(i + 2) != 1 || b.get(i + 3) != 0) continue;
            return (b.get(i + 5) >> 3) & 7;
        }
        return 0;
    }

    /** Decoder buffer size for an MPEG-2 stream: its sequence header size, macroblock aligned. */
    private static int[] mpeg2Size(ByteBuffer b, int n) {
        int[] s = mpeg2Header(b, n);
        if (s == null || s[0] > 1920 || s[1] > 1088) return null;
        return new int[]{(s[0] + 15) & ~15, (s[1] + 15) & ~15};
    }

    /** horizontal_size and vertical_size as the sequence header gives them (and its extension's high bits). */
    private static int[] mpeg2Header(ByteBuffer b, int n) {
        for (int i = 0; i + 7 < n; i++) {
            if (b.get(i) != 0 || b.get(i + 1) != 0 || b.get(i + 2) != 1 || (b.get(i + 3) & 0xff) != 0xb3) continue;
            int w = ((b.get(i + 4) & 0xff) << 4) | ((b.get(i + 5) & 0xff) >> 4);
            int h = ((b.get(i + 5) & 0x0f) << 8) | (b.get(i + 6) & 0xff);
            if (w <= 0 || h <= 0) return null;
            // Sequence extension: horizontal/vertical_size_extension (2 bits each) for 4096+ pictures.
            for (int j = i + 12; j + 6 < n && j < i + 200; j++) {
                if (b.get(j) != 0 || b.get(j + 1) != 0 || b.get(j + 2) != 1) continue;
                if ((b.get(j + 3) & 0xff) == 0xb5 && ((b.get(j + 4) & 0xff) >> 4) == 1) {
                    w |= (((b.get(j + 5) & 0x01) << 1) | ((b.get(j + 6) & 0x80) >> 7)) << 12;
                    h |= ((b.get(j + 6) & 0x60) >> 5) << 12;
                }
                break;
            }
            return new int[]{w, h};
        }
        return null;
    }

    private float lastAspect;

    /** MPEG-2 aspect_ratio_information: 2 = 4:3, 3 = 16:9, 4 = 2.21:1. */
    private void reportAspect(ByteBuffer b, int n) {
        for (int i = 0; i + 8 < n; i++) {
            if (b.get(i) != 0 || b.get(i + 1) != 0 || b.get(i + 2) != 1 || (b.get(i + 3) & 0xff) != 0xb3) continue;
            int code = (b.get(i + 7) & 0xff) >> 4;
            float a = code == 2 ? 4f / 3 : code == 3 ? 16f / 9 : code == 4 ? 2.21f : 0;
            if (a != 0 && a != lastAspect) { lastAspect = a; listener.onAspect(a); }
            return;
        }
    }

    // ---------------------------------------------------------------- audio

    private static int encoding(int codec, ByteBuffer first) {
        switch (codec) {
            case Engine.CODEC_AC3: return AudioFormat.ENCODING_AC3;
            case Engine.CODEC_EAC3: return AudioFormat.ENCODING_E_AC3;
            case Engine.CODEC_AC4: return AudioFormat.ENCODING_AC4;
            // DTS: the core alone, or with a DTS-HD extension substream after it.
            case Engine.CODEC_DTS: return AudioConfig.dtsHd(first) ? AudioFormat.ENCODING_DTS_HD : AudioFormat.ENCODING_DTS;
            default: return AudioFormat.ENCODING_INVALID;
        }
    }

    private static String audioMime(int codec, ByteBuffer first) {
        switch (codec) {
            case Engine.CODEC_AC3: return MediaFormat.MIMETYPE_AUDIO_AC3;
            case Engine.CODEC_EAC3: return MediaFormat.MIMETYPE_AUDIO_EAC3;
            case Engine.CODEC_AC4: return MediaFormat.MIMETYPE_AUDIO_AC4;
            case Engine.CODEC_AAC: return MediaFormat.MIMETYPE_AUDIO_AAC;
            case Engine.CODEC_MPA: return AudioConfig.mpaMime(first);
            case Engine.CODEC_DTS: return "audio/dtshd";             // the box's DTS decoder (core and DTS-HD)
            case Engine.CODEC_OPUS: return MediaFormat.MIMETYPE_AUDIO_OPUS;
            case Engine.CODEC_FLAC: return MediaFormat.MIMETYPE_AUDIO_FLAC;
            case Engine.CODEC_ALAC: return "audio/alac";
            default: return null;
        }
    }

    private static final AudioAttributes ATTRIBUTES = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build();

    /** Output path for one codec: direct bitstream, or MediaCodec decode to PCM. */
    private static final class AudioOut {
        final int codec;
        final byte[] config;    // The stream's decoder configuration (X1CF), or null
        AudioTrack track;       // Remade when a decoder's PCM turns out to have another rate or layout
        final MediaCodec decoder;
        final boolean direct;
        int rate = 48000, channels = 2;   // What the track plays
        long framesWritten;     // frames (at rate) handed to the track since the last flush
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

        // What the track plays, in broadcast time. Each run of contiguous audio is a segment
        // (track frame -> PTS), so the sound heard is known exactly across holes (lost
        // packets), inserted silence and dropped frames: the A/V offset stays true after a gap.
        private static final int SEGMENTS = 64;
        private final long[] segFrame = new long[SEGMENTS], segPts = new long[SEGMENTS];
        private int segs;
        private long expectPts = Long.MIN_VALUE;   // PTS that would continue the last segment
        private boolean split;                     // Next audio starts a segment but closes no hole.
        private long lastPendingUs;                // Track buffer depth at the last write
        long dropUs;                               // Audio still to skip to get back on the clock
        int holes;                                 // Holes closed so far
        long lastHoleUs;
        private ByteBuffer zeros;

        AudioOut(int codec, byte[] config, ByteBuffer first) throws Exception {
            this.codec = codec;
            this.config = config;
            int enc = encoding(codec, first);
            AudioFormat direct = enc == AudioFormat.ENCODING_INVALID ? null : new AudioFormat.Builder()
                    .setEncoding(enc).setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build();
            if (direct != null && AudioTrack.isDirectPlaybackSupported(direct, ATTRIBUTES)) {
                this.direct = true;
                decoder = null;
                track = new AudioTrack.Builder().setAudioAttributes(ATTRIBUTES).setAudioFormat(direct)
                        .setBufferSizeInBytes(DIRECT_BUFFER).setTransferMode(AudioTrack.MODE_STREAM)
                        .setSessionId(AudioManager.AUDIO_SESSION_ID_GENERATE).build();
            } else {
                this.direct = false;
                String mime = audioMime(codec, first);
                if (mime == null) throw new UnsupportedOperationException("no decoder for audio codec " + codec);
                decoder = MediaCodec.createDecoderByType(mime);
                int[] layout = AudioConfig.layout(codec, config, first);
                MediaFormat f = MediaFormat.createAudioFormat(mime, layout[0], layout[1]);
                if (codec == Engine.CODEC_AAC && config == null) f.setInteger(MediaFormat.KEY_IS_ADTS, 1);
                AudioConfig.csd(codec, config, f);
                f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 256 * 1024);
                decoder.configure(f, null, null, 0);
                decoder.start();
                track = pcmTrack(48000, 2);
            }
            Log.i(TAG, "audio codec " + codec + (this.direct ? " direct to platform" : " decoded to PCM"));
        }

        private static AudioTrack pcmTrack(int rate, int channels) {
            int mask = AudioConfig.mask(channels);
            AudioFormat pcm = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate).setChannelMask(mask).build();
            return new AudioTrack.Builder().setAudioAttributes(ATTRIBUTES).setAudioFormat(pcm)
                    .setBufferSizeInBytes(Math.max(AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT) * 2,
                            32 * 1024 * Math.max(1, channels / 2)))
                    .setTransferMode(AudioTrack.MODE_STREAM).build();
        }

        /** The decoder's PCM has another rate or channel count: a track for it, in the same state. */
        private void reformat(MediaFormat f) {
            int r = f.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? f.getInteger(MediaFormat.KEY_SAMPLE_RATE) : rate;
            int c = f.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : channels;
            if (r == rate && c == channels) return;
            boolean wasPlaying = track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING;
            AudioTrack next = pcmTrack(r, c);
            try { track.release(); } catch (Exception ignored) { }
            track = next;
            rate = r;
            channels = c;
            framesWritten = 0;
            segs = 0;
            expectPts = Long.MIN_VALUE;
            lastPendingUs = 0;
            if (wasPlaying) track.play();
            Log.i(TAG, "audio decoded to " + c + " channels at " + r + " Hz");
        }

        void flush() {
            track.pause();
            track.flush();
            if (decoder != null) decoder.flush();
            framesWritten = 0;
            segs = 0;
            expectPts = Long.MIN_VALUE;
            split = false;
            dropUs = 0;
            lastPendingUs = 0;
        }

        /** Broadcast time of a track frame position, or Long.MIN_VALUE if unknown. */
        long heard(long framePosition) {
            for (int k = 0, n = Math.min(segs, SEGMENTS); k < n; k++) {
                int i = (segs - 1 - k) % SEGMENTS;
                if (segFrame[i] <= framePosition) return segPts[i] + (framePosition - segFrame[i]) * 1_000_000L / rate;
            }
            return Long.MIN_VALUE;
        }

        /** Frames written but not yet played: 0 once the track has run dry. */
        private long pendingFrames() {
            long p = (framesWritten - (track.getPlaybackHeadPosition() & 0xffffffffL)) & 0xffffffffL;
            return p > 0x7fffffffL ? 0 : p;
        }

        private void segment(long pts) {
            int i = segs++ % SEGMENTS;
            segFrame[i] = framesWritten;
            segPts[i] = pts;
        }

        /**
         * Before frames starting at pts go into the track. A jump in time is a hole: the
         * broadcast lost that audio. Like a TV, fill it with silence so what follows is heard
         * on time instead of early. If the track ran dry during the hole, only its former
         * depth is missing; the A/V check then trims what is left.
         */
        private void admit(long pts, long frames) {
            if (expectPts != Long.MIN_VALUE && !split) {
                long hole = pts - expectPts;
                if (Math.abs(hole) > 5_000) {
                    holes++;
                    lastHoleUs = hole;
                    if (hole > 0) {
                        boolean dry = pendingFrames() == 0;
                        delay(Math.min(dry ? Math.min(lastPendingUs, hole) : hole, 1_000_000L), pts);
                    }
                }
            }
            if (split || expectPts == Long.MIN_VALUE || Math.abs(pts - expectPts) > 5_000) segment(pts);
            split = false;
            expectPts = pts + frames * 1_000_000L / rate;
        }

        /** Delays what is written from here on by us: silence for PCM, a pause for bitstreams. */
        void delay(long us, long nextPts) {
            if (us < 1_000) return;
            if (direct) {
                // The bitstream can't carry inserted silence: hold the track instead.
                track.pause();
                try { Thread.sleep(us / 1000, (int) (us % 1000) * 1000); } catch (InterruptedException ignored) { }
                track.play();
            } else {
                long frames = us * rate / 1_000_000L;
                if (nextPts != Long.MIN_VALUE) segment(nextPts - frames * 1_000_000L / rate);
                int bytesPerFrame = 2 * channels;
                if (zeros == null || zeros.capacity() < 4096 * bytesPerFrame) zeros = ByteBuffer.allocateDirect(4096 * bytesPerFrame);
                for (long left = frames; left > 0; ) {
                    int n = (int) Math.min(left, 4096);
                    zeros.clear().limit(n * bytesPerFrame);
                    writeAll(zeros, n * bytesPerFrame);
                    framesWritten += n;
                    left -= n;
                }
            }
            split = true;
        }

        /** Skips audio while catching up with the clock. True: frames is dropped. */
        private boolean skip(long frames) {
            long us = frames * 1_000_000L / rate;
            if (dropUs < us / 2) { dropUs = 0; return false; }
            dropUs -= us;
            split = true;
            return true;
        }

        long nextPts() { return expectPts; }

        /** What follows starts a new segment without counting as a hole. */
        void split() { split = true; }

        private void writeAll(ByteBuffer data, int size) {
            // A direct track can become invalid after Android restarts the audio
            // server. Reopen on the next access unit instead of advancing a dead
            // track's clock. A short write still owns the unconsumed suffix.
            int left = size;
            while (left > 0) {
                int n = track.write(data, left, AudioTrack.WRITE_BLOCKING);
                if (n <= 0) throw new IllegalStateException("AudioTrack write returned " + n);
                left -= n;
            }
        }

        // Only on a change: each setVolume on a direct track reaches the audio HAL (Dolby MS12).
        private int volumeState = -1;
        private void volume(boolean mute) {
            int want = mute ? 0 : 1;
            if (want == volumeState) return;
            volumeState = want;
            track.setVolume(mute ? 0f : 1f);
        }

        void write(ByteBuffer data, int size, long pts, int samples, boolean mute) {
            if (direct) {
                data.limit(size).position(0);
                volume(mute);
                if (skip(samples)) return;
                admit(pts, samples);
                writeAll(data, size);
                framesWritten += samples;
                lastPendingUs = pendingFrames() * 1_000_000L / rate;
                return;
            }
            int idx = decoder.dequeueInputBuffer(20000);
            if (idx >= 0) {
                ByteBuffer b = decoder.getInputBuffer(idx);
                b.clear();
                data.limit(size).position(0);
                b.put(data);
                decoder.queueInputBuffer(idx, 0, size, pts, 0);
            }
            int out;
            while ((out = decoder.dequeueOutputBuffer(info, 0)) != MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { reformat(decoder.getOutputFormat()); continue; }
                if (out < 0) continue;
                ByteBuffer pcm = decoder.getOutputBuffer(out);
                volume(mute);
                int frames = info.size / (2 * channels);
                if (frames > 0 && !skip(frames)) {
                    admit(info.presentationTimeUs, frames);
                    writeAll(pcm, info.size);
                    framesWritten += frames;
                    lastPendingUs = pendingFrames() * 1_000_000L / rate;
                }
                decoder.releaseOutputBuffer(out, false);
            }
        }

        void release() {
            try { track.release(); } catch (Exception ignored) { }
            if (decoder != null) try { decoder.release(); } catch (Exception ignored) { }
        }
    }

    /** The HAL closes the previous direct output asynchronously; a new one can fail for ~100 ms. */
    private static AudioOut openAudio(int codec, byte[] config, ByteBuffer first) throws Exception {
        for (int attempt = 0; ; attempt++) {
            try {
                return new AudioOut(codec, config, first);
            } catch (UnsupportedOperationException e) {
                if (attempt >= 12) throw e;
                Thread.sleep(25);
            }
        }
    }

    private static int samplesIn(int codec, ByteBuffer b) {
        if (codec == Engine.CODEC_AC4) return 1602;   // 48 kHz at 29.97 frames/s, as broadcast in the US
        if (codec == Engine.CODEC_EAC3 && b.limit() > 4) {
            int fscod = (b.get(4) & 0xff) >> 6;
            int[] blocks = {1, 2, 3, 6};
            return 256 * (fscod == 3 ? 6 : blocks[((b.get(4) & 0xff) >> 4) & 3]);
        }
        if (codec == Engine.CODEC_AAC) return 1024;
        if (codec == Engine.CODEC_DTS) return AudioConfig.dtsSamples(b);
        return 1536;
    }

    private void audioLoop() {
        ByteBuffer in = ByteBuffer.allocateDirect(256 * 1024);
        long[] meta = new long[6];
        AudioOut out = null;
        int serial = -1;
        boolean playing = false, starved = false;
        long startPts = 0, lastSync = 0;
        int syncReports = 0;
        int seenHoles = 0, resync = 0;   // resync: corrections left to put audio back on the clock
        int refusedAudio = -1, reportedAudio = -1;
        long settleFrame = 0;            // Measure only sound written after the last change
        AudioTimestamp ts = new AudioTimestamp();
        ArrayDeque<Object[]> waiting = new ArrayDeque<>();   // {ByteBuffer copy, pts, codec}
        while (running) {
            try {
                if (!audioWanted) {
                    // Sound is on another screen: give the output back and discard what arrives.
                    if (out != null) { out.release(); out = null; }
                    serial = -1;
                    playing = false;
                    waiting.clear();
                    engine.read(Engine.AUDIO + 2 * view, in, meta, 20);
                    in.clear();
                    continue;
                }
                // The box's Dolby MS12 decoder spins at RT priority, and can hang the whole system, while
                // a passthrough track is left playing with nothing to play (2026-12-26: 34 s of it while a
                // protected channel waited for its key). A channel change closes the old output at once,
                // and a passthrough track that runs dry is closed until sound arrives again.
                int want = wanted();
                if (out != null && serial != -1 && want != -1 && want != serial) {
                    Log.i(TAG, "view " + view + ": channel changed; closing the old audio output");
                    out.release(); out = null;
                    serial = -1; playing = false; starved = false; waiting.clear();
                }
                if (audioRestart) {
                    audioRestart = false;
                    if (out != null && playing) {
                        // A passthrough track is never paused (MS12): a new one starts on the moved clock.
                        if (out.direct) { out.release(); out = null; } else out.flush();
                        playing = false; starved = false; waiting.clear();
                        Log.i(TAG, "view " + view + ": restarting sound on the moved clock");
                    }
                }
                int n = engine.read(Engine.AUDIO + 2 * view, in, meta, 20);
                if (n < 0) { in = ByteBuffer.allocateDirect((int) meta[4] + 65536); continue; }
                if (n == 0) {
                    long gap = System.nanoTime() - audioWrittenNanos;
                    if (out != null && playing && !starved && gap > 600_000_000L && (!damaged(System.nanoTime()) || gap > 3_000_000_000L)) {
                        if (out.direct) {
                            // A paused Dolby passthrough track spins MS12 too (seen in recording playback,
                            // 2026-12-27): close it, and the next sample opens a new one on the running clock.
                            out.release(); out = null;
                            playing = false; waiting.clear();
                            Log.i(TAG, "view " + view + ": no audio for 600 ms; passthrough output closed");
                        } else {
                            try { out.track.pause(); } catch (IllegalStateException ignored) { }
                            starved = true;
                            Log.i(TAG, "view " + view + ": no audio for 600 ms; output paused");
                        }
                    }
                    continue;
                }
                int s = (int) meta[3], codec = (int) meta[1];
                long pts = meta[0];
                if (((int) meta[2] & Engine.FLAG_DAMAGED) != 0) damagedNanos = System.nanoTime();
                byte[] config = null;
                if (n > 6 && in.get(0) == 'X' && in.get(1) == '1' && in.get(2) == 'C' && in.get(3) == 'F') {
                    // The decoder's configuration rides in front of the unit (codecs.h): take it off.
                    int cl = ((in.get(4) & 0xff) << 8) | (in.get(5) & 0xff);
                    if (6 + cl > n) { in.clear(); continue; }
                    config = new byte[cl];
                    for (int k = 0; k < cl; k++) config[k] = in.get(6 + k);
                    in.limit(n).position(6 + cl);
                    in.compact();
                    n -= 6 + cl;
                    in.position(0).limit(n);
                }
                if (s != serial || ((int) meta[2] & Engine.FLAG_START) != 0) {
                    boolean newChannel = s != serial;
                    // Another audio track of the same channel: like a new channel for the output
                    // (never a flushed passthrough one, see below) and for what was refused or reported.
                    boolean newTrack = ((int) meta[2] & Engine.FLAG_TRACK) != 0;
                    if (newTrack) { refusedAudio = -1; reportedAudio = -1; }
                    serial = s;
                    playing = false;
                    waiting.clear();
                    adopt(s);
                    // A new channel gets a new passthrough output, never a flushed one: the box's
                    // Dolby MS12 decoder spun at RT priority (and hung the whole system) when one AC-4
                    // track went from WUTV's 10-channel stream straight to a 5.1 one (2026-12-26).
                    if (out != null && (out.codec != codec || ((newChannel || newTrack) && out.direct))) { out.release(); out = null; }
                    if (out != null && !java.util.Arrays.equals(out.config, config)) { out.release(); out = null; }
                    if (out != null) out.flush();
                }
                if (refusedAudio == s) { in.clear(); continue; }
                if (out == null) {
                    String why = AudioConfig.refuse(codec, config, in, n);
                    if (why != null) {
                        refusedAudio = s;
                        Log.w(TAG, "view " + view + ": " + why);
                        if (view == 0) listener.onAudioUnsupported(s, why);
                        in.clear();
                        continue;
                    }
                }
                if (view == 0 && reportedAudio != s) {
                    reportedAudio = s;
                    String ch = AudioConfig.channels(codec, config, in, n);
                    listener.onCodec(s, Engine.AUDIO, AudioConfig.label(codec, config, in, n) + (ch.isEmpty() ? "" : " " + ch));
                }
                if (out != null && !java.util.Arrays.equals(out.config, config)) {   // the stream was reconfigured
                    out.release(); out = null;
                    playing = false; starved = false; waiting.clear();
                }
                if (out == null) out = openAudio(codec, config, in);
                in.limit(n).position(0);
                if (!playing) {
                    // Hold audio until the picture is up, then start both together.
                    ByteBuffer copy = ByteBuffer.allocateDirect(n);
                    copy.put(in).flip();
                    in.clear();
                    waiting.add(new Object[]{copy, pts});
                    while (waiting.size() > 400) waiting.poll();
                    long clockNow = clockPts(s, System.nanoTime() + 120_000_000L);
                    long video = firstVideo(s);
                    long threshold = clockNow != Long.MIN_VALUE ? clockNow : video != Long.MIN_VALUE ? video - 40_000 : Long.MIN_VALUE;
                    if (threshold == Long.MIN_VALUE && wantsVideo(s)) continue;    // Picture not up yet.
                    while (!waiting.isEmpty() && threshold != Long.MIN_VALUE && (long) waiting.peek()[1] < threshold) waiting.poll();
                    if (waiting.isEmpty()) continue;
                    startPts = (long) waiting.peek()[1];
                    // Sound ahead of a running clock waits for it (up to 3 s ahead: past that the
                    // broadcast's time jumped, which the playing path handles).
                    if (clockNow != Long.MIN_VALUE && startPts > clockNow + 20_000 && startPts < clockNow + 3_000_000L) continue;
                    // The first sound comes well after the first picture: the audio was sent ahead of
                    // its video, so a clock started on the sound runs ahead of where the video can
                    // arrive and every picture is late. Start it on the picture; the sound waits.
                    if (clockNow == Long.MIN_VALUE && video != Long.MIN_VALUE && startPts - video > 300_000L && startPts - video < 3_000_000L
                            && startClock(s, video, System.nanoTime() + 50_000_000L)) {
                        Log.i(TAG, "view " + view + ": first sound " + (startPts - video) / 1000 + " ms after the first picture; clock starts on the picture");
                        listener.onPlaying(s, true);
                        continue;
                    }
                    Log.i(TAG, "view " + view + ": audio starts at pts " + startPts / 1000 + " ms, first video "
                            + (video == Long.MIN_VALUE ? "none" : video / 1000 + " ms") + ", clock " + (clockNow == Long.MIN_VALUE ? "held" : clockNow / 1000 + " ms"));
                    if (clockNow == Long.MIN_VALUE) {
                        // Audio PTS startPts becomes audible ~latency after play().
                        if (!startClock(s, startPts, System.nanoTime() + 100_000_000L)) continue;
                        listener.onPlaying(s, true);
                    }
                    out.track.play();
                    playing = true;
                    starved = false;
                    syncReports = 0;
                    // Sound returning on a clock that kept running (after a signal loss): the
                    // picture stays put and the audio is brought onto the clock, like a TV.
                    resync = clockNow != Long.MIN_VALUE ? 4 : 0;
                    seenHoles = out.holes;
                    settleFrame = 0;
                    lastSync = System.nanoTime();
                    for (Object[] w : waiting) {
                        ByteBuffer b = (ByteBuffer) w[0];
                        out.write(b, b.limit(), (long) w[1], samplesIn(codec, b), muted);
                    }
                    waiting.clear();
                    audioWrittenNanos = System.nanoTime();
                    if (view == 0) engine.presented(s, Engine.AUDIO);
                    continue;
                }
                long now = System.nanoTime();
                // The broadcast's time jumped against the running clock: set the clock again
                // so this audio is heard after what is already queued in the track.
                long clockNow = clockPts(s, now);
                if (clockNow != Long.MIN_VALUE && Math.abs(pts - clockNow) > JUMP_US + 1_000_000L && !damaged(now)) {
                    // How far the sound already queued reaches past now (old timeline).
                    long queued = out.nextPts() == Long.MIN_VALUE ? 0 : Math.max(0, Math.min(out.nextPts() - clockNow, 1_000_000L));
                    if (rejoin(s, pts, now + queued * 1000)) {
                        Log.i(TAG, "view " + view + ": audio time jumped " + (pts - clockNow) / 1000 + " ms; rejoining the clock");
                        out.split();
                        resync = 4;
                        settleFrame = out.framesWritten;
                    }
                }
                if (starved) { out.track.play(); starved = false; }
                out.write(in, n, pts, samplesIn(codec, in), muted);
                in.clear();
                audioWrittenNanos = now;
                if (out.holes != seenHoles) {
                    seenHoles = out.holes;
                    Log.i(TAG, "view " + view + ": audio hole " + out.lastHoleUs / 1000 + " ms; resyncing to the clock");
                    resync = 4;
                    settleFrame = out.framesWritten;   // Wait for sound after the hole to be heard.
                }
                if (now - lastSync > (resync > 0 ? 150_000_000L : syncReports == 0 ? 400_000_000L : 1_000_000_000L)
                        && out.track.getTimestamp(ts) && ts.framePosition > 0) {
                    lastSync = now;
                    long heard = out.heard(ts.framePosition);
                    long clock = clockPts(s, ts.nanoTime);
                    long error = clock == Long.MIN_VALUE || heard == Long.MIN_VALUE ? 0 : clock - heard;   // >0: video ahead of audio.
                    boolean first = syncReports == 0, known = clock != Long.MIN_VALUE && heard != Long.MIN_VALUE;
                    if (!known || ts.framePosition < settleFrame) {
                        // Still hearing sound from before the last hole or correction.
                    } else if (resync > 0 || (!first && Math.abs(error) >= 400_000)) {
                        // After a hole the clock kept running, like a TV's: put the audio back on it.
                        if (resync == 0) resync = 4;
                        if (Math.abs(error) <= 10_000) {
                            Log.i(TAG, "view " + view + ": audio back on the clock (" + error / 1000 + " ms)");
                            resync = 0;
                        } else if ((resync == 1 || (error < 0 && out.direct)) && !damaged(now)) {
                            // Corrections didn't take (the platform re-buffered), or early passthrough
                            // sound, which pausing doesn't hold back on the X1 (MS12 keeps its own
                            // buffer, seen 2026-12-28: three pauses, offset unchanged): video follows.
                            nudge(s, error, Math.abs(error) > 40_000);
                            Log.i(TAG, "view " + view + ": a/v offset " + error / 1000 + " ms; moving video to the audio");
                            resync = 0;
                        } else {
                            if (error < 0) out.delay(Math.min(-error, 2_000_000L), out.nextPts());   // Audio early.
                            else out.dropUs = Math.min(error, JUMP_US);                              // Audio late.
                            settleFrame = out.framesWritten;
                            resync--;
                            Log.i(TAG, "view " + view + ": a/v offset " + error / 1000 + " ms after a hole; "
                                    + (error < 0 ? "delaying" : "skipping") + " audio");
                        }
                    } else if (Math.abs(error) > 15_000 && (first || Math.abs(error) < 400_000) && !damaged(now)) {
                        nudge(s, error, first && Math.abs(error) > 40_000);
                    }
                    if (known && ts.framePosition >= settleFrame && (++syncReports <= 6 || syncReports % 30 == 0 || resync > 0))
                        Log.i(TAG, "a/v offset " + (error / 1000) + " ms at frame " + ts.framePosition);
                }
            } catch (Exception e) {
                Log.w(TAG, "audio", e);
                in.clear();
                waiting.clear();
                if (out != null) out.release();
                out = null;
                serial = -1;
                playing = false;
                try { Thread.sleep(50); } catch (InterruptedException ignored) { }
            }
        }
        if (out != null) out.release();
    }

    /**
     * The main screen's own deinterlacer, for interlaced streams the box's decoder passes on
     * woven (its driver decides once per stream from the first pictures, and progressive-looking
     * ones, an ad say, switch its deinterlacer off for the programme after). Each decoded frame
     * is shown as its two fields, one field period apart (59.94 a second): a field's own lines
     * as they are, the other field's lines kept where they fit between their neighbours and
     * interpolated from them where they don't (combing: motion between the fields). Progressive
     * pictures pass almost untouched; moving interlaced ones play at the full field rate.
     * Pass 1 works at the picture's own size; pass 2 scales it to the screen.
     */
    static final class Deinterlacer implements SurfaceTexture.OnFrameAvailableListener {
        private static final String VERTEX =
                "attribute vec2 aPos;\n" +
                "varying vec2 vPos;\n" +
                "void main() { vPos = aPos; gl_Position = vec4(aPos * 2.0 - 1.0, 0.0, 1.0); }\n";
        // Pass 1, once per decoded picture: the decoder's buffer (read through a colour conversion
        // on every sample, the costly part) copied to a plain RGBA picture of its own size.
        private static final String COPY =
                "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float;\n" +
                "uniform samplerExternalOES uImage;\n" +
                "uniform mat4 uTex;\n" +
                "varying vec2 vPos;\n" +
                "void main() { gl_FragColor = vec4(texture2D(uImage, (uTex * vec4(vPos, 0.0, 1.0)).xy).rgb, 1.0); }\n";
        // Pass 1b, once per picture: the picture at half width and height (each point the mean of
        // 2 × 2), its brightness in red, and in green how much that changed since the picture before
        // (× 4). Motion judged per 2 × 2 block: comparing whole pictures cost 5 ms a picture at 1080
        // lines, the difference between 59.94 fields/s and ~54 (2026-12-29, 23.1).
        private static final String MOTION =
                "precision mediump float;\n" +
                "uniform sampler2D uImage;\n" +    // this picture, full size: one linear sample is a 2 × 2 mean
                "uniform sampler2D uPrev;\n" +     // the picture before, small
                "uniform float uHavePrev;\n" +
                "uniform highp vec2 uSmall;\n" +
                "void main() {\n" +
                "  highp vec2 q = gl_FragCoord.xy / uSmall;\n" +
                "  float y = dot(texture2D(uImage, q).rgb, vec3(0.299, 0.587, 0.114));\n" +
                "  float m = uHavePrev > 0.5 ? min(1.0, 4.0 * abs(y - texture2D(uPrev, q).r)) : 1.0;\n" +
                "  gl_FragColor = vec4(y, m, 0.0, 1.0);\n" +
                "}\n";
        // Pass 2, once per field. Motion-adaptive: a line of the other field is kept (full detail)
        // only where the picture is still, judged against the picture before; where it moves, or
        // where it combs against its neighbours, it is replaced by the mean of the lines above and
        // below. A hard choice: partial blends left combing on screen (2026-12-29, 7.4).
        private static final String FIELD =
                // Colour arithmetic at 16 bits (this GPU does it twice as fast); line positions at 32,
                // which 1080 lines need (2026-12-29: at 32 bits throughout a 1080i picture took 40 ms).
                "precision mediump float;\n" +
                "uniform sampler2D uImage;\n" +    // this picture
                "uniform sampler2D uMotion;\n" +   // its motion, per 2 × 2 block (pass 1b)
                "uniform float uBypass;\n" +       // 1: the decoder deinterlaced already; shown as it is
                "uniform highp vec2 uSize;\n" +    // picture width, lines
                "uniform highp float uField;\n" +  // 0: the top field's lines are this field's own; 1: the bottom's
                "uniform highp vec2 uOut;\n" +     // the size drawn at
                "void main() {\n" +
                "  highp float x = gl_FragCoord.x / uOut.x;\n" +
                "  highp float r = clamp(floor(gl_FragCoord.y / uOut.y * uSize.y), 0.0, uSize.y - 1.0);\n" +
                "  highp float step = 1.0 / uSize.y, y = (r + 0.5) * step;\n" +
                "  vec4 c = texture2D(uImage, vec2(x, y));\n" +
                "  if (uBypass < 0.5 && abs(mod(uSize.y - 1.0 - r, 2.0) - uField) > 0.5) {\n" +   // the other field's line
                "    vec4 a = texture2D(uImage, vec2(x, min(y + step, 1.0 - 0.5 * step)));\n" +
                "    vec4 b = texture2D(uImage, vec2(x, max(y - step, 0.5 * step)));\n" +
                "    const vec3 K = vec3(0.299, 0.587, 0.114);\n" +
                "    float yc = dot(c.rgb, K), ya = dot(a.rgb, K), yb = dot(b.rgb, K);\n" +
                "    float comb = max(min(ya, yb) - yc, yc - max(ya, yb));\n" +
                "    if (texture2D(uMotion, vec2(x, y)).g > 0.1 || comb > 0.05) c = 0.5 * (a + b);\n" +   // moving, or combing: filled
                "  }\n" +
                "  gl_FragColor = vec4(c.rgb, 1.0);\n" +
                "}\n";
        // The decoded picture at 4×4 points, to tell a picture from a buffer the decoder never filled.
        private static final String PROBE =
                "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float;\n" +
                "uniform samplerExternalOES uImage;\n" +
                "uniform mat4 uTex;\n" +
                "varying vec2 vPos;\n" +
                "void main() { gl_FragColor = texture2D(uImage, (uTex * vec4(vPos, 0.0, 1.0)).xy); }\n";
        private static final String SCALE =
                "precision mediump float;\n" +
                "uniform sampler2D uImage;\n" +
                "varying vec2 vPos;\n" +
                "void main() { gl_FragColor = texture2D(uImage, vPos); }\n";

        final Surface input;
        private final Surface output;
        private final HandlerThread thread = new HandlerThread("X1Deinterlace");
        private final Handler handler;
        private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        private EGLContext context = EGL14.EGL_NO_CONTEXT;
        private EGLConfig config;
        private EGLSurface idle = EGL14.EGL_NO_SURFACE, window = EGL14.EGL_NO_SURFACE;
        private SurfaceTexture texture;
        private int oes, fieldProgram, scaleProgram, copyProgram, fbo, fboTex, fboW, fboH;
        private int fbo2, fboTex2;           // the copy before
        private int motionProgram, smallFbo, smallTex, smallFbo2, smallTex2;   // pass 1b: this picture's, the one before
        private int fieldFbo, fieldTex;      // a field at the picture's own size, when the screen's differs
        volatile boolean passThrough;        // the decoder hands over every field already deinterlaced
        private boolean havePrev, haveFrame;
        volatile long fieldsShown;
        private volatile long dueLast;
        private int probeProgram, probeFbo, probeTex;
        private final ByteBuffer probePixels = ByteBuffer.allocateDirect(4 * 4 * 4).order(ByteOrder.nativeOrder());
        private volatile long emptySince;   // nanoTime of the first of a run of unfilled pictures; 0: none
        private long emptyCount, emptyLogged;
        private volatile int emptyRun;      // unfilled pictures in the current run
        // Reading pixels back makes the CPU wait for the GPU: at 1080i, checked on every picture,
        // the deinterlacer fell to ~23 pictures a second (2026-12-29, 23.1). So: the first second
        // after a new decoder, one picture in 30 after that, and every picture while they come empty.
        private long probeFrames, filledRun = Long.MAX_VALUE;
        private final float[] matrix = new float[16];
        private final FloatBuffer quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer();
        private volatile int width = 720, height = 480;
        private volatile long fieldNs = 16_683_000L;
        private long frames;

        Deinterlacer(Surface output) {
            this.output = output;
            thread.start();
            handler = new Handler(thread.getLooper());
            handler.post(() -> android.view.Choreographer.getInstance().postFrameCallback(vsync));
            Surface[] made = new Surface[1];
            if (!run(() -> { setup(); made[0] = new Surface(texture); })) {
                release();
                throw new IllegalStateException("GL setup");
            }
            input = made[0];
        }

        void setSize(int w, int h) { if (w > 0 && h > 0) { width = w; height = h; } }

        // The display's refreshes, to put each field in the middle of one: timed only from the
        // broadcast, fields that fell near the edge between two refreshes sometimes shared one, and
        // the screen dropped one of them (2026-12-29, 23.1: 48 of 59.94 shown, on time, launch-dependent).
        private volatile boolean closed;
        private long lastVsync, vsyncPeriod = 16_683_000L, lastField;
        private final android.view.Choreographer.FrameCallback vsync = new android.view.Choreographer.FrameCallback() {
            @Override public void doFrame(long t) {
                if (lastVsync != 0) {
                    long d = t - lastVsync;
                    if (d > 12_000_000L && d < 22_000_000L) vsyncPeriod += (d - vsyncPeriod) / 16;
                }
                lastVsync = t;
                if (!closed) android.view.Choreographer.getInstance().postFrameCallback(this);
            }
        };

        /** Time t moved to half a refresh before the refresh it falls nearest, and after the last field's. */
        private long onRefresh(long t) {
            if (lastVsync == 0) return t;
            long p = vsyncPeriod, k = Math.round((double) (t - lastVsync) / p);
            // The app's refresh signal comes ~10 ms before the screen's refresh here: aimed at half a
            // period before the signal, fields reached the screen only 1.85 ms before their refresh,
            // and two often counted for the same one (one dropped: 30-36 fields/s on SD). The middle
            // between two screen refreshes is ~2 ms after the signal (measured, 2026-12-29).
            long at = lastVsync + k * p + 2_000_000L;
            if (lastField != 0 && at <= lastField + p / 2) at = lastField + p;   // never two in one refresh
            lastField = at;
            return at;
        }

        /** How long the decoder has given this surface only unfilled pictures, in ms; 0 if it hasn't. */
        /**
         * How long the decoder has handed over only unfilled pictures. Several in a row, not one: one
         * unfilled picture followed by none at all (a retune starting, 23.2, 2026-12-30) turned the GPU
         * deinterlacer off for every MPEG-2 channel.
         */
        long emptyMs() { long t = emptySince; return t == 0 || emptyRun < 8 ? 0 : (System.nanoTime() - t) / 1_000_000; }

        /**
         * A buffer the decoder handed over without writing it: all zeros, which reads as luma 0 and
         * chroma 0, a saturated dark green (about 0,135,0) at every sampled point. No broadcast
         * picture is that: luma never goes below 16.
         */
        private boolean unfilled() {
            if (probeFbo == 0) {
                int[] t = new int[1];
                GLES20.glGenTextures(1, t, 0);
                probeTex = t[0];
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, probeTex);
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 4, 4, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
                GLES20.glGenFramebuffers(1, t, 0);
                probeFbo = t[0];
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, probeFbo);
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, probeTex, 0);
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, probeFbo);
            GLES20.glViewport(0, 0, 4, 4);
            GLES20.glUseProgram(probeProgram);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(probeProgram, "uImage"), 0);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(probeProgram, "uTex"), 1, false, matrix, 0);
            draw(probeProgram);
            probePixels.clear();
            GLES20.glReadPixels(0, 0, 4, 4, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, probePixels);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            for (int i = 0; i < 16; i++) {
                int r = probePixels.get(i * 4) & 255, g = probePixels.get(i * 4 + 1) & 255, b = probePixels.get(i * 4 + 2) & 255;
                if (r > 24 || b > 24 || g < 90 || g > 180) return false;
            }
            return true;
        }
        void setFieldUs(long us) { if (us > 4_000 && us < 50_000) fieldNs = us * 1000; }

        private boolean buffersWarned;

        /** Takes the screen (the decoder must have left it). */
        boolean attach() {
            probeFrames = 0;
            filledRun = Long.MAX_VALUE;
            emptySince = 0;
            emptyRun = 0;
            boolean[] ok = new boolean[1];
            run(() -> {
                if (window == EGL14.EGL_NO_SURFACE) {
                    // A decoder that drew on the screen leaves it, as it shuts down, with a blank 1x1
                    // picture and a queue of 2 buffers, which GL then inherits: with one on screen and
                    // one waiting, each 1080i picture waited ~2 refreshes for a buffer (35 ms a picture,
                    // 55 fields/s) until the surface was made again. This puts back the 3 a fresh one
                    // has (2026-12-29). Before GL connects, so no buffer of the driver's is in use
                    // when the count changes (set just after, the app crashed once, 2026-12-30).
                    if (Engine.surfaceBuffers(output, 2) < 0 && !buffersWarned) {
                        buffersWarned = true;
                        Log.w(TAG, "deinterlacer: couldn't set the screen's buffer count");
                    }
                    window = EGL14.eglCreateWindowSurface(display, config, output, new int[]{EGL14.EGL_NONE}, 0);
                }
                ok[0] = window != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display, window, window, context);
                // 1, not 0: at 0 the screen's queue keeps only the newest buffer, and each picture's
                // second field replaced its first before it was shown (30 fields a second, 2026-12-29).
                if (ok[0]) EGL14.eglSwapInterval(display, 1);
                else window = EGL14.EGL_NO_SURFACE;
            });
            return ok[0];
        }

        /** Gives the screen back, for the decoder to draw on it again. */
        void detach() {
            run(() -> {
                EGL14.eglMakeCurrent(display, idle, idle, context);
                if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window);
                window = EGL14.EGL_NO_SURFACE;
            });
        }

        void release() {
            closed = true;
            run(() -> {
                if (texture != null) texture.release();
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window);
                    if (idle != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, idle);
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
                    EGL14.eglTerminate(display);
                }
                window = idle = EGL14.EGL_NO_SURFACE;
                context = EGL14.EGL_NO_CONTEXT;
                display = EGL14.EGL_NO_DISPLAY;
            });
            if (input != null) input.release();
            thread.quitSafely();
        }

        private boolean run(Runnable r) {
            CountDownLatch done = new CountDownLatch(1);
            boolean[] ok = {true};
            if (!handler.post(() -> {
                try { r.run(); } catch (RuntimeException e) { Log.w(TAG, "deinterlacer", e); ok[0] = false; }
                done.countDown();
            })) return false;
            try { return done.await(2, TimeUnit.SECONDS) && ok[0]; }
            catch (InterruptedException e) { return false; }
        }

        private void setup() {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] version = new int[2];
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) throw new RuntimeException("eglInitialize");
            int[] attrs = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE};
            EGLConfig[] configs = new EGLConfig[1];
            int[] count = new int[1];
            if (!EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, count, 0) || count[0] == 0) throw new RuntimeException("eglChooseConfig");
            config = configs[0];
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            if (context == EGL14.EGL_NO_CONTEXT) throw new RuntimeException("eglCreateContext");
            idle = EGL14.eglCreatePbufferSurface(display, config, new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
            if (!EGL14.eglMakeCurrent(display, idle, idle, context)) throw new RuntimeException("eglMakeCurrent");
            fieldProgram = program(VERTEX, FIELD);
            scaleProgram = program(VERTEX, SCALE);
            probeProgram = program(VERTEX, PROBE);
            copyProgram = program(VERTEX, COPY);
            motionProgram = program(VERTEX, MOTION);
            int[] t = new int[1];
            GLES20.glGenTextures(1, t, 0);
            oes = t[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            texture = new SurfaceTexture(oes);
            texture.setOnFrameAvailableListener(this, handler);
            quad.put(new float[]{0, 0, 1, 0, 0, 1, 1, 1}).position(0);
        }

        private void target(int w, int h) {
            if (fbo != 0 && w == fboW && h == fboH) return;
            if (fbo != 0) {
                GLES20.glDeleteFramebuffers(3, new int[]{fbo, fbo2, fieldFbo}, 0);
                GLES20.glDeleteTextures(3, new int[]{fboTex, fboTex2, fieldTex}, 0);
            }
            int[] made = picture(w, h);
            fbo = made[0]; fboTex = made[1];
            made = picture(w, h);
            fbo2 = made[0]; fboTex2 = made[1];
            made = picture(w, h);
            fieldFbo = made[0]; fieldTex = made[1];
            if (smallFbo != 0) {
                GLES20.glDeleteFramebuffers(2, new int[]{smallFbo, smallFbo2}, 0);
                GLES20.glDeleteTextures(2, new int[]{smallTex, smallTex2}, 0);
            }
            made = picture(Math.max(1, w / 2), Math.max(1, h / 2));
            smallFbo = made[0]; smallTex = made[1];
            made = picture(Math.max(1, w / 2), Math.max(1, h / 2));
            smallFbo2 = made[0]; smallTex2 = made[1];
            fboW = w; fboH = h;
            havePrev = haveFrame = false;
        }

        private static int[] picture(int w, int h) {
            int[] t = new int[1];
            GLES20.glGenTextures(1, t, 0);
            int tex = t[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            // Linear across, but every sample is taken at a line's centre, so lines don't blend.
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glGenFramebuffers(1, t, 0);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, t[0]);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex, 0);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            return new int[]{t[0], tex};
        }

        /**
         * The video window changed size (the guide's corner and back): the last picture again, at
         * the new size. A GL surface doesn't scale an old buffer to a new size the way the decoder's
         * do; without this the guide's small picture stayed in the corner until the next picture.
         */
        void redraw() {
            handler.post(() -> {
                try {
                    if (window == EGL14.EGL_NO_SURFACE || !haveFrame) return;
                    present(fboW, fboH, System.nanoTime(), 1, false);
                } catch (RuntimeException e) {
                    Log.w(TAG, "deinterlacer redraw", e);
                }
            });
        }

        /**
         * Fields of the picture in the copy onto the screen, from due one field apart: straight on
         * when the screen is the picture's size (1080i), else at the picture's size and then scaled
         * in one cheap pass (SD: working each screen pixel from two picture lines cost too much).
         */
        private void present(int w, int h, long due, int fields, boolean count) {
            int[] size = new int[2];
            EGL14.eglQuerySurface(display, window, EGL14.EGL_WIDTH, size, 0);
            EGL14.eglQuerySurface(display, window, EGL14.EGL_HEIGHT, size, 1);
            boolean same = w == size[0] && h == size[1], bypass = passThrough;
            if (bypass) fields = 1;
            GLES20.glUseProgram(fieldProgram);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, smallTex);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(fieldProgram, "uMotion"), 1);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(fieldProgram, "uImage"), 0);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(fieldProgram, "uBypass"), bypass ? 1 : 0);
            GLES20.glUniform2f(GLES20.glGetUniformLocation(fieldProgram, "uSize"), w, h);
            GLES20.glUniform2f(GLES20.glGetUniformLocation(fieldProgram, "uOut"), same ? size[0] : w, same ? size[1] : h);
            for (int field = 0; field < fields; field++) {       // Top field first (ATSC).
                GLES20.glUseProgram(fieldProgram);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex);
                GLES20.glUniform1f(GLES20.glGetUniformLocation(fieldProgram, "uField"), field);
                if (same) {
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                    GLES20.glViewport(0, 0, size[0], size[1]);
                    draw(fieldProgram);
                } else {
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fieldFbo);
                    GLES20.glViewport(0, 0, w, h);
                    draw(fieldProgram);
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                    GLES20.glViewport(0, 0, size[0], size[1]);
                    GLES20.glUseProgram(scaleProgram);
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fieldTex);
                    GLES20.glUniform1i(GLES20.glGetUniformLocation(scaleProgram, "uImage"), 0);
                    draw(scaleProgram);
                }
                EGLExt.eglPresentationTimeANDROID(display, window, onRefresh(due + field * fieldNs));
                EGL14.eglSwapBuffers(display, window);
                if (count) fieldsShown++;
            }
        }

        private long statSince, statIn, statWork, statMax, statCopy;

        @Override public void onFrameAvailable(SurfaceTexture st) {
            long start = System.nanoTime();
            try {
                st.updateTexImage();
                if (window == EGL14.EGL_NO_SURFACE) return;     // Detached: nothing to draw on.
                st.getTransformMatrix(matrix);
                long now = System.nanoTime(), due = st.getTimestamp();
                // Reading pixels back makes the CPU wait for the GPU, which stopped pictures overlapping
                // in it: checking every picture for the first ~2 s of each channel made those seconds
                // run at 20-40 fields/s (2026-12-29). The first 8, then 1 in 30 (every picture for a
                // few after one found unfilled) still catch a decoder that hands over empty buffers.
                boolean probe = probeFrames++ < 8 || probeFrames % 30 == 0 || filledRun < 8;
                if (probe && unfilled()) {   // not drawn: the last real picture stays up
                    filledRun = 0;
                    if (emptySince == 0) emptySince = now;
                    emptyRun++;
                    emptyCount++;
                    if (now - emptyLogged > 5_000_000_000L) {
                        emptyLogged = now;
                        Log.w(TAG, "deinterlacer: " + emptyCount + " unfilled pictures from the decoder skipped");
                    }
                    return;
                }
                emptySince = 0;
                emptyRun = 0;
                if (probe && filledRun < Long.MAX_VALUE) filledRun++;
                if (Math.abs(due - now) > 100_000_000L) due = now;
                int w = width, h = height;
                target(w, h);
                // The last copy becomes the picture before; this one goes into the other.
                int f = fbo; fbo = fbo2; fbo2 = f;
                int t = fboTex; fboTex = fboTex2; fboTex2 = t;
                havePrev = haveFrame;
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
                GLES20.glViewport(0, 0, w, h);
                GLES20.glUseProgram(copyProgram);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes);
                GLES20.glUniform1i(GLES20.glGetUniformLocation(copyProgram, "uImage"), 0);
                GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(copyProgram, "uTex"), 1, false, matrix, 0);
                draw(copyProgram);
                // Pass 1b: the small picture and its motion against the small one before.
                int sf = smallFbo; smallFbo = smallFbo2; smallFbo2 = sf;
                int st2 = smallTex; smallTex = smallTex2; smallTex2 = st2;
                int sw = Math.max(1, w / 2), sh = Math.max(1, h / 2);
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, smallFbo);
                GLES20.glViewport(0, 0, sw, sh);
                GLES20.glUseProgram(motionProgram);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, smallTex2);
                GLES20.glUniform1i(GLES20.glGetUniformLocation(motionProgram, "uPrev"), 1);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex);
                GLES20.glUniform1i(GLES20.glGetUniformLocation(motionProgram, "uImage"), 0);
                GLES20.glUniform1f(GLES20.glGetUniformLocation(motionProgram, "uHavePrev"), havePrev ? 1 : 0);
                GLES20.glUniform2f(GLES20.glGetUniformLocation(motionProgram, "uSmall"), sw, sh);
                draw(motionProgram);
                haveFrame = true;
                long copied = System.nanoTime();
                present(w, h, due, 2, true);
                // Every 10 s: what the deinterlacer took in, and how long each picture held it.
                long end = System.nanoTime(), work = end - start;
                if (statSince == 0) statSince = end;
                statIn++; statWork += work; statCopy += copied - start; statMax = Math.max(statMax, work);
                if (end - statSince > 10_000_000_000L) {
                    double sec = (end - statSince) / 1e9;
                    Log.i(TAG, String.format(java.util.Locale.US, "deinterlacer: %dx%d, %.1f pictures/s in, %.1f ms each (copy %.1f, max %.1f)",
                            w, h, statIn / sec, statWork / 1e6 / statIn, statCopy / 1e6 / statIn, statMax / 1e6));
                    statSince = end; statIn = statWork = statMax = statCopy = 0;
                }
                if (frames++ == 0) Log.i(TAG, "deinterlacing " + w + "x" + h + " at " + Math.round(1e9 / fieldNs * 100) / 100.0 + " fields/s");
            } catch (RuntimeException e) {
                Log.w(TAG, "deinterlace frame", e);
            }
        }

        private void draw(int program) {
            int pos = GLES20.glGetAttribLocation(program, "aPos");
            GLES20.glEnableVertexAttribArray(pos);
            GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quad);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        }

        private static int program(String vertex, String fragment) {
            int p = GLES20.glCreateProgram();
            GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vertex));
            GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fragment));
            GLES20.glLinkProgram(p);
            int[] ok = new int[1];
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
            if (ok[0] == 0) throw new RuntimeException("link: " + GLES20.glGetProgramInfoLog(p));
            return p;
        }

        private static int shader(int type, String source) {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, source);
            GLES20.glCompileShader(s);
            int[] ok = new int[1];
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
            if (ok[0] == 0) throw new RuntimeException("shader: " + GLES20.glGetShaderInfoLog(s));
            return s;
        }
    }

    /** Audio decoder setup from the stream itself: configurations (codecs.h X1CF) and frame headers. */
    static final class AudioConfig {
        private AudioConfig() {}

        static int mask(int channels) {
            switch (channels) {
                case 1: return AudioFormat.CHANNEL_OUT_MONO;
                case 2: return AudioFormat.CHANNEL_OUT_STEREO;
                case 3: return AudioFormat.CHANNEL_OUT_STEREO | AudioFormat.CHANNEL_OUT_FRONT_CENTER;
                case 4: return AudioFormat.CHANNEL_OUT_QUAD;
                case 5: return AudioFormat.CHANNEL_OUT_QUAD | AudioFormat.CHANNEL_OUT_FRONT_CENTER;
                case 6: return AudioFormat.CHANNEL_OUT_5POINT1;
                case 7: return AudioFormat.CHANNEL_OUT_5POINT1 | AudioFormat.CHANNEL_OUT_BACK_CENTER;
                case 8: return AudioFormat.CHANNEL_OUT_7POINT1_SURROUND;
                default: return AudioFormat.CHANNEL_OUT_STEREO;
            }
        }

        /** MPEG audio: the layer in the first frame header picks the decoder. */
        static String mpaMime(ByteBuffer b) {
            int layer = b != null && b.limit() > 1 ? ((b.get(1) & 0xff) >> 1) & 3 : 1;
            return layer == 3 ? "audio/mpeg-L1" : layer == 2 ? "audio/mpeg-L2" : MediaFormat.MIMETYPE_AUDIO_MPEG;
        }

        /** Rate and channel count from the configuration or the first frame (decoders correct them later). */
        static int[] layout(int codec, byte[] c, ByteBuffer first) {
            int rate = 48000, channels = 2;
            try {
                if (codec == Engine.CODEC_OPUS && c != null && c.length >= 19) channels = c[9] & 0xff;
                else if (codec == Engine.CODEC_FLAC && c != null && c.length >= 30) {
                    // fLaC, then STREAMINFO's block header (4) and its fields: rate 20 bits, channels-1 3 bits.
                    int at = 8 + 10;
                    rate = ((c[at] & 0xff) << 12) | ((c[at + 1] & 0xff) << 4) | ((c[at + 2] & 0xff) >> 4);
                    channels = (((c[at + 2] & 0xff) >> 1) & 7) + 1;
                } else if (codec == Engine.CODEC_ALAC && c != null && c.length >= 24) {
                    channels = c[9] & 0xff;
                    rate = ((c[20] & 0xff) << 24) | ((c[21] & 0xff) << 16) | ((c[22] & 0xff) << 8) | (c[23] & 0xff);
                } else if (codec == Engine.CODEC_AAC && c != null && c.length >= 2) {
                    int index = ((c[0] & 7) << 1) | ((c[1] & 0xff) >> 7);
                    int[] rates = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350};
                    if ((c[0] & 0xff) >> 3 != 31 && index < rates.length) rate = rates[index];
                    int ch = ((c[1] & 0xff) >> 3) & 15;
                    if (ch > 0 && ch <= 7) channels = ch == 7 ? 8 : ch;
                } else if (codec == Engine.CODEC_MPA && first != null && first.limit() > 3) {
                    int version = ((first.get(1) & 0xff) >> 3) & 3, sri = ((first.get(2) & 0xff) >> 2) & 3;
                    int[] base = {44100, 48000, 32000, 0};
                    if (base[sri] > 0) rate = base[sri] >> (version == 3 ? 0 : version == 2 ? 1 : 2);
                    channels = ((first.get(3) & 0xff) >> 6) == 3 ? 1 : 2;
                }
            } catch (RuntimeException ignored) { }
            if (rate <= 0) rate = 48000;
            if (channels <= 0) channels = 2;
            return new int[]{rate, channels};
        }

        /** csd buffers as Android's decoders take them. */
        static void csd(int codec, byte[] c, MediaFormat f) {
            if (c == null) return;
            f.setByteBuffer("csd-0", ByteBuffer.wrap(c));
            if (codec == Engine.CODEC_OPUS && c.length >= 12) {
                // Opus: csd-1 codec delay (pre-skip) and csd-2 seek pre-roll, in ns, little endian.
                long preskip = (c[10] & 0xff) | (c[11] & 0xff) << 8;
                f.setByteBuffer("csd-1", ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(0, preskip * 1_000_000_000L / 48000));
                f.setByteBuffer("csd-2", ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(0, 80_000_000L));
            }
        }

        /** DTS core frame followed by a DTS-HD extension substream. */
        static boolean dtsHd(ByteBuffer b) {
            if (b == null || b.limit() < 12) return false;
            int fsize = (((b.get(5) & 3) << 12) | ((b.get(6) & 0xff) << 4) | ((b.get(7) & 0xff) >> 4)) + 1;
            return b.limit() >= fsize + 4 && (b.get(fsize) & 0xff) == 0x64 && (b.get(fsize + 1) & 0xff) == 0x58
                    && (b.get(fsize + 2) & 0xff) == 0x20 && (b.get(fsize + 3) & 0xff) == 0x25;
        }

        private static final java.util.Map<String, Boolean> DECODERS = new java.util.HashMap<>();

        static synchronized boolean hasDecoder(String mime) {
            Boolean known = DECODERS.get(mime);
            if (known != null) return known;
            boolean found = false;
            for (android.media.MediaCodecInfo info : new android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).getCodecInfos()) {
                if (info.isEncoder()) continue;
                for (String type : info.getSupportedTypes()) found |= type.equalsIgnoreCase(mime);
            }
            DECODERS.put(mime, found);
            return found;
        }

        /** Why this sound can't play here, or null. Passthrough codecs go to the platform (MS12). */
        static String refuse(int codec, byte[] config, ByteBuffer first, int n) {
            if (codec == Engine.CODEC_AC3 || codec == Engine.CODEC_EAC3 || codec == Engine.CODEC_AC4) return null;
            if (codec == Engine.CODEC_DTS) return null;      // passthrough, else the box's DTS decoder
            first.limit(n).position(0);
            String mime = audioMime(codec, first);
            if (mime != null && hasDecoder(mime)) return null;
            return label(codec, config, first, n) + " sound isn't supported on this box";
        }

        /** What the sound is, from its configuration or first frame: MP2, HE-AAC, DTS-HD... */
        static String label(int codec, byte[] c, ByteBuffer b, int n) {
            switch (codec) {
                case Engine.CODEC_AC3: return "AC-3";
                case Engine.CODEC_EAC3: return "E-AC-3";
                case Engine.CODEC_AC4: return "AC-4";
                case Engine.CODEC_MPA: {
                    int layer = n > 1 ? ((b.get(1) & 0xff) >> 1) & 3 : 0;
                    return layer == 3 ? "MP1" : layer == 2 ? "MP2" : layer == 1 ? "MP3" : "MPEG audio";
                }
                case Engine.CODEC_AAC: {
                    int aot = c != null && c.length > 0 ? (c[0] & 0xff) >> 3 : n > 2 ? ((b.get(2) & 0xff) >> 6) + 1 : 2;
                    if (aot == 31 && c != null && c.length > 1) aot = 32 + (((c[0] & 7) << 3) | ((c[1] & 0xff) >> 5));
                    // Implicit SBR/PS isn't visible here; explicit signalling is.
                    return aot == 42 ? "xHE-AAC" : aot == 29 ? "HE-AAC v2" : aot == 5 ? "HE-AAC" : "AAC";
                }
                case Engine.CODEC_DTS: return n > 0 && dtsHd(b) ? "DTS-HD" : "DTS";
                case Engine.CODEC_OPUS: return "Opus";
                case Engine.CODEC_FLAC: return "FLAC";
                case Engine.CODEC_ALAC: return "ALAC";
                case Engine.CODEC_MPEGH: return "MPEG-H";
                default: return "This audio format";
            }
        }

        /** The channel layout the stream itself states: "5.1", "2.0", "5.1.4", "1+1"; "" when it doesn't say. */
        static String channels(int codec, byte[] c, ByteBuffer b, int n) {
            try {
                switch (codec) {
                    case Engine.CODEC_AC3: case Engine.CODEC_EAC3: return dolbyLayout(b, n);
                    case Engine.CODEC_AC4: return c != null ? ac4Layout(c) : "";
                    case Engine.CODEC_AAC: {
                        int ch = -1;
                        if (c != null && c.length >= 2) { if ((c[0] & 0xff) >> 3 != 31) ch = ((c[1] & 0xff) >> 3) & 15; }
                        else if (n > 3 && (b.get(0) & 0xff) == 0xff && (b.get(1) & 0xf6) == 0xf0)   // ADTS
                            ch = ((b.get(2) & 1) << 2) | ((b.get(3) & 0xff) >> 6);
                        String[] aac = {"", "1.0", "2.0", "3.0", "4.0", "5.0", "5.1", "7.1"};
                        return ch > 0 && ch < aac.length ? aac[ch] : "";
                    }
                    case Engine.CODEC_MPA: return n > 3 ? (((b.get(3) & 0xff) >> 6) == 3 ? "1.0" : ((b.get(3) & 0xff) >> 6) == 2 ? "1+1" : "2.0") : "";
                    case Engine.CODEC_OPUS: case Engine.CODEC_FLAC: case Engine.CODEC_ALAC: {
                        int ch = layout(codec, c, b)[1];
                        return ch == 1 ? "1.0" : ch == 2 ? "2.0" : ch == 6 ? "5.1" : ch == 8 ? "7.1" : ch > 0 ? ch + " ch" : "";
                    }
                    default: return "";
                }
            } catch (RuntimeException e) {
                return "";
            }
        }

        // Speaker sets as E-AC-3 chanmap bits (A/52 Table E.1.4, bit 0 first): pairs count twice.
        private static final int[] SPEAKERS = {1, 1, 1, 1, 1, 2, 2, 1, 1, 2, 2, 2, 1, 2, 1, 1};
        private static final boolean[] HEIGHT = {false, false, false, false, false, false, false, false, true,
                false, false, true, true, true, false, false};
        private static final int[] ACMOD_SET = {
                0b1010_0000_0000_0000, 0b0100_0000_0000_0000, 0b1010_0000_0000_0000, 0b1110_0000_0000_0000,
                0b1010_0001_0000_0000, 0b1110_0001_0000_0000, 0b1011_1000_0000_0000, 0b1111_1000_0000_0000};

        /** AC-3 bsi, or E-AC-3's independent substream plus a dependent one's chanmap (7.1). */
        private static String dolbyLayout(ByteBuffer b, int n) {
            if (n < 8 || (b.get(0) & 0xff) != 0x0b || (b.get(1) & 0xff) != 0x77) return "";
            int bsid = (b.get(5) & 0xff) >> 3;
            int acmod, lfe;
            int set;
            if (bsid <= 10) {
                Bits r = new Bits(b, 6 * 8, n);
                acmod = r.u(3);
                if ((acmod & 1) != 0 && acmod != 1) r.u(2);
                if ((acmod & 4) != 0) r.u(2);
                if (acmod == 2) r.u(2);
                lfe = r.u(1);
                if (acmod == 0) return lfe != 0 ? "1+1.1" : "1+1";
                set = ACMOD_SET[acmod] | lfe;
            } else if (bsid <= 16) {
                acmod = ((b.get(4) & 0xff) >> 1) & 7;
                lfe = b.get(4) & 1;
                if (acmod == 0) return lfe != 0 ? "1+1.1" : "1+1";
                set = ACMOD_SET[acmod] | lfe;
                int at = ((((b.get(2) & 7) << 8) | (b.get(3) & 0xff)) + 1) * 2;
                // Dependent substreams that follow add channels (7.1: back surrounds).
                while (at + 8 <= n && (b.get(at) & 0xff) == 0x0b && (b.get(at + 1) & 0xff) == 0x77) {
                    int strmtyp = (b.get(at + 2) & 0xff) >> 6, size = ((((b.get(at + 2) & 7) << 8) | (b.get(at + 3) & 0xff)) + 1) * 2;
                    if (strmtyp == 1) {
                        int dAcmod = ((b.get(at + 4) & 0xff) >> 1) & 7;
                        Bits r = new Bits(b, (at + 5) * 8, n);
                        r.u(5); r.u(5);                              // bsid, dialnorm
                        if (r.u(1) != 0) r.u(8);                     // compr
                        if (dAcmod == 0) { r.u(5); if (r.u(1) != 0) r.u(8); }
                        if (r.u(1) != 0) set |= r.u(16);             // chanmape → chanmap
                    } else if (strmtyp == 0) break;                  // the next independent substream
                    at += size;
                }
            } else return "";
            int main = 0, low = 0, high = 0;
            for (int i = 0; i < 16; i++) {
                if ((set & (0x8000 >> i)) == 0) continue;
                if (i == 14 || i == 15) low++;
                else if (HEIGHT[i]) high += SPEAKERS[i];
                else main += SPEAKERS[i];
            }
            return main + "." + low + (high > 0 ? "." + high : "");
        }

        /** AC-4: the first presentation's channel mode in the dac4 (ETSI TS 103 190-2 E.6, ac4_dsi_v1). */
        static String ac4Layout(byte[] c) {
            Bits r = new Bits(ByteBuffer.wrap(c), 0, c.length);
            if (r.u(3) != 1) return "";                          // ac4_dsi_version
            int bitstream = r.u(7);
            r.u(1); r.u(4);                                      // fs_index, frame_rate_index
            int presentations = r.u(9);
            if (bitstream < 2 || presentations < 1) return "";
            if (r.u(1) != 0) { r.u(16); if (r.u(1) != 0) r.skip(128); }   // program id, uuid
            r.u(2); r.skip(64);                                  // ac4_bitrate_dsi
            r.align();
            int version = r.u(8), bytes = r.u(8);
            if (bytes == 255) r.u(16);
            if (version != 1 && version != 2) return "";
            if (r.u(5) == 6) return "";                          // presentation_config: EMDF only
            r.u(3);                                              // mdcompat
            if (r.u(1) != 0) r.u(5);                             // presentation_id
            r.u(2); r.u(2); r.u(5); r.u(10);                     // frame rate info, EMDF version, key id
            if (r.u(1) == 0) return "";                          // b_presentation_channel_coded: objects only
            int mode = r.u(5);
            switch (mode) {
                case 0: return "1.0";
                case 1: return "2.0";
                case 2: return "3.0";
                case 3: return "5.0";
                case 4: return "5.1";
                case 5: case 7: case 9: return "7.0";
                case 6: case 8: case 10: return "7.1";
                case 11: case 12: case 13: case 14: {
                    boolean back = r.u(1) != 0;
                    int top = r.u(2) * 2;
                    int base = (mode >= 13 ? 9 : 7) - (back ? 0 : 2);
                    return base + "." + (mode % 2 == 0 ? 1 : 0) + (top > 0 ? "." + top : "");
                }
                case 15: return "22.2";
                default: return "";
            }
        }

        static int dtsSamples(ByteBuffer b) {
            if (b == null || b.limit() < 6) return 512;
            return ((((b.get(4) & 1) << 6) | ((b.get(5) & 0xff) >> 2)) + 1) * 32;
        }
    }

    /** A big-endian bit reader over a buffer (absolute positions); reads past the end as zeros. */
    static final class Bits {
        private final ByteBuffer b;
        private final int end;
        private int at;
        Bits(ByteBuffer b, int bit, int bytes) { this.b = b; this.at = bit; this.end = bytes * 8; }
        int u(int n) {
            int v = 0;
            for (int i = 0; i < n; i++, at++) v = (v << 1) | (at < end ? (b.get(at >> 3) >> (7 - (at & 7))) & 1 : 0);
            return v;
        }
        void skip(int n) { at += n; }
        void align() { at = (at + 7) & ~7; }
        int ue() {
            int zeros = 0;
            while (u(1) == 0) if (++zeros > 31 || at >= end) throw new IndexOutOfBoundsException();
            return (1 << zeros) - 1 + u(zeros);
        }
        int se() { int k = ue(); return (k & 1) != 0 ? (k + 1) / 2 : -(k / 2); }
    }

    /**
     * The dynamic range an HEVC stream signals (ATSC A/341), read from clear headers only: the SPS
     * VUI's transfer characteristics (16 PQ, 18 HLG), the alternative transfer SEI (HLG with an SDR
     * fallback), ST 2094-40 dynamic metadata (HDR10+), and Dolby Vision RPU NAL units (62), which this
     * box can't use: their HDR10 or HLG base layer plays, and a stream with no such base layer is
     * reported as unsupported. Nothing is decoded here.
     */
    static final class Hdr {
        private Hdr() {}

        /** "HDR10", "HDR10+", "HLG", "HDR (unsupported)", "" (SDR or unstated); null without an SPS. */
        static String hevc(ByteBuffer b, int n) {
            int trc = -1, alt = -1;
            boolean sps = false, plus = false, rpu = false;
            for (int i = 0; i + 4 < n; i++) {
                if (b.get(i) != 0 || b.get(i + 1) != 0 || b.get(i + 2) != 1) continue;
                int type = ((b.get(i + 3) & 0xff) >> 1) & 0x3f;
                if (type == 33 && !sps) {
                    sps = true;
                    trc = vuiTransfer(rbsp(b, i + 5, n));
                } else if (type == 39) {
                    byte[] sei = rbsp(b, i + 5, n);
                    for (int at = 0; at + 2 < sei.length; ) {
                        int pt = 0, ps = 0;
                        while (at < sei.length && (sei[at] & 0xff) == 0xff) { pt += 255; at++; }
                        if (at >= sei.length) break;
                        pt += sei[at++] & 0xff;
                        while (at < sei.length && (sei[at] & 0xff) == 0xff) { ps += 255; at++; }
                        if (at >= sei.length) break;
                        ps += sei[at++] & 0xff;
                        if (at + ps > sei.length) break;
                        if (pt == 147 && ps >= 1) alt = sei[at] & 0xff;   // preferred_transfer_characteristics
                        if (pt == 4 && ps >= 6 && (sei[at] & 0xff) == 0xb5 && (sei[at + 1] & 0xff) == 0x00
                                && (sei[at + 2] & 0xff) == 0x3c && (sei[at + 3] & 0xff) == 0x00
                                && (sei[at + 4] & 0xff) == 0x01 && (sei[at + 5] & 0xff) == 0x04) plus = true;
                        at += ps;
                        if (at < sei.length && (sei[at] & 0xff) == 0x80) break;   // rbsp trailing bits
                    }
                } else if (type == 62) rpu = true;
                i += 3;
            }
            if (!sps) return null;
            int t = alt == 18 ? 18 : trc;
            if (t == 16) return plus ? "HDR10+" : "HDR10";
            if (t == 18) return "HLG";
            return rpu ? "HDR (unsupported)" : "";
        }

        /** A NAL unit's payload from 'from' to the next start code, emulation prevention removed. */
        private static byte[] rbsp(ByteBuffer b, int from, int n) {
            byte[] out = new byte[Math.min(4096, Math.max(0, n - from))];
            int k = 0, zeros = 0;
            for (int j = from; j < n && k < out.length; j++) {
                int v = b.get(j) & 0xff;
                if (zeros >= 2 && v == 3) { zeros = 0; continue; }
                if (zeros >= 2 && v <= 2) { k = Math.max(0, k - 2); break; }   // the next start code
                zeros = v == 0 ? zeros + 1 : 0;
                out[k++] = (byte) v;
            }
            return java.util.Arrays.copyOf(out, k);
        }

        /** The SPS's VUI transfer_characteristics (ITU-T H.265 7.3.2.2, E.2.1), or -1 if not stated. */
        static int vuiTransfer(byte[] sps) {
            try {
                Bits r = new Bits(ByteBuffer.wrap(sps), 0, sps.length);
                r.u(4);
                int sub = r.u(3);
                r.u(1);
                r.skip(8 + 32 + 48 + 8);                         // general profile_tier_level
                boolean[] profile = new boolean[sub], level = new boolean[sub];
                for (int i = 0; i < sub; i++) { profile[i] = r.u(1) != 0; level[i] = r.u(1) != 0; }
                if (sub > 0) for (int i = sub; i < 8; i++) r.u(2);
                for (int i = 0; i < sub; i++) { if (profile[i]) r.skip(88); if (level[i]) r.u(8); }
                r.ue();
                if (r.ue() == 3) r.u(1);                         // chroma_format_idc, separate planes
                r.ue(); r.ue();                                  // size
                if (r.u(1) != 0) { r.ue(); r.ue(); r.ue(); r.ue(); }   // conformance window
                r.ue(); r.ue();                                  // bit depths
                int pocBits = r.ue() + 4;
                boolean all = r.u(1) != 0;
                for (int i = all ? 0 : sub; i <= sub; i++) { r.ue(); r.ue(); r.ue(); }
                for (int i = 0; i < 6; i++) r.ue();              // block sizes, transform depths
                if (r.u(1) != 0 && r.u(1) != 0) {                // scaling lists in the SPS
                    for (int size = 0; size < 4; size++)
                        for (int m = 0; m < 6; m += size == 3 ? 3 : 1) {
                            if (r.u(1) == 0) { r.ue(); continue; }
                            int coefs = Math.min(64, 1 << (4 + (size << 1)));
                            if (size > 1) r.se();
                            for (int k = 0; k < coefs; k++) r.se();
                        }
                }
                r.u(1); r.u(1);                                  // amp, sao
                if (r.u(1) != 0) { r.u(4); r.u(4); r.ue(); r.ue(); r.u(1); }   // pcm
                int sets = r.ue();
                int[] deltas = new int[sets];
                for (int i = 0; i < sets; i++) {
                    if (i > 0 && r.u(1) != 0) {                  // predicted from the previous set
                        r.u(1); r.ue();
                        int count = 0;
                        for (int j = 0; j <= deltas[i - 1]; j++) {
                            if (r.u(1) != 0) count++;
                            else if (r.u(1) != 0) count++;
                        }
                        deltas[i] = count;
                    } else {
                        int neg = r.ue(), pos = r.ue();
                        for (int j = 0; j < neg + pos; j++) { r.ue(); r.u(1); }
                        deltas[i] = neg + pos;
                    }
                }
                if (r.u(1) != 0) for (int i = r.ue(); i > 0; i--) { r.u(pocBits); r.u(1); }   // long-term refs
                r.u(1); r.u(1);                                  // temporal mvp, strong intra smoothing
                if (r.u(1) == 0) return -1;                      // no VUI
                if (r.u(1) != 0 && r.u(8) == 255) r.skip(32);    // aspect ratio
                if (r.u(1) != 0) r.u(1);                         // overscan
                if (r.u(1) == 0) return -1;                      // no video signal type
                r.u(3); r.u(1);
                if (r.u(1) == 0) return -1;                      // no colour description
                r.u(8);                                          // colour primaries
                return r.u(8);
            } catch (RuntimeException e) {
                return -1;
            }
        }
    }

    /**
     * Picture sizes as streams signal them (so a label is right even where nothing decodes), and
     * whether this box has a decoder for the codec at that size (MediaCodecList, the platform's
     * own limits: here HEVC, AV1 and VP9 to 3840x2160 at 60, H.264 to 3840x2160 at 30).
     */
    static final class VideoSupport {
        private VideoSupport() {}
        private static final java.util.Map<String, android.media.MediaCodecInfo.VideoCapabilities[]> CAPS = new java.util.HashMap<>();

        static synchronized android.media.MediaCodecInfo.VideoCapabilities[] caps(String mime) {
            android.media.MediaCodecInfo.VideoCapabilities[] c = CAPS.get(mime);
            if (c != null) return c;
            java.util.List<android.media.MediaCodecInfo.VideoCapabilities> list = new java.util.ArrayList<>();
            for (android.media.MediaCodecInfo info : new android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).getCodecInfos()) {
                if (info.isEncoder()) continue;
                for (String type : info.getSupportedTypes()) {
                    if (!type.equalsIgnoreCase(mime)) continue;
                    try {
                        android.media.MediaCodecInfo.VideoCapabilities v = info.getCapabilitiesForType(type).getVideoCapabilities();
                        if (v != null) list.add(v);
                    } catch (RuntimeException ignored) { }
                }
            }
            c = list.toArray(new android.media.MediaCodecInfo.VideoCapabilities[0]);
            CAPS.put(mime, c);
            return c;
        }

        static String codecName(int codec) {
            switch (codec) {
                case Engine.CODEC_MPEG2: return "MPEG-2";
                case Engine.CODEC_AVC: return "H.264";
                case Engine.CODEC_HEVC: return "HEVC";
                case Engine.CODEC_MPEG4: return "MPEG-4 Part 2";
                case Engine.CODEC_AV1: return "AV1";
                case Engine.CODEC_VP9: return "VP9";
                case Engine.CODEC_VC1: return "VC-1";
                case Engine.CODEC_AVS: return "AVS";
                case Engine.CODEC_AVS2: return "AVS2";
                default: return "This video format";
            }
        }

        /** Why this can't play here, or null if a decoder takes it. */
        static String refuse(int codec, String mime, int[] size) {
            if (mime == null) return codecName(codec) + " video isn't supported on this box";
            android.media.MediaCodecInfo.VideoCapabilities[] caps = caps(mime);
            if (caps.length == 0) return codecName(codec) + " video isn't supported on this box";
            if (size == null) return null;
            int maxW = 0, maxH = 0;
            for (android.media.MediaCodecInfo.VideoCapabilities v : caps) {
                if (v.isSizeSupported(size[0], size[1]) || v.isSizeSupported(size[0] + (16 - size[0] % 16) % 16, size[1] + (16 - size[1] % 16) % 16))
                    return null;
                maxW = Math.max(maxW, v.getSupportedWidths().getUpper());
                maxH = Math.max(maxH, v.getSupportedHeights().getUpper());
            }
            return String.format(java.util.Locale.US, "%s %s (%d × %d): this box decodes %s up to %d × %d",
                    label(size[0], size[1]), codecName(codec), size[0], size[1], codecName(codec), maxW, maxH);
        }

        /** A resolution's short name: 8K, 6K, 5K, 4K, QHD, HD, SD. */
        static String label(int w, int h) {
            if (w >= 7680 || h >= 4320) return "8K";
            if (w >= 6144 || h >= 3240) return "6K";
            if (w >= 5120 || h >= 2880) return "5K";
            if (w >= 3840 || h >= 2160) return "4K";
            if (h >= 1440) return "QHD";
            if (h >= 720) return "HD";
            return "SD";
        }

        /** {width, height} from the unit's own headers, or null. */
        static int[] size(int codec, ByteBuffer b, int n) {
            try {
                switch (codec) {
                    case Engine.CODEC_MPEG2: return mpeg2Header(b, n);
                    case Engine.CODEC_HEVC: return hevc(spsRbsp(b, n, true));
                    case Engine.CODEC_AVC: return avc(spsRbsp(b, n, false));
                    case Engine.CODEC_AV1: return av1(b, n);
                    case Engine.CODEC_VP9: return vp9(b, n);
                    default: return null;
                }
            } catch (RuntimeException e) {
                return null;
            }
        }

        private static int bits(byte[] r, int[] at, int count) { int v = 0; for (int i = 0; i < count; i++) v = v << 1 | bit(r, at); return v; }

        private static int[] hevc(byte[] r) {
            if (r == null) return null;
            int[] at = {4};
            int sub = bits(r, at, 3);
            at[0]++;                                      // temporal_id_nesting
            at[0] += 96;                                  // general profile_tier_level and level
            boolean[] profile = new boolean[8], level = new boolean[8];
            for (int i = 0; i < sub; i++) { profile[i] = bit(r, at) == 1; level[i] = bit(r, at) == 1; }
            if (sub > 0) at[0] += 2 * (8 - sub);
            for (int i = 0; i < sub; i++) { if (profile[i]) at[0] += 88; if (level[i]) at[0] += 8; }
            ue(r, at);                                    // sps id
            int chroma = ue(r, at);
            if (chroma == 3) bit(r, at);
            int w = ue(r, at), h = ue(r, at);
            if (bit(r, at) == 1) {                        // conformance window (in chroma units)
                int cw = chroma == 1 || chroma == 2 ? 2 : 1, chh = chroma == 1 ? 2 : 1;
                int left = ue(r, at), right = ue(r, at), top = ue(r, at), bottom = ue(r, at);
                w -= cw * (left + right);
                h -= chh * (top + bottom);
            }
            return w > 0 && h > 0 ? new int[]{w, h} : null;
        }

        private static int[] avc(byte[] r) {
            if (r == null || r.length < 4) return null;
            int[] at = {24};
            int profile = r[0] & 0xff, chroma = 1;
            ue(r, at);
            if (profile == 100 || profile == 110 || profile == 122 || profile == 244 || profile == 44 || profile == 83
                    || profile == 86 || profile == 118 || profile == 128 || profile == 138 || profile == 139
                    || profile == 134 || profile == 135) {
                chroma = ue(r, at);
                if (chroma == 3) bit(r, at);
                ue(r, at); ue(r, at); bit(r, at);
                if (bit(r, at) == 1) {
                    for (int i = 0; i < (chroma != 3 ? 8 : 12); i++) {
                        if (bit(r, at) == 0) continue;
                        int last = 8, next = 8;
                        for (int j = 0; j < (i < 6 ? 16 : 64); j++) {
                            if (next != 0) next = (last + se(r, at) + 256) % 256;
                            last = next == 0 ? last : next;
                        }
                    }
                }
            }
            ue(r, at);
            int poc = ue(r, at);
            if (poc == 0) ue(r, at);
            else if (poc == 1) { bit(r, at); se(r, at); se(r, at); for (int i = ue(r, at); i > 0; i--) se(r, at); }
            ue(r, at); bit(r, at);
            int wm = ue(r, at) + 1, hm = ue(r, at) + 1, frames = bit(r, at);
            if (frames == 0) bit(r, at);                  // mb_adaptive_frame_field
            bit(r, at);                                   // direct_8x8_inference
            int w = wm * 16, h = hm * 16 * (2 - frames);
            if (bit(r, at) == 1) {                        // frame cropping
                int cx = chroma == 1 || chroma == 2 ? 2 : 1, cy = (chroma == 1 ? 2 : 1) * (2 - frames);
                int left = ue(r, at), right = ue(r, at), top = ue(r, at), bottom = ue(r, at);
                w -= cx * (left + right);
                h -= cy * (top + bottom);
            }
            return new int[]{w, h};
        }

        /** AV1 low-overhead OBUs: the sequence header's max frame size. */
        private static int[] av1(ByteBuffer b, int n) {
            for (int at = 0; at < n; ) {
                int h = b.get(at) & 0xff, type = (h >> 3) & 15, ext = (h >> 2) & 1;
                if (((h >> 1) & 1) == 0) return null;
                int p = at + 1 + ext;
                long size = 0;
                for (int i = 0; i < 8 && p < n; i++) { int c = b.get(p++) & 0xff; size |= (long) (c & 0x7f) << (7 * i); if ((c & 0x80) == 0) break; }
                if (size > n - p) return null;
                if (type == 1) {
                    byte[] r = new byte[(int) Math.min(size, 128)];
                    for (int i = 0; i < r.length; i++) r[i] = b.get(p + i);
                    return av1Sequence(r);
                }
                at = p + (int) size;
            }
            return null;
        }

        private static int[] av1Sequence(byte[] r) {
            int[] at = {0};
            bits(r, at, 3);                               // seq_profile
            bit(r, at);                                   // still_picture
            if (bit(r, at) == 1) bits(r, at, 5);          // reduced_still_picture_header: seq_level_idx
            else {
                boolean timing = bit(r, at) == 1, model = false;
                int delayLength = 0;
                if (timing) {
                    bits(r, at, 32); bits(r, at, 32);
                    if (bit(r, at) == 1) {                // equal_picture_interval: uvlc
                        int zeros = 0;
                        while (bit(r, at) == 0) zeros++;
                        if (zeros < 32) bits(r, at, zeros);
                    }
                    model = bit(r, at) == 1;
                    if (model) { delayLength = bits(r, at, 5) + 1; bits(r, at, 32); bits(r, at, 5); bits(r, at, 5); }
                }
                boolean initial = bit(r, at) == 1;
                int points = bits(r, at, 5) + 1;
                for (int i = 0; i < points; i++) {
                    bits(r, at, 12);
                    if (bits(r, at, 5) > 7) bit(r, at);
                    if (model && bit(r, at) == 1) { bits(r, at, delayLength); bits(r, at, delayLength); bit(r, at); }
                    if (initial && bit(r, at) == 1) bits(r, at, 4);
                }
            }
            int wb = bits(r, at, 4) + 1, hb = bits(r, at, 4) + 1;
            return new int[]{bits(r, at, wb) + 1, bits(r, at, hb) + 1};
        }

        /** VP9 key frame header: frame_width_minus_1, frame_height_minus_1. */
        private static int[] vp9(ByteBuffer b, int n) {
            if (n < 10) return null;
            byte[] r = new byte[Math.min(n, 16)];
            for (int i = 0; i < r.length; i++) r[i] = b.get(i);
            int[] at = {0};
            if (bits(r, at, 2) != 2) return null;
            int profile = bit(r, at) | bit(r, at) << 1;
            if (profile == 3) bit(r, at);
            if (bit(r, at) == 1) return null;             // show_existing_frame
            if (bit(r, at) != 0) return null;             // not a key frame
            bit(r, at); bit(r, at);                       // show_frame, error_resilient
            if (bits(r, at, 24) != 0x498342) return null; // sync code
            if (profile >= 2) bit(r, at);                 // ten_or_twelve_bit
            int space = bits(r, at, 3);
            if (space != 7) { bit(r, at); if (profile == 1 || profile == 3) { bits(r, at, 2); bit(r, at); } }
            else if (profile == 1 || profile == 3) bit(r, at);
            return new int[]{bits(r, at, 16) + 1, bits(r, at, 16) + 1};
        }
    }
    /**
     * Closed captions carried in the video (ATSC A/53 Part 4 cc_data): MPEG-2 picture user data,
     * H.264 and HEVC SEI (ITU-T T.35, "GA94"). They come in decode order; the queue hands them out
     * by presentation time.
     */
    static final class CaptionData {
        private CaptionData() {}

        /** The unit's valid cc_data triples, or null. Stops at the first picture data. */
        static byte[] extract(int codec, ByteBuffer b, int n) {
            if (codec != Engine.CODEC_MPEG2 && codec != Engine.CODEC_AVC && codec != Engine.CODEC_HEVC) return null;
            java.io.ByteArrayOutputStream out = null;
            for (int i = 0; i + 4 < n; i++) {
                if (b.get(i) != 0 || b.get(i + 1) != 0 || b.get(i + 2) != 1) continue;
                int h = b.get(i + 3) & 0xff;
                if (codec == Engine.CODEC_MPEG2) {
                    if (h >= 0x01 && h <= 0xaf) break;                   // slices: the picture
                    if (h == 0xb2 && i + 9 < n && b.get(i + 4) == 'G' && b.get(i + 5) == 'A' && b.get(i + 6) == '9'
                            && b.get(i + 7) == '4' && b.get(i + 8) == 3) {
                        byte[] r = new byte[Math.min(n - i - 9, 2 + 31 * 3)];
                        for (int k = 0; k < r.length; k++) r[k] = b.get(i + 9 + k);
                        out = ccData(r, 0, out);
                    }
                } else {
                    int type = codec == Engine.CODEC_AVC ? h & 0x1f : (h >> 1) & 0x3f;
                    boolean vcl = codec == Engine.CODEC_AVC ? type >= 1 && type <= 5 : type <= 31;
                    if (vcl) break;
                    boolean sei = codec == Engine.CODEC_AVC ? type == 6 : type == 39;
                    if (sei) out = sei(rbsp(b, i + 3 + (codec == Engine.CODEC_AVC ? 1 : 2), n), out);
                }
                i += 2;
            }
            return out == null || out.size() == 0 ? null : out.toByteArray();
        }

        /** A NAL unit's payload without emulation prevention, up to the next start code. */
        private static byte[] rbsp(ByteBuffer b, int from, int n) {
            byte[] r = new byte[Math.max(0, Math.min(n - from, 4096))];
            int k = 0, zeros = 0;
            for (int j = from; j < n && k < r.length; j++) {
                int v = b.get(j) & 0xff;
                if (zeros >= 2 && v == 3) { zeros = 0; continue; }
                if (zeros >= 2 && v <= 2) { k -= 2; break; }               // the next start code
                zeros = v == 0 ? zeros + 1 : 0;
                r[k++] = (byte) v;
            }
            return java.util.Arrays.copyOf(r, Math.max(0, k));
        }

        /** SEI messages: user_data_registered_itu_t_t35 (4) with the ATSC "GA94" cc_data. */
        private static java.io.ByteArrayOutputStream sei(byte[] r, java.io.ByteArrayOutputStream out) {
            int i = 0;
            while (i + 2 <= r.length) {
                int type = 0, size = 0;
                while (i < r.length && (r[i] & 0xff) == 0xff) { type += 255; i++; }
                if (i >= r.length) break;
                type += r[i++] & 0xff;
                while (i < r.length && (r[i] & 0xff) == 0xff) { size += 255; i++; }
                if (i >= r.length) break;
                size += r[i++] & 0xff;
                if (i + size > r.length) break;
                if (type == 4 && size >= 10 && (r[i] & 0xff) == 0xb5 && r[i + 1] == 0 && r[i + 2] == 0x31
                        && r[i + 3] == 'G' && r[i + 4] == 'A' && r[i + 5] == '9' && r[i + 6] == '4' && r[i + 7] == 3)
                    out = ccData(r, i + 8, out);
                i += size;
                if (i < r.length && (r[i] & 0xff) == 0x80) break;              // rbsp trailing bits
            }
            return out;
        }

        /** cc_data(): process_cc_data_flag, cc_count, em_data, then cc_count triples. */
        private static java.io.ByteArrayOutputStream ccData(byte[] r, int at, java.io.ByteArrayOutputStream out) {
            if (at + 2 > r.length || (r[at] & 0x40) == 0) return out;
            int count = r[at] & 0x1f;
            for (int k = 0; k < count && at + 2 + 3 * k + 3 <= r.length; k++) {
                int m = r[at + 2 + 3 * k] & 0xff;
                if ((m & 0x04) == 0) continue;                                 // cc_valid
                if (out == null) out = new java.io.ByteArrayOutputStream();
                out.write(m & 3);
                out.write(r[at + 3 + 3 * k]);
                out.write(r[at + 4 + 3 * k]);
            }
            return out;
        }

        /** Holds cc_data until its picture shows. */
        static final class Queue {
            private final java.util.TreeMap<Long, byte[]> byPts = new java.util.TreeMap<>();
            private int serial = -1;
            volatile long lastShown = Long.MIN_VALUE;   // the newest picture handed to the screen
            volatile int lastSerial = -1;

            synchronized void add(int s, long pts, byte[] cc) {
                if (s != serial) { byPts.clear(); serial = s; }
                byte[] had = byPts.get(pts);
                if (had != null) {                                             // two fields of one picture
                    byte[] both = java.util.Arrays.copyOf(had, had.length + cc.length);
                    System.arraycopy(cc, 0, both, had.length, cc.length);
                    cc = both;
                }
                byPts.put(pts, cc);
                while (byPts.size() > 240) byPts.pollFirstEntry();             // nothing shown for seconds
            }

            void release(int s, long shownPts, Listener listener) {
                lastShown = shownPts;
                lastSerial = s;
                java.util.List<byte[]> due = null;
                synchronized (this) {
                    if (s != serial) return;
                    while (!byPts.isEmpty() && byPts.firstKey() <= shownPts) {
                        if (due == null) due = new java.util.ArrayList<>();
                        due.add(byPts.pollFirstEntry().getValue());
                    }
                }
                if (due != null) for (byte[] cc : due) listener.onCaptions(s, cc);
            }
        }
    }
}
