// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.content.Context;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/** One virtual channel found by a scan. Stored offline in channels.json. */
final class Channel implements Comparable<Channel> {
    // ATSC 3.0 delivery flags from the service's SLS (engine route.h A3_*).
    static final int SLS_SEEN = 1, BROADCAST = 2, INTERNET = 4, APP = 8, PROTECTED = 16;

    int rf, hz, standard, tsid = -1, number, major, minor, vpid, vtype, apid, atype, category, delivery;
    int[] plps = new int[0];
    boolean isProtected;
    String name = "";

    String numberLabel() { return minor > 0 ? major + "." + minor : String.valueOf(major); }

    /** Digits typed on a remote: "291" for 29.1. */
    String digits() { return numberLabel().replace(".", ""); }

    /** Only services that the local, clear player can open. */
    boolean playable() {
        if (isProtected) return false;
        if (standard == 1) return vtype != 0;
        // ATSC 3.0: linear TV or audio carried over the air. Unknown delivery (SLS not seen during
        // the scan) is tried; the engine finds out.
        return (category == 1 || category == 2) && ((delivery & BROADCAST) != 0 || (delivery & SLS_SEEN) == 0);
    }

    void setDelivery(int flags, boolean sltProtected) {
        delivery = flags;
        isProtected = sltProtected || (standard == 3 && (flags & PROTECTED) != 0);
    }

    boolean hasWatchTarget() {
        return validTarget() && isProtected && (category == 1 || category == 2) && !internetOnly();
    }

    boolean broadband() {
        return validTarget() && !isProtected && category == 1 && internetOnly() && (delivery & INTERNET) != 0;
    }

    boolean broadcasterApp() { return validTarget() && (category == 3 || interactive()); }

    private boolean validTarget() {
        return standard == 3 && rf >= 2 && rf <= 36 && tsid >= 0 && tsid <= 65535 && number > 0 && number <= 65535;
    }

    // GTMedia 2.35a US frequency table starts at RF 2 (row 1). The other
    // fields are the SLT BSID and serviceId, never the virtual channel.
    String watchTriplet() {
        if (!hasWatchTarget() && !broadcasterApp()) throw new IllegalStateException("No broadcast Watch target");
        return (rf - 1) + "T" + tsid + "T" + number;
    }

    boolean hasVideo() { return standard == 3 ? category != 2 : vtype != 0; }

    /** Streams only over the internet (DASH from a server, or an app service). */
    boolean internetOnly() {
        return standard == 3 && (delivery & BROADCAST) == 0
                && ((delivery & (INTERNET | APP)) != 0 || category == 3);
    }

    /** Has a broadcaster interactive (HTML5) app that needs the internet. */
    boolean interactive() { return standard == 3 && (delivery & APP) != 0; }

    String standardLabel() { return standard == 3 ? "ATSC 3.0" : "ATSC 1.0"; }

    String videoLabel() {
        switch (vtype) {
            case 0x01: return "MPEG-1";
            case 0x02: return "MPEG-2";
            case 0x10: return "MPEG-4 Part 2";
            case 0x1b: return "H.264";
            case 0x24: return "HEVC";
            case 0xea: return "VC-1";
            case 0x42: return "AVS";
            case 0xd2: return "AVS2";
            default:
                // Stream types resolved from descriptors (engine codecs.h): 0x100 | codec.
                if ((vtype & 0x100) != 0) return codecLabel(vtype & 0xff);
                return standard == 3 && hasVideo() ? "HEVC" : "";
        }
    }

    /** Engine codec numbers (engine.h) as labels. */
    static String codecLabel(int codec) {
        switch (codec) {
            case 1: return "MPEG-2";
            case 2: return "H.264";
            case 3: return "HEVC";
            case 4: return "AC-3";
            case 5: return "E-AC-3";
            case 6: return "AC-4";
            case 7: return "AAC";
            case 8: return "MPEG audio";
            case 9: return "MPEG-4 Part 2";
            case 10: return "AV1";
            case 11: return "VP9";
            case 12: return "VC-1";
            case 13: return "AVS";
            case 14: return "AVS2";
            case 15: return "DTS";
            case 16: return "Opus";
            case 17: return "FLAC";
            case 18: return "ALAC";
            case 19: return "MPEG-H";
            default: return "";
        }
    }

    String audioLabel() {
        switch (atype) {
            case 0x81: return "AC-3";
            case 0x87: return "E-AC-3";
            case 0x0f: return "AAC";
            case 0x11: return "AAC (LATM)";
            case 0x03: return "MPEG-1 audio";
            case 0x04: return "MPEG-2 audio";
            default:
                if ((atype & 0x100) != 0) return codecLabel(atype & 0xff);
                return standard == 3 ? "AC-4" : "";
        }
    }

    String key() { return rf + "/" + standard + "/" + number; }

    @Override public int compareTo(Channel o) {
        if (major != o.major) return Integer.compare(major, o.major);
        if (minor != o.minor) return Integer.compare(minor, o.minor);
        return Integer.compare(standard, o.standard);
    }

    JSONObject toJson() throws Exception {
        JSONObject j = new JSONObject();
        j.put("rf", rf).put("hz", hz).put("standard", standard).put("tsid", tsid).put("number", number)
                .put("major", major).put("minor", minor).put("vpid", vpid).put("vtype", vtype).put("apid", apid)
                .put("atype", atype).put("category", category).put("protected", isProtected).put("name", name)
                .put("delivery", delivery);
        JSONArray p = new JSONArray();
        for (int id : plps) p.put(id);
        j.put("plps", p);
        return j;
    }

    static Channel fromJson(JSONObject j) {
        Channel c = new Channel();
        c.rf = j.optInt("rf"); c.hz = j.optInt("hz"); c.standard = j.optInt("standard"); c.tsid = j.optInt("tsid", -1);
        c.number = j.optInt("number"); c.major = j.optInt("major"); c.minor = j.optInt("minor");
        c.vpid = j.optInt("vpid"); c.vtype = j.optInt("vtype"); c.apid = j.optInt("apid"); c.atype = j.optInt("atype");
        c.category = j.optInt("category"); c.name = j.optString("name");
        c.setDelivery(j.optInt("delivery"), j.optBoolean("protected"));
        JSONArray p = j.optJSONArray("plps");
        c.plps = new int[p == null ? 0 : p.length()];
        for (int i = 0; i < c.plps.length; i++) c.plps[i] = p.optInt(i);
        return c;
    }

    // US RF channel centers.
    /** Highest RF Manual tune offers; the automatic scan stops at 36. */
    static final int MAX_RF = 51;

    static int hzFor(int rf) {
        if (rf >= 2 && rf <= 4) return (57 + 6 * (rf - 2)) * 1000000;
        if (rf >= 5 && rf <= 6) return (79 + 6 * (rf - 5)) * 1000000;
        if (rf >= 7 && rf <= 13) return (177 + 6 * (rf - 7)) * 1000000;
        if (rf >= 14 && rf <= 36) return (473 + 6 * (rf - 14)) * 1000000;
        // RF 37-51: no longer assigned to US TV, but the tuner reaches them (to 806 MHz). Manual tune only.
        if (rf >= 37 && rf <= MAX_RF) return (473 + 6 * (rf - 14)) * 1000000;
        return 0;
    }

    /** Parses one RF result from Engine.scan(). */
    static List<Channel> fromScan(int rf, String json) {
        List<Channel> out = new ArrayList<>();
        try {
            JSONObject j = new JSONObject(json);
            int standard = j.getInt("standard");
            if (standard == 0) return out;
            JSONArray plps = j.optJSONArray("plps");
            JSONArray services = j.getJSONArray("services");
            for (int i = 0; i < services.length(); i++) {
                JSONObject s = services.getJSONObject(i);
                Channel c = new Channel();
                c.rf = rf; c.hz = hzFor(rf); c.standard = standard; c.tsid = j.optInt("id", -1);
                c.number = s.getInt("number"); c.major = s.optInt("major"); c.minor = s.optInt("minor");
                c.vpid = s.optInt("vpid"); c.vtype = s.optInt("vtype"); c.apid = s.optInt("apid");
                c.atype = s.optInt("atype"); c.category = s.optInt("type");
                c.name = s.optString("name").trim();
                c.setDelivery(s.optInt("delivery"), s.optInt("protected") != 0);
                if (plps != null) {
                    c.plps = new int[plps.length()];
                    for (int k = 0; k < c.plps.length; k++) c.plps[k] = plps.optInt(k);
                }
                boolean hidden = s.optInt("hidden") != 0;
                // ATSC 1.0: TV (2) and radio (3) services. ATSC 3.0: linear TV (1), audio (2) and
                // app-based (3) services; the ESG (4) and EAS (5) services are not channels.
                boolean watchable = standard == 1 ? (c.category == 0 || c.category == 2 || c.category == 3)
                        && (c.vtype != 0 || c.atype != 0) : (c.category >= 1 && c.category <= 3);
                if (c.major == 0) { c.major = rf; c.minor = c.number; }
                if (!hidden && watchable) out.add(c);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static List<Channel> load(Context context) {
        List<Channel> out = new ArrayList<>();
        try {
            File f = new File(context.getFilesDir(), "channels.json");
            if (!f.exists()) return out;
            JSONArray a = new JSONArray(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            for (int i = 0; i < a.length(); i++) out.add(fromJson(a.getJSONObject(i)));
            Collections.sort(out);
        } catch (Exception ignored) {
        }
        return out;
    }

    static void save(Context context, List<Channel> channels) {
        try {
            JSONArray a = new JSONArray();
            for (Channel c : channels) a.put(c.toJson());
            File tmp = new File(context.getFilesDir(), "channels.json.tmp");
            try (FileOutputStream o = new FileOutputStream(tmp)) {
                o.write(a.toString().getBytes(StandardCharsets.UTF_8));
                o.getFD().sync();
            }
            if (!tmp.renameTo(new File(context.getFilesDir(), "channels.json"))) tmp.delete();
        } catch (Exception ignored) {
        }
    }

    @Override public String toString() {
        return String.format(Locale.US, "%s %s (RF %d)", numberLabel(), name, rf);
    }
}
