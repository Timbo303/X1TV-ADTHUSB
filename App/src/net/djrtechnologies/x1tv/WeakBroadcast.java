// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * An ATSC 3.0 broadcast the scan could see but not list: its bootstrap was detected
 * (and perhaps its L1 signaling decoded), but no services came through. Kept offline
 * in weak.json from the last scan so the antenna can be aimed and the RF checked again.
 */
final class WeakBroadcast {
    int rf;
    boolean l1;                       // L1-Basic decoded too, not just the bootstrap
    double snr = Double.NaN, rssi = Double.NaN;

    /** Reads the "a3" part of one Engine.scan() result; null unless ATSC 3.0 was seen and nothing listed. */
    static WeakBroadcast fromScan(int rf, String json, int listed) {
        try {
            JSONObject j = new JSONObject(json);
            JSONObject a3 = j.optJSONObject("a3");
            int standard = j.optInt("standard");
            if (a3 == null || listed > 0 || standard == 1) return null;
            if (a3.optInt("bootstrap") == 0 && a3.optInt("l1") == 0) return null;
            WeakBroadcast w = new WeakBroadcast();
            w.rf = rf;
            w.l1 = a3.optInt("l1") != 0;
            w.snr = a3.optDouble("snr", Double.NaN);
            w.rssi = a3.optDouble("rssi", Double.NaN);
            return w;
        } catch (Exception e) {
            return null;
        }
    }

    /** "Bootstrap only" or "Signaling, no services". */
    String stage() { return l1 ? "Signaling, no services" : "Bootstrap only"; }

    /** "SNR 4.2 dB", or the signal strength when the demodulator never synced. */
    String level() {
        if (!Double.isNaN(snr)) return String.format(Locale.US, "SNR %.1f dB", snr);
        if (!Double.isNaN(rssi)) return String.format(Locale.US, "SNR too low to measure  ·  %.0f dBm", rssi);
        return "SNR too low to measure";
    }

    JSONObject toJson() throws Exception {
        JSONObject o = new JSONObject().put("rf", rf).put("l1", l1);
        if (!Double.isNaN(snr)) o.put("snr", snr);
        if (!Double.isNaN(rssi)) o.put("rssi", rssi);
        return o;
    }

    static List<WeakBroadcast> load(Context context) {
        List<WeakBroadcast> out = new ArrayList<>();
        try {
            File f = new File(context.getFilesDir(), "weak.json");
            if (!f.exists()) return out;
            JSONArray a = new JSONArray(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                WeakBroadcast w = new WeakBroadcast();
                w.rf = o.getInt("rf");
                w.l1 = o.optBoolean("l1");
                w.snr = o.optDouble("snr", Double.NaN);
                w.rssi = o.optDouble("rssi", Double.NaN);
                out.add(w);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static void save(Context context, List<WeakBroadcast> list) {
        try {
            JSONArray a = new JSONArray();
            for (WeakBroadcast w : list) a.put(w.toJson());
            File tmp = new File(context.getFilesDir(), "weak.json.tmp");
            try (FileOutputStream o = new FileOutputStream(tmp)) {
                o.write(a.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(new File(context.getFilesDir(), "weak.json"))) tmp.delete();
        } catch (Exception ignored) {
        }
    }
}
