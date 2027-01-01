// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntSupplier;

/**
 * The X1's one tuner, shared by X1 TV on screen and the LAN server (DLNA).
 *
 * X1 TV on screen always comes first: it adopts an open tuner instead of reopening USB, and while
 * it shows live TV the LAN can stream only the channels on the same RF. When it leaves the screen
 * with LAN streams running, it hands the tuner back here instead of closing it. With nothing on
 * screen the LAN can stream any channel, while all running LAN streams share one RF. The server
 * opens the tuner only when a client asks for a stream, and closes it 15 s after the last one ends.
 * Protected channels are never streamed to the LAN.
 */
final class TunerHub {
    private static final String TAG = "X1Hub";
    static final int VENDOR = 0x048d, PRODUCT = 0xa40a;
    private static final long IDLE_CLOSE_MS = 15000;

    private static Engine engine;
    private static UsbDeviceConnection connection;
    private static boolean app;                 // X1 TV on screen holds the tuner
    private static IntSupplier appRf;           // what it has tuned: RF, or 0 (scan, signal pages, none)
    private static final Channel[] leases = new Channel[Engine.TAPS];   // tap 0 stays the DVR's
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final Runnable idleClose = TunerHub::closeIfIdle;
    private static int readers;                 // LAN threads inside Engine.tapRead

    private TunerHub() { }

    // ---------------------------------------------------------------- X1 TV on screen ----

    /** The tuner the LAN server holds open, now X1 TV's; null when none is open. */
    static synchronized Engine adopt(IntSupplier rf) {
        appRf = rf;
        if (engine == null) return null;
        main.removeCallbacks(idleClose);
        app = true;
        Log.i(TAG, "X1 TV adopts the open tuner");
        return engine;
    }

    static synchronized UsbDeviceConnection connection() { return connection; }

    /** X1 TV opened the tuner itself. */
    static synchronized void opened(Engine e, UsbDeviceConnection c, IntSupplier rf) {
        engine = e;
        connection = c;
        appRf = rf;
        app = true;
        main.removeCallbacks(idleClose);
    }

    /**
     * X1 TV leaves the screen (or loses the tuner). Returns true when it should close the tuner
     * itself; false when LAN streams keep it, re-tuned to their RF.
     */
    static synchronized boolean appReleasing(boolean force) {
        app = false;
        appRf = null;
        if (engine == null) return true;
        Channel keep = force ? null : anyLease();
        if (keep == null) {
            endLeases();
            engine = null;
            connection = null;
            return true;
        }
        Log.i(TAG, "X1 TV hands the tuner to " + count() + " LAN stream(s) on RF " + keep.rf);
        Engine e = engine;
        e.harvest(keep);                        // its multiplex, no picture or sound
        for (int i = 1; i < leases.length; i++) if (leases[i] != null) e.tap(i, leases[i]);
        return false;
    }

    // ------------------------------------------------------------------- LAN streams ----

    /** Whether a LAN client may stream c now. */
    static synchronized boolean allowed(Channel c) { return rfFor(c) && streamable(c); }

    static boolean streamable(Channel c) {
        return c.playable() && !c.broadband() && !c.isProtected && !c.hasWatchTarget();
    }

    /** The channels a LAN client can stream right now (the DLNA lineup). */
    static synchronized List<Channel> available(List<Channel> all) {
        List<Channel> out = new ArrayList<>();
        for (Channel c : all) if (streamable(c) && rfFor(c)) out.add(c);
        return out;
    }

    /** Whether X1 TV on screen is using the tuner (the LAN gets only its RF). */
    static synchronized boolean appOnScreen() { return app; }

    private static boolean rfFor(Channel c) {
        if (app) {
            int rf = appRf != null ? appRf.getAsInt() : 0;
            return rf > 0 && rf == c.rf;
        }
        Channel lease = anyLease();
        return lease == null || lease.rf == c.rf;
    }

    /** Starts a LAN tap of c. Returns the tap, or -1 when the tuner can't serve it now. */
    static synchronized int lease(Context ctx, Channel c) {
        if (!streamable(c) || !rfFor(c)) return -1;
        int tap = -1;
        for (int i = 1; i < leases.length && tap < 0; i++) if (leases[i] == null) tap = i;
        if (tap < 0) return -1;
        main.removeCallbacks(idleClose);
        if (engine == null && !open(ctx)) return -1;
        if (!app && anyLease() == null) engine.harvest(c);
        leases[tap] = c;
        engine.tap(tap, c);
        Log.i(TAG, "LAN tap " + tap + ": " + c.numberLabel() + " " + c.name + " (RF " + c.rf + ")");
        return tap;
    }

    /**
     * Reads the next unit of a LAN tap: Engine.tapRead's result, or 0 when the tap was ended (the
     * reader stops). Nobody closes the tuner while a read is in progress.
     */
    static int read(int tap, Channel c, java.nio.ByteBuffer buffer, long[] meta, int timeoutMs) {
        Engine e;
        synchronized (TunerHub.class) {
            if (engine == null || leases[tap] != c) return 0;
            e = engine;
            readers++;
        }
        try {
            return e.tapRead(tap, buffer, meta, timeoutMs);
        } finally {
            synchronized (TunerHub.class) { readers--; TunerHub.class.notifyAll(); }
        }
    }

    static synchronized boolean live(int tap, Channel c) { return engine != null && leases[tap] == c; }

    /** Ends every LAN tap and waits (up to 2 s) for their readers to leave the engine. Under the lock. */
    private static void endLeases() {
        for (int i = 1; i < leases.length; i++) {
            if (leases[i] != null && engine != null) engine.tap(i, null);   // wakes its reader
            leases[i] = null;
        }
        long until = System.currentTimeMillis() + 2000;
        while (readers > 0 && System.currentTimeMillis() < until) {
            try { TunerHub.class.wait(100); } catch (InterruptedException e) { break; }
        }
    }

    /** The tuner went away (USB detached): forget it without closing it twice. */
    static synchronized void lost() {
        endLeases();
        engine = null;
        connection = null;
        app = false;
    }

    static synchronized void unlease(int tap) {
        if (tap <= 0 || tap >= leases.length || leases[tap] == null) return;
        leases[tap] = null;
        if (engine != null) engine.tap(tap, null);
        if (!app && anyLease() == null) main.postDelayed(idleClose, IDLE_CLOSE_MS);
    }

    private static Channel anyLease() {
        for (int i = 1; i < leases.length; i++) if (leases[i] != null) return leases[i];
        return null;
    }

    private static int count() {
        int n = 0;
        for (int i = 1; i < leases.length; i++) if (leases[i] != null) n++;
        return n;
    }

    private static boolean open(Context ctx) {
        UsbManager usb = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        UsbDevice device = null;
        for (UsbDevice d : usb.getDeviceList().values())
            if (d.getVendorId() == VENDOR && d.getProductId() == PRODUCT) device = d;
        if (device == null || !usb.hasPermission(device)) {
            Log.w(TAG, device == null ? "no tuner on USB" : "no USB permission: open X1 TV once to allow the tuner");
            return false;
        }
        String[] error = new String[1];
        for (int attempt = 0; attempt < 3; attempt++) {
            UsbDeviceConnection c = usb.openDevice(device);
            if (c == null) return false;
            com.adth.driver.endeavoursl3000.Endeavour.attachUsb(device, c);
            Engine e = Engine.open(c.getFileDescriptor(), error);
            if (e != null) {
                engine = e;
                connection = c;
                Log.i(TAG, "LAN server opened the tuner");
                return true;
            }
            c.close();
            try { Thread.sleep(300); } catch (InterruptedException ignored) { return false; }
        }
        Log.w(TAG, "tuner busy: " + error[0]);
        return false;
    }

    private static void closeIfIdle() {
        Engine e;
        UsbDeviceConnection c;
        synchronized (TunerHub.class) {
            if (app || engine == null || anyLease() != null) return;
            e = engine;
            c = connection;
            engine = null;
            connection = null;
        }
        Log.i(TAG, "LAN server closed the idle tuner");
        new Thread(() -> { e.close(); c.close(); }, "x1-hub-close").start();
    }
}
