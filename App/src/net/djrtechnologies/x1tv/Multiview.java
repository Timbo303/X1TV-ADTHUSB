// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.view.Surface;

/**
 * Multiview screens beside the main player: engine views 1..Engine.VIEWS, each a channel
 * of the tuned multiplex decoded by its own hardware decoder to its own Surface. The X1
 * has one tuner, so every screen shares the main channel's multiplex (Engine.sameMultiplex).
 * Sound plays from one screen at a time; screen 0 is the caller's main player, which the
 * caller switches with Player.setAudio. Use from one thread.
 */
final class Multiview {
    interface Listener {
        void onFirstFrame(int view);
        /** The picture's display aspect (MPEG-2 sequence header), when it is known. */
        void onAspect(int view, float aspect);
    }

    private final Engine engine;
    private final Listener listener;
    private final Channel[] channels = new Channel[Engine.VIEWS + 1];
    private final Surface[] surfaces = new Surface[Engine.VIEWS + 1];
    private MultiviewCanvas canvas;   // All screens drawn by the GPU into one layer, when set
    private final Player[] players = new Player[Engine.VIEWS + 1];
    private int audible;          // 0 = the main player
    private boolean muted;

    Multiview(Engine engine, Listener listener) {
        this.engine = engine;
        this.listener = listener;
    }

    Channel channel(int view) { return channels[view]; }

    int audible() { return audible; }

    /** Shows c on screen view (1..Engine.VIEWS), or removes the screen when c is null. */
    void set(int view, Channel c) {
        if (c == channels[view]) return;
        channels[view] = c;
        if (c == null && audible == view) audible = 0;
        restart(view);
        pace();
    }

    /** The Surface for screen view, or null when it goes away (returns once nothing draws to it). */
    void surface(int view, Surface s) {
        if (s == surfaces[view]) return;
        surfaces[view] = s;
        restart(view);
    }

    /**
     * The Surface every screen is drawn into by the GPU (deinterlaced, evenly paced), or null.
     * While it is set, per-screen Surfaces aren't used.
     */
    void canvas(Surface s) {
        if (canvas != null) {
            for (int i = 1; i <= Engine.VIEWS; i++) {
                if (players[i] != null) players[i].release();
                players[i] = null;
                engine.view(i, null, false);
            }
            canvas.release();
            canvas = null;
        }
        if (s != null) {
            MultiviewCanvas c = new MultiviewCanvas(s);
            if (c.ok()) canvas = c; else c.release();
        }
        for (int i = 1; i <= Engine.VIEWS; i++) restart(i);
    }

    /** Where screen view's picture goes on the canvas, in fractions (0 size hides it). */
    void place(int view, float l, float t, float r, float b) {
        if (canvas != null) canvas.place(view, l, t, r, b);
    }

    /** Moves the sound to screen view (0 = the main player, -1 = no screen). */
    void audio(int view) {
        int was = audible;
        audible = view;
        if (was == view) return;
        for (int i : new int[]{was, view}) {
            if (i <= 0 || i >= players.length || players[i] == null) continue;
            engine.view(i, channels[i], i == view);
            players[i].setAudio(i == view);
        }
    }

    void setMuted(boolean m) {
        muted = m;
        for (Player p : players) if (p != null) p.setMuted(m);
    }

    /** Removes every screen. */
    void clear() {
        for (int i = 1; i <= Engine.VIEWS; i++) {
            channels[i] = null;
            engine.view(i, null, false);
            if (players[i] != null) players[i].halt();
        }
        for (int i = 1; i <= Engine.VIEWS; i++) {
            if (players[i] != null) players[i].release();
            players[i] = null;
            if (canvas != null) canvas.close(i);
        }
        audible = 0;
    }

    // Extra screens show at most 30 pictures a second, evenly (decoders that output every field
    // would otherwise send 60). With more than four, field-coded SD skips B-frames to keep up.
    private void pace() {
        int count = 0;
        for (int i = 1; i <= Engine.VIEWS; i++) if (channels[i] != null) count++;
        for (Player p : players) if (p != null) { p.setFrameInterval(33_000); p.setCrowded(count > 4); }
    }

    // A screen plays only while it has both a channel and a Surface. Every (re)start
    // replays the channel from its newest cached keyframe under a new serial.
    private void restart(int view) {
        Player old = players[view];
        players[view] = null;
        engine.view(view, null, false);
        if (old != null) old.release();
        Channel c = channels[view];
        MultiviewCanvas.Slot slot = null;
        Surface target;
        if (canvas != null) {
            if (c == null) { canvas.close(view); return; }
            slot = canvas.open(view);
            target = slot != null ? slot.surface : null;
        } else {
            target = surfaces[view];
        }
        if (c == null || target == null) return;
        boolean sound = audible == view;
        Player p = new Player(engine, target, new Player.Listener() {
            @Override public void onFirstFrame(int serial) { listener.onFirstFrame(view); }
            @Override public void onVideoSize(int width, int height) { }
            @Override public void onAspect(float displayAspect) { listener.onAspect(view, displayAspect); }
            @Override public void onPlaying(int serial, boolean withAudio) { }
        }, view, sound);
        p.setMuted(muted);
        p.setGl(slot);
        players[view] = p;
        p.expect(engine.view(view, c, sound), c.standard == 3 ? c.category != 2 : c.vtype != 0);
        pace();
    }
}
