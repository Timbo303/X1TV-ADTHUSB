// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import org.json.JSONObject;

/**
 * Plays a DVR recording (.ts, .mp4 or .mkv) on the TV's surface.
 *
 * Audio drives the clock. A passthrough track is paused whenever nothing is being written to it
 * (pause, seek, end): the box's Dolby MS12 decoder spins and can hang the system on a track that
 * runs dry.
 */
final class RecordingPlayer {
    interface Listener {
        void onPlaybackEnded();
        void onPlaybackError(String message);
    }

    private static final String TAG = "X1Play";
    private static final AudioAttributes ATTRIBUTES = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build();

    final Dvr.Recording recording;
    volatile long durationUs;
    /** Media time of the recording's first picture: .ts keeps broadcast timestamps, .mp4/.mkv start at 0. */
    private volatile long originUs = 0;
    private final Surface surface;
    private final Listener listener;
    private final android.os.Handler ui;
    private final Clock clock = new Clock();
    private volatile boolean running = true, paused, videoDone, audioDone;
    private volatile int seekGen;
    private volatile long seekUs = -1;
    private Thread videoThread, audioThread;

    RecordingPlayer(Dvr.Recording r, Surface surface, android.os.Handler ui, Listener listener) {
        recording = r;
        this.surface = surface;
        this.ui = ui;
        this.listener = listener;
        durationUs = Math.round(r.info.optDouble("seconds", 0) * 1_000_000);
        if (durationUs <= 0 && r.info.optLong("end") > r.info.optLong("start"))   // .ts: from the wall clock
            durationUs = (r.info.optLong("end") - r.info.optLong("start")) * 1000;
    }

    void start() {
        Thread setup = new Thread(() -> {
            try {
                if (recording.info.optBoolean("protected"))
                    throw new IOException("This recording is from a protected channel and doesn't play here.");
                videoThread = new Thread(this::videoLoop, "X1Play video");
                audioThread = new Thread(this::audioLoop, "X1Play audio");
                videoThread.start();
                audioThread.start();
            } catch (Exception e) {
                fail(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            }
        }, "X1Play setup");
        setup.start();
    }

    // ------------------------------------------------------------------ controls

    long positionUs() {
        long s = seekUs;
        if (s >= 0) return s;
        long p = clock.now();
        return p == Long.MIN_VALUE ? 0 : Math.max(0, p - originUs);
    }

    boolean paused() { return paused; }

    void togglePause() {
        paused = !paused;
        if (paused) clock.pause(); else clock.resume();
    }

    void seekBy(long deltaUs) { seekTo(positionUs() + deltaUs); }

    void seekTo(long us) {
        long max = durationUs > 0 ? Math.max(0, durationUs - 2_000_000) : Long.MAX_VALUE;
        seekUs = Math.max(0, Math.min(us, max));
        videoDone = audioDone = false;
        seekGen++;
    }

    void release() {
        running = false;
        try {
            if (videoThread != null) videoThread.join(1500);
            if (audioThread != null) audioThread.join(1500);
        } catch (InterruptedException ignored) { }
    }

    private void fail(String message) {
        if (!running) return;
        running = false;
        Log.w(TAG, "playback failed: " + message);
        ui.post(() -> listener.onPlaybackError(message));
    }

    private void maybeEnded() {
        if (videoDone && audioDone && running && seekUs < 0) ui.post(listener::onPlaybackEnded);
    }

    // ------------------------------------------------------------------ video

    private void videoLoop() {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec codec = null;
        try {
            ex.setDataSource(recording.file.getPath());
            int track = track(ex, "video/");
            if (track < 0) { videoDone = true; clock.noVideo(); maybeEnded(); return; }
            ex.selectTrack(track);
            MediaFormat f = ex.getTrackFormat(track);
            long first = ex.getSampleTime();
            if (first < 0) {   // the Amlogic extractor has nothing queued for a .ts track until it seeks
                ex.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                first = ex.getSampleTime();
            }
            Log.i(TAG, "video " + f + ", first sample " + first);
            originUs = Math.max(0, first);
            if (durationUs <= 0 && f.containsKey(MediaFormat.KEY_DURATION)) durationUs = f.getLong(MediaFormat.KEY_DURATION);
            if (durationUs > 24 * 3600_000_000L) durationUs = 0;   // a recording from before timelines were rebased
            f.setInteger(MediaFormat.KEY_MAX_WIDTH, 1920);    // the decoder pool is shared and small: never reserve 4K
            f.setInteger(MediaFormat.KEY_MAX_HEIGHT, 1088);
            if (!f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 << 20);
            codec = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME));
            codec.configure(f, surface, null, 0);
            codec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int gen = -1, pending = -1;
            boolean inputDone = false, outputDone = false;
            long waitedFor = 0, frames = 0, inputs = 0;
            while (running) {
                if (gen != seekGen) {
                    gen = seekGen;
                    if (pending >= 0) { codec.releaseOutputBuffer(pending, false); pending = -1; }
                    if (seekUs >= 0) {
                        ex.seekTo(originUs + seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                        codec.flush();
                    }
                    inputDone = outputDone = false;
                    long from = ex.getSampleTime();
                    clock.videoFrom(from, gen);
                    Log.i(TAG, "video from " + from + " (gen " + gen + ")");
                    seekUs = -1;
                    waitedFor = System.nanoTime();
                }
                if (!inputDone) {
                    int in = codec.dequeueInputBuffer(5_000);
                    if (in >= 0) {
                        ByteBuffer b = codec.getInputBuffer(in);
                        int size = ex.readSampleData(b, 0);
                        long pts = ex.getSampleTime();
                        boolean sync = (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0;
                        if (++inputs == 1)
                            Log.i(TAG, "video input: " + size + " bytes at " + pts + (sync ? ", sync" : ""));
                        if (size < 0) {
                            codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            int flags = sync ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                            codec.queueInputBuffer(in, 0, size, pts, flags);
                            ex.advance();
                        }
                    }
                }
                if (pending < 0 && !outputDone) {
                    int out = codec.dequeueOutputBuffer(info, 5_000);
                    if (out >= 0) {
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            codec.releaseOutputBuffer(out, false);
                            outputDone = true;
                            videoDone = true;
                            maybeEnded();
                        } else pending = out;
                    }
                }
                if (pending >= 0) {
                    if (paused) { Thread.sleep(15); continue; }
                    long now = clock.now();
                    if (now == Long.MIN_VALUE) {
                        // Wait for sound to start the clock; a recording without audio starts it here.
                        if (System.nanoTime() - waitedFor > 1_500_000_000L) clock.startFromVideo(info.presentationTimeUs, gen);
                        else { Thread.sleep(5); continue; }
                        now = clock.now();
                    }
                    long early = info.presentationTimeUs - now;
                    if (++frames == 1 || frames % 1800 == 0)
                        Log.i(TAG, "video frame " + frames + " pts " + info.presentationTimeUs + " clock " + now + " early " + early);
                    if (early > 20_000) { Thread.sleep(Math.min(early / 1000 - 10, 30)); continue; }
                    if (early < -80_000) codec.releaseOutputBuffer(pending, false);   // late: drop
                    else codec.releaseOutputBuffer(pending, System.nanoTime() + Math.max(0, early) * 1000);
                    pending = -1;
                }
                if (outputDone) Thread.sleep(20);
            }
        } catch (Exception e) {
            fail("Video: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
        } finally {
            if (codec != null) try { codec.stop(); } catch (Exception ignored) { }
            if (codec != null) try { codec.release(); } catch (Exception ignored) { }
            ex.release();
        }
    }

    // ------------------------------------------------------------------ audio

    /** Where audio samples come from: MediaExtractor, or (for AC-4 in .mkv, which Android can't read) our own reader. */
    private interface AudioSource {
        String mime();
        /** Reads the next sample into b (cleared); size, or -1 at the end. */
        int read(ByteBuffer b) throws IOException;
        long time();
        void seek(long us) throws IOException;
        void close();
    }

    private void audioLoop() {
        AudioSource src = null;
        MediaCodec decode = null;
        AudioTrack track = null;
        try {
            src = openAudio();
            if (src == null) { audioDone = true; clock.noAudio(); maybeEnded(); return; }
            String mime = src.mime();
            int enc = mime.equals("audio/ac4") ? AudioFormat.ENCODING_AC4 : mime.equals("audio/eac3") ? AudioFormat.ENCODING_E_AC3
                    : mime.equals("audio/ac3") ? AudioFormat.ENCODING_AC3 : AudioFormat.ENCODING_INVALID;
            AudioFormat direct = enc == AudioFormat.ENCODING_INVALID ? null : new AudioFormat.Builder().setEncoding(enc)
                    .setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build();
            boolean passthrough = direct != null && AudioTrack.isDirectPlaybackSupported(direct, ATTRIBUTES);
            // The output is opened only when the first sample is ready to write (as the live player does):
            // an open Dolby passthrough stream with nothing in it makes the MS12 HAL spin at RT priority.
            if (!passthrough) {
                MediaFormat f = MediaFormat.createAudioFormat(mime, 48000, 2);
                decode = MediaCodec.createDecoderByType(mime);
                decode.configure(f, null, null, 0);
                decode.start();
            }
            Log.i(TAG, "audio " + mime + (passthrough ? " passthrough" : " decoded to PCM") + ", origin " + originUs);
            long written = 0, lastWrite = 0, lastStat = System.nanoTime();
            int samples = 0, skipped = 0;
            ByteBuffer in = ByteBuffer.allocateDirect(1 << 20);
            ByteBuffer frame = ByteBuffer.allocateDirect((1 << 20) + 16);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            AudioTimestamp ts = new AudioTimestamp();
            int gen = -1;
            long basePts = Long.MIN_VALUE, trackPts = 0, lastSync = 0;
            boolean ended = false;
            // Never leave a Dolby output open without data: on this box (Amlogic MS12) a paused or dry
            // passthrough track spins the HAL at RT priority, which hung the whole system on 2026-12-26.
            // So pause, seek, the end and any stall close the output; the next sample opens a new one.
            while (running) {
                long tick = System.nanoTime();
                if (track != null && tick - lastWrite > 400_000_000L) {
                    track = closeTrack(track);
                    Log.i(TAG, "no audio written for 400 ms; output closed");
                }
                if (tick - lastStat > 30_000_000_000L) {
                    lastStat = tick;
                    Log.i(TAG, "audio: " + samples + " samples, " + written + " bytes written, clock " + clock.now());
                }
                if (gen != seekGen) {
                    gen = seekGen;
                    track = closeTrack(track);
                    if (decode != null) decode.flush();
                    long to = clock.waitVideoStart(gen, originUs + Math.max(0, seekUs));
                    src.seek(to);
                    basePts = Long.MIN_VALUE;
                    ended = false;
                }
                if (paused || ended) {
                    track = closeTrack(track);
                    Thread.sleep(20);
                    continue;
                }
                int n = src.read(in);
                if (n < 0) {
                    ended = true;
                    audioDone = true;
                    maybeEnded();
                    continue;
                }
                long pts = src.time();
                if (basePts == Long.MIN_VALUE) {
                    long videoStart = clock.videoStart(gen);
                    if (videoStart != Long.MIN_VALUE && pts < videoStart - 20_000) { skipped++; continue; }   // before the first picture
                    basePts = pts;
                    clock.startFromAudio(pts, System.nanoTime() + 150_000_000L, gen);
                    Log.i(TAG, "audio starts at " + pts + " (video from " + videoStart + ", skipped " + skipped + ")");
                    skipped = 0;
                }
                samples++;
                if (track == null) {
                    track = openTrack(passthrough ? direct : null);
                    track.play();
                    trackPts = pts;   // the track's frame count starts here
                    lastSync = 0;
                    Log.i(TAG, "audio output opened at pts " + pts + ", sample " + n + " bytes");
                }
                lastWrite = System.nanoTime();
                written += n;
                if (passthrough) {
                    in.limit(n).position(0);
                    frame.clear();
                    // ETSI TS 103 190-1 Annex G. The Amlogic extractor already frames AC-4 this way; a second
                    // header makes MS12 discard every frame (and spin on the empty stream).
                    if (enc == AudioFormat.ENCODING_AC4 && !(n > 2 && (in.get(0) & 0xFF) == 0xAC && ((in.get(1) & 0xFE) == 0x40)))
                        ac4SyncHeader(frame, n);
                    frame.put(in).flip();
                    writeAll(track, frame);
                } else decodeSample(decode, in, n, pts, info, track);
                long now = System.nanoTime();
                lastWrite = now;
                if (now - lastSync > 500_000_000L && track.getTimestamp(ts) && ts.framePosition > 0) {
                    lastSync = now;
                    clock.sync(trackPts + ts.framePosition * 1_000_000L / 48000, ts.nanoTime, gen);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "audio", e);
            audioDone = true;
            clock.noAudio();   // keep the picture going on the system clock
            maybeEnded();
        } finally {
            closeTrack(track);
            if (decode != null) try { decode.release(); } catch (Exception ignored) { }
            if (src != null) src.close();
        }
    }

    private AudioSource openAudio() throws IOException {
        MediaExtractor ex = new MediaExtractor();
        ex.setDataSource(recording.file.getPath());
        int t = track(ex, "audio/");
        if (t >= 0) {
            ex.selectTrack(t);
            return new ExtractorAudio(ex, ex.getTrackFormat(t).getString(MediaFormat.KEY_MIME));
        }
        ex.release();
        if (recording.file.getName().endsWith(".mkv")) return MkvAudio.open(recording.file);
        return null;
    }

    private static int track(MediaExtractor ex, String prefix) {
        for (int i = 0; i < ex.getTrackCount(); i++) {
            String m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (m != null && m.startsWith(prefix)) return i;
        }
        return -1;
    }

    private static void decodeSample(MediaCodec c, ByteBuffer b, int n, long pts, MediaCodec.BufferInfo info, AudioTrack track) {
        int idx = c.dequeueInputBuffer(20_000);
        if (idx >= 0) {
            ByteBuffer dest = c.getInputBuffer(idx);
            dest.clear();
            b.limit(n).position(0);
            dest.put(b);
            c.queueInputBuffer(idx, 0, n, pts, 0);
        }
        int o;
        while ((o = c.dequeueOutputBuffer(info, 0)) >= 0) {
            ByteBuffer pcm = c.getOutputBuffer(o);
            pcm.position(info.offset).limit(info.offset + info.size);
            writeAll(track, pcm);
            c.releaseOutputBuffer(o, false);
        }
    }

    /** An output; the HAL closes the previous direct output asynchronously, so a new one can fail for a while. */
    private static AudioTrack openTrack(AudioFormat direct) throws Exception {
        for (int attempt = 0; ; attempt++) {
            try {
                return direct != null ? new AudioTrack.Builder().setAudioAttributes(ATTRIBUTES).setAudioFormat(direct)
                        .setBufferSizeInBytes(12 * 1024).setTransferMode(AudioTrack.MODE_STREAM).build() : pcmTrack();
            } catch (UnsupportedOperationException e) {
                // MS12 can take well over 300 ms to tear down an AC-4 pipeline after a seek.
                if (attempt >= 60) throw e;
                Thread.sleep(50);
            }
        }
    }

    private static AudioTrack closeTrack(AudioTrack t) {
        if (t != null) try { t.pause(); t.flush(); t.release(); } catch (Exception ignored) { }
        return null;
    }

    private static AudioTrack pcmTrack() {
        AudioFormat pcm = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build();
        return new AudioTrack.Builder().setAudioAttributes(ATTRIBUTES).setAudioFormat(pcm)
                .setBufferSizeInBytes(Math.max(AudioTrack.getMinBufferSize(48000, AudioFormat.CHANNEL_OUT_STEREO,
                        AudioFormat.ENCODING_PCM_16BIT) * 2, 32 * 1024)).setTransferMode(AudioTrack.MODE_STREAM).build();
    }

    private static void ac4SyncHeader(ByteBuffer out, int size) {
        out.put((byte) 0xAC).put((byte) 0x40).put((byte) 0xFF).put((byte) 0xFF)
                .put((byte) (size >> 16)).put((byte) (size >> 8)).put((byte) size);
    }

    private static void writeAll(AudioTrack t, ByteBuffer b) {
        int guard = 0;
        while (b.hasRemaining() && guard++ < 200) {
            int w = t.write(b, b.remaining(), AudioTrack.WRITE_BLOCKING);
            if (w < 0) return;
        }
    }

    private static final class ExtractorAudio implements AudioSource {
        private final MediaExtractor ex;
        private final String mime;
        private long time;
        ExtractorAudio(MediaExtractor ex, String mime) { this.ex = ex; this.mime = mime; }
        public String mime() { return mime; }
        public int read(ByteBuffer b) {
            b.clear();
            int n = ex.readSampleData(b, 0);
            if (n < 0) return -1;
            time = ex.getSampleTime();
            ex.advance();
            return n;
        }
        public long time() { return time; }
        public void seek(long us) { ex.seekTo(us, MediaExtractor.SEEK_TO_CLOSEST_SYNC); }
        public void close() { ex.release(); }
    }

    // ------------------------------------------------------------------ clock

    /** Media time, started by audio (or by video when a recording has no sound). */
    private static final class Clock {
        private long anchorPts = Long.MIN_VALUE, anchorNanos;
        private boolean frozen;
        private int gen = -1;
        private long videoStartPts = Long.MIN_VALUE;
        private int videoGen = -1;
        private boolean noAudio, noVideo;

        synchronized long now() {
            if (anchorPts == Long.MIN_VALUE) return Long.MIN_VALUE;
            if (frozen) return anchorPts;
            return anchorPts + (System.nanoTime() - anchorNanos) / 1000;
        }
        synchronized void pause() { long n = now(); if (n != Long.MIN_VALUE) { anchorPts = n; anchorNanos = System.nanoTime(); } frozen = true; }
        synchronized void resume() { if (anchorPts != Long.MIN_VALUE) anchorNanos = System.nanoTime(); frozen = false; }

        /** The video thread has sought: its first sample is at pts (a keyframe). */
        synchronized void videoFrom(long pts, int g) {
            videoStartPts = pts;
            videoGen = g;
            anchorPts = Long.MIN_VALUE;
            gen = g;
            notifyAll();
        }
        synchronized long videoStart(int g) { return videoGen == g ? videoStartPts : Long.MIN_VALUE; }
        /** Where audio should seek for generation g: the video keyframe, once the video thread has found it. */
        synchronized long waitVideoStart(int g, long fallback) throws InterruptedException {
            long until = System.currentTimeMillis() + 1000;
            while (videoGen != g && !noVideo && System.currentTimeMillis() < until) wait(50);
            return videoGen == g && videoStartPts >= 0 ? videoStartPts : fallback;
        }
        synchronized void startFromAudio(long pts, long heardAtNanos, int g) {
            if (g != gen && !noVideo) return;   // from before the last seek
            gen = g;
            anchorPts = pts;
            anchorNanos = heardAtNanos;
            if (frozen) { anchorNanos = System.nanoTime(); }
        }
        synchronized void startFromVideo(long pts, int g) {
            if (anchorPts != Long.MIN_VALUE || g != gen) return;
            anchorPts = pts;
            anchorNanos = System.nanoTime();
        }
        /** The track says pts was heard at nanos: correct drift beyond 30 ms. */
        synchronized void sync(long pts, long nanos, int g) {
            if (g != gen || frozen || anchorPts == Long.MIN_VALUE) return;
            long expected = anchorPts + (nanos - anchorNanos) / 1000;
            if (Math.abs(expected - pts) > 30_000) { anchorPts = pts; anchorNanos = nanos; }
        }
        synchronized void noAudio() { noAudio = true; notifyAll(); }
        synchronized void noVideo() { noVideo = true; notifyAll(); }
    }

    // ------------------------------------------------------------------ .mkv audio

    /** Reads the audio track of an X1 TV .mkv (Tracks, then Clusters of SimpleBlocks, 1 ms timestamps). */
    private static final class MkvAudio implements AudioSource {
        private final RandomAccessFile f;
        private final String mime;
        private final int number;
        private final long firstCluster, end;
        private long pos, clusterTime, clusterEnd = -1, time;

        private MkvAudio(RandomAccessFile f, String mime, int number, long firstCluster, long end) {
            this.f = f; this.mime = mime; this.number = number; this.firstCluster = firstCluster; this.end = end;
            pos = firstCluster;
        }

        static MkvAudio open(File file) throws IOException {
            RandomAccessFile f = new RandomAccessFile(file, "r");
            try {
                long len = f.length(), p = 0;
                long[] e = element(f, p);                      // EBML header
                p = e[2] + e[1];
                e = element(f, p);                             // Segment
                if (e[0] != 0x18538067) throw new IOException("not Matroska");
                long segEnd = e[1] < 0 ? len : Math.min(len, e[2] + e[1]);
                p = e[2];
                String mime = null;
                int number = -1;
                while (p < segEnd) {
                    e = element(f, p);
                    if (e[0] == 0x1654AE6B) {                  // Tracks
                        long q = e[2], tEnd = e[2] + e[1];
                        while (q < tEnd) {
                            long[] te = element(f, q);
                            if (te[0] == 0xAE) {
                                long r = te[2], rEnd = te[2] + te[1];
                                int num = -1, type = 0;
                                String id = "";
                                while (r < rEnd) {
                                    long[] x = element(f, r);
                                    if (x[0] == 0xD7) num = (int) uint(f, x[2], (int) x[1]);
                                    if (x[0] == 0x83) type = (int) uint(f, x[2], (int) x[1]);
                                    if (x[0] == 0x86) id = string(f, x[2], (int) x[1]);
                                    r = x[2] + x[1];
                                }
                                String m = id.equals("A_AC4") ? "audio/ac4" : id.equals("A_EAC3") ? "audio/eac3"
                                        : id.equals("A_AC3") ? "audio/ac3" : null;
                                if (type == 2 && m != null) { mime = m; number = num; }
                            }
                            q = te[2] + te[1];
                        }
                    }
                    if (e[0] == 0x1F43B675) {                  // first Cluster
                        if (mime == null) { f.close(); return null; }
                        return new MkvAudio(f, mime, number, p, segEnd);
                    }
                    if (e[1] < 0) break;
                    p = e[2] + e[1];
                }
                f.close();
                return null;
            } catch (IOException ex) { f.close(); throw ex; }
        }

        public String mime() { return mime; }
        public long time() { return time; }

        public int read(ByteBuffer b) throws IOException {
            while (true) {
                if (clusterEnd < 0 || pos >= clusterEnd) {
                    if (clusterEnd >= 0) pos = clusterEnd;
                    if (pos >= end) return -1;
                    long[] c = element(f, pos);
                    if (c[0] != 0x1F43B675) {              // Cues or other trailing elements
                        if (c[1] < 0) return -1;
                        pos = c[2] + c[1];
                        clusterEnd = -1;
                        continue;
                    }
                    clusterEnd = c[1] < 0 ? end : c[2] + c[1];
                    pos = c[2];
                    clusterTime = 0;
                }
                long[] x = element(f, pos);
                pos = x[2] + x[1];
                if (x[0] == 0xE7) { clusterTime = uint(f, x[2], (int) x[1]); continue; }
                if (x[0] != 0xA3 || x[1] < 4) continue;
                f.seek(x[2]);
                int trackNo = f.read() & 0x7F;             // one-byte track number (X1 TV writes 1 and 2)
                int rel = (short) ((f.read() << 8) | f.read());
                f.read();                                  // flags
                int size = (int) x[1] - 4;
                if (trackNo != number) continue;
                if (size > b.capacity()) continue;
                byte[] data = new byte[size];
                f.readFully(data);
                b.clear();
                b.put(data);
                time = (clusterTime + rel) * 1000;
                return size;
            }
        }

        public void seek(long us) throws IOException {
            long target = us / 1000;
            long p = firstCluster, best = firstCluster;
            while (p < end) {                              // cluster headers only: sizes let us skip the bodies
                long[] c = element(f, p);
                if (c[0] != 0x1F43B675 || c[1] < 0) break;
                long[] t = element(f, c[2]);
                if (t[0] == 0xE7 && uint(f, t[2], (int) t[1]) > target) break;
                best = p;
                p = c[2] + c[1];
            }
            pos = best;
            clusterEnd = -1;
        }

        public void close() { try { f.close(); } catch (IOException ignored) { } }

        /** {id, size (-1 unknown), body offset} */
        private static long[] element(RandomAccessFile f, long at) throws IOException {
            f.seek(at);
            int b = f.read();
            if (b < 0) throw new IOException("end of file");
            int len = Integer.numberOfLeadingZeros(b) - 23;
            if (len < 1 || len > 4) throw new IOException("bad element id");
            long id = b;
            for (int i = 1; i < len; i++) id = (id << 8) | f.read();
            int s = f.read();
            int sl = Integer.numberOfLeadingZeros(s) - 23;
            if (sl < 1 || sl > 8) throw new IOException("bad element size");
            long size = s & (0xFF >> sl);
            boolean unknown = size == (0xFF >> sl);
            for (int i = 1; i < sl; i++) {
                int v = f.read();
                size = (size << 8) | v;
                if (v != 0xFF) unknown = false;
            }
            return new long[]{id, unknown ? -1 : size, at + len + sl};
        }

        private static long uint(RandomAccessFile f, long at, int n) throws IOException {
            f.seek(at);
            long v = 0;
            for (int i = 0; i < n; i++) v = (v << 8) | f.read();
            return v;
        }

        private static String string(RandomAccessFile f, long at, int n) throws IOException {
            byte[] b = new byte[n];
            f.seek(at);
            f.readFully(b);
            int z = 0;
            while (z < n && b[z] != 0) z++;
            return new String(b, 0, z, java.nio.charset.StandardCharsets.US_ASCII);
        }
    }
}
