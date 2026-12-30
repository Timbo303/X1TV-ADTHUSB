// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

/**
 * Keeps X1 TV's LAN server (DLNA and the recordings network drive) running when X1 TV isn't on
 * screen, from boot on. Settings › Home network turns it off. The tuner is opened only while a
 * LAN client streams live TV (TunerHub).
 */
public final class LanService extends Service {
    private static final String CHANNEL = "lan";
    private static LanServer server;

    static boolean enabled(Context c) { return c.getSharedPreferences("tv", MODE_PRIVATE).getBoolean("lan", true); }

    /** Starts or stops the service to match the setting. */
    static void sync(Context c) {
        Intent i = new Intent(c, LanService.class);
        if (enabled(c)) {
            try { c.startForegroundService(i); } catch (Exception e) { Log.w("X1Lan", "start", e); }
        } else c.stopService(i);
    }

    @Override public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Home network", NotificationManager.IMPORTANCE_MIN));
        Notification n = new Notification.Builder(this, CHANNEL)
                .setContentTitle("X1 TV on your home network")
                .setContentText("DLNA and the recordings network drive")
                .setSmallIcon(getApplicationInfo().icon)
                .setOngoing(true)
                .build();
        startForeground(1, n);
        Internet.INSTANCE.enabled = getSharedPreferences("tv", MODE_PRIVATE).getBoolean("internet", true);
        synchronized (LanService.class) {
            if (server == null) server = new LanServer(this);
            server.start();
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) { return START_STICKY; }

    @Override public void onDestroy() {
        synchronized (LanService.class) {
            if (server != null) server.stop();
            server = null;
        }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    /** From boot: start the server if it's turned on. */
    public static final class Boot extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent intent) {
            if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) sync(c);
        }
    }
}
