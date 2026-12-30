// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import android.os.StatFs;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.util.Base64;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * X1 TV's DVR: where recordings go, what's scheduled, and the one recording that can run at a
 * time (one tuner: it records a program of whatever multiplex is tuned, so while it runs X1 TV
 * stays on that RF channel). ATSC 1.0 is saved as .ts; ATSC 3.0 as .mp4 (default) or .mkv.
 * Protected services are not recorded: they play in GTMedia Live TV.
 */
final class Dvr {
    private static final String TAG = "X1DVR";
    static final long PAD_BEFORE = 60, PAD_AFTER = 120;   // seconds

    interface Host {
        void onDvrChanged();
        /** A scheduled recording is due on a channel X1 TV isn't tuned to; tune it (or refuse). */
        boolean onDvrTune(Channel c);
    }

    private final Context context;
    private final SharedPreferences prefs;
    private final Host host;

    Dvr(Context c, SharedPreferences prefs, Host host) {
        context = c;
        this.prefs = prefs;
        this.host = host;
        loadSchedule();
    }

    // ------------------------------------------------------------ storage ----

    static final class Location {
        final File dir;
        final String id, label;
        final boolean removable;
        final long free, total;
        Location(File dir, String id, String label, boolean removable) {
            this.dir = dir; this.id = id; this.label = label; this.removable = removable;
            long f = 0, t = 0;
            try { StatFs s = new StatFs(dir.getPath()); f = s.getAvailableBytes(); t = s.getTotalBytes(); } catch (Exception ignored) { }
            free = f; total = t;
        }
    }

    /** Internal storage and every mounted removable volume (USB drive, SD card), app folders only. */
    List<Location> locations() {
        List<Location> out = new ArrayList<>();
        StorageManager sm = context.getSystemService(StorageManager.class);
        for (File base : context.getExternalFilesDirs(Environment.DIRECTORY_MOVIES)) {
            if (base == null) continue;   // a volume that's present but not mounted
            StorageVolume v = sm == null ? null : sm.getStorageVolume(base);
            if (v != null && !Environment.MEDIA_MOUNTED.equals(v.getState())) continue;
            boolean removable = v != null && v.isRemovable();
            String id = v == null || v.isPrimary() ? "internal" : String.valueOf(v.getUuid());
            String label = v == null || v.isPrimary() ? "X1 internal storage" : v.getDescription(context);
            File dir = new File(base, "Recordings");
            dir.mkdirs();
            out.add(new Location(dir, id, label, removable));
        }
        if (out.isEmpty()) {
            File dir = new File(context.getFilesDir(), "Recordings");
            dir.mkdirs();
            out.add(new Location(dir, "internal", "X1 internal storage", false));
        }
        return out;
    }

    String locationId() { return prefs.getString("dvrLocation", "internal"); }
    void setLocation(String id) { prefs.edit().putString("dvrLocation", id).apply(); }

    Location location() {
        List<Location> all = locations();
        for (Location l : all) if (l.id.equals(locationId())) return l;
        return all.get(0);   // the chosen drive is unplugged: internal storage
    }

    boolean mkv() { return "mkv".equals(prefs.getString("dvrFormat", "mp4")); }
    void setMkv(boolean on) { prefs.edit().putString("dvrFormat", on ? "mkv" : "mp4").apply(); }

    // ----------------------------------------------------------- schedule ----

    static final class Scheduled {
        String channel, title, description = "", image = "", label = "", id = "", genre = "", rating = "";
        long start, end;   // the show's times, seconds; padding is added when it runs
        JSONObject json() throws Exception {
            return new JSONObject().put("c", channel).put("t", title).put("d", description).put("i", image)
                    .put("l", label).put("b", start).put("e", end).put("p", id).put("g", genre).put("r", rating);
        }
        static Scheduled of(JSONObject j) {
            Scheduled s = new Scheduled();
            s.channel = j.optString("c"); s.title = j.optString("t"); s.description = j.optString("d");
            s.image = j.optString("i"); s.label = j.optString("l"); s.start = j.optLong("b"); s.end = j.optLong("e");
            s.id = j.optString("p"); s.genre = j.optString("g"); s.rating = j.optString("r");
            return s;
        }
    }

    private final List<Scheduled> schedule = new ArrayList<>();

    private void loadSchedule() {
        schedule.clear();
        try {
            JSONArray a = new JSONArray(prefs.getString("dvrSchedule", "[]"));
            for (int i = 0; i < a.length(); i++) schedule.add(Scheduled.of(a.getJSONObject(i)));
        } catch (Exception ignored) { }
    }

    private void saveSchedule() {
        JSONArray a = new JSONArray();
        try { for (Scheduled s : schedule) a.put(s.json()); } catch (Exception ignored) { }
        prefs.edit().putString("dvrSchedule", a.toString()).apply();
    }

    List<Scheduled> schedule() { return new ArrayList<>(schedule); }

    Scheduled scheduled(Channel c, Guide.Program p) {
        for (Scheduled s : schedule) if (s.channel.equals(c.key()) && s.start == p.start) return s;
        return null;
    }

    /** Schedules p, or cancels it if it was scheduled. Returns whether it's now scheduled. */
    boolean toggle(Channel c, Guide.Program p) {
        Scheduled old = scheduled(c, p);
        if (old != null) { schedule.remove(old); saveSchedule(); host.onDvrChanged(); return false; }
        Scheduled s = new Scheduled();
        s.channel = c.key();
        s.title = p.title;
        s.description = p.description;
        s.image = p.image;
        s.id = p.id;
        s.genre = p.genre;
        s.rating = p.rating;
        s.label = c.numberLabel() + " " + c.name;
        s.start = p.start;
        s.end = p.end;
        schedule.add(s);
        Collections.sort(schedule, (x, y) -> Long.compare(x.start, y.start));
        saveSchedule();
        host.onDvrChanged();
        return true;
    }

    void cancel(Scheduled s) {
        schedule.remove(s);
        saveSchedule();
        host.onDvrChanged();
    }

    /** Schedules that overlap s on a different RF channel (one tuner). */
    List<Scheduled> conflicts(Scheduled s, List<Channel> channels) {
        List<Scheduled> out = new ArrayList<>();
        Channel a = byKey(channels, s.channel);
        for (Scheduled o : schedule) {
            if (o == s || o.end + PAD_AFTER <= s.start - PAD_BEFORE || o.start - PAD_BEFORE >= s.end + PAD_AFTER) continue;
            Channel b = byKey(channels, o.channel);
            if (a == null || b == null || !Engine.sameMultiplex(a, b)) out.add(o);
        }
        return out;
    }

    static Channel byKey(List<Channel> channels, String key) {
        for (Channel c : channels) if (c.key().equals(key)) return c;
        return null;
    }

    /** Called every few seconds: starts what's due, stops what's done. */
    void tick(Engine engine, List<Channel> channels) {
        long now = System.currentTimeMillis() / 1000;
        Session s = session;
        if (s != null && s.until > 0 && now >= s.until) stop("Finished");
        if (session != null) return;
        for (Scheduled x : new ArrayList<>(schedule)) {
            if (now >= x.end + PAD_AFTER) { schedule.remove(x); saveSchedule(); continue; }
            if (now < x.start - PAD_BEFORE) continue;
            Channel c = byKey(channels, x.channel);
            schedule.remove(x);
            saveSchedule();
            if (c != null && c.isProtected) { Log.w(TAG, "not recording protected " + x.title); continue; }
            if (c == null || engine == null || !host.onDvrTune(c)) { Log.w(TAG, "couldn't start " + x.title); continue; }
            start(engine, c, x.title, x.description, x.image, x.start, x.end + PAD_AFTER, x.id, x.genre, x.rating);
            break;
        }
    }

    // ---------------------------------------------------------- recording ----

    final class Session {
        final Channel channel;
        final String title;
        final File file, meta;
        final long startedAt;
        volatile long until;   // seconds; 0 = until stopped
        final JSONObject info;
        volatile DvrWriters.Writer writer;
        volatile String error;
        volatile long dropped;
        private final Thread thread;
        private final Engine engine;
        private volatile boolean running = true;

        Session(Engine engine, Channel c, String title, String description, String image, long showStart, long until) throws Exception {
            this.engine = engine;
            channel = c;
            this.title = title;
            this.until = until;
            startedAt = System.currentTimeMillis();
            String ext = c.standard == 1 ? "ts" : mkv() ? "mkv" : "mp4";
            Location where = location();
            String stamp = new SimpleDateFormat("yyyy-MM-dd HHmm", Locale.US).format(new Date(startedAt));
            String base = safe(title) + " - " + c.numberLabel() + " " + safe(c.name) + " - " + stamp;
            file = unique(where.dir, base, ext);
            meta = new File(where.dir, file.getName().replaceAll("\\.[a-z0-9]+$", "") + ".json");
            info = new JSONObject().put("title", title).put("description", description).put("image", image)
                    .put("channel", c.numberLabel()).put("name", c.name).put("rf", c.rf).put("standard", c.standard)
                    .put("service", c.number).put("key", c.key())
                    .put("format", ext).put("file", file.getName()).put("start", startedAt).put("showStart", showStart * 1000)
                    .put("location", where.label).put("complete", false);
            writer = ext.equals("ts") ? new DvrWriters.Ts(file) : ext.equals("mkv") ? new DvrWriters.Mkv(file) : new DvrWriters.Mp4(file);
            saveMeta();
            engine.record(c);
            thread = new Thread(this::loop, "x1-dvr");
            thread.start();
        }

        private void loop() {
            ByteBuffer buf = ByteBuffer.allocateDirect(4 << 20);
            byte[] bytes = new byte[4 << 20];
            long[] m = new long[3];
            long lastSave = System.currentTimeMillis();
            try {
                while (running) {
                    long asked = SystemClock.uptimeMillis();
                    int n = engine.recordRead(buf, m, 200);
                    dropped = m[2];
                    if (n < 0) { buf = ByteBuffer.allocateDirect(-n + 65536); bytes = new byte[-n + 65536]; continue; }
                    if (n == 0) {   // the engine returns at once when it isn't recording: never spin on its lock
                        if (SystemClock.uptimeMillis() - asked < 50) Thread.sleep(100);
                        continue;
                    }
                    buf.position(0);
                    buf.get(bytes, 0, n);
                    buf.clear();
                    writer.unit((int) m[0], bytes, n);
                    if (System.currentTimeMillis() - lastSave > 30_000) { lastSave = System.currentTimeMillis(); saveMeta(); }
                }
                // What the engine still holds.
                for (int n; (n = engine.recordRead(buf, m, 0)) > 0; ) {
                    buf.position(0);
                    buf.get(bytes, 0, n);
                    buf.clear();
                    writer.unit((int) m[0], bytes, n);
                }
            } catch (Exception e) {
                error = e.getMessage();
                Log.w(TAG, "recording stopped", e);
            } finally {
                try { writer.finish(); } catch (IOException e) { Log.w(TAG, "finish", e); }
            }
        }

        void saveMeta() {
            try {
                DvrWriters.Writer w = writer;
                info.put("size", w.bytes()).put("seconds", w.seconds()).put("skipped", w.skipped()).put("dropped", dropped)
                        .put("end", System.currentTimeMillis());
                if (error != null) info.put("error", error);
                File tmp = new File(meta.getPath() + ".tmp");
                try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(info.toString(1).getBytes(StandardCharsets.UTF_8)); }
                if (!tmp.renameTo(meta)) Files.write(meta.toPath(), info.toString(1).getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) { Log.w(TAG, "metadata", e); }
        }

        void end() {
            engine.stopRecording();
            running = false;
            try { thread.join(10_000); } catch (InterruptedException ignored) { }
            try { info.put("complete", true); } catch (Exception ignored) { }
            saveMeta();
        }
    }

    private volatile Session session;

    Session current() { return session; }
    boolean recording() { return session != null; }

    /** Starts recording c now; until (seconds) 0 records until stopped. */
    String start(Engine engine, Channel c, String title, String description, String image, long showStart, long until,
                 String programId, String genre, String rating) {
        if (session != null) return "Already recording " + session.title;
        if (c.isProtected) return "Protected channels can't be recorded.";
        try {
            Session s = new Session(engine, c, title, description, image, showStart, until);
            s.info.put("programId", programId == null ? "" : programId).put("genre", genre == null ? "" : genre)
                    .put("rating", rating == null ? "" : rating);
            s.saveMeta();
            session = s;
            if (image != null && !image.isEmpty()) {   // the gallery's poster, kept beside the recording
                File poster = RecordingsView.posterFile(s.file);
                new Thread(() -> RecordingsView.savePoster(context, image, poster), "x1-dvr-poster").start();
            }
            Log.i(TAG, "recording " + c.numberLabel() + " · " + title + " → " + session.file);
            host.onDvrChanged();
            return null;
        } catch (Exception e) {
            Log.w(TAG, "start", e);
            return "Couldn't start the recording: " + e.getMessage();
        }
    }

    void stop(String why) {
        Session s = session;
        if (s == null) return;
        session = null;
        s.end();
        Log.i(TAG, (why == null ? "stopped" : why) + " · " + s.file.getName() + " · " + s.writer.bytes() + " B");
        host.onDvrChanged();
    }

    // ---------------------------------------------------------- recordings ----

    static final class Recording {
        final File file, meta;
        final JSONObject info;
        Recording(File file, File meta, JSONObject info) { this.file = file; this.meta = meta; this.info = info; }
        String title() { return info.optString("title", file.getName()); }
        long start() { return info.optLong("start"); }
        boolean fromProtected() { return info.optBoolean("protected"); }
    }

    /** Every recording on every location, newest first. */
    List<Recording> recordings() {
        List<Recording> out = new ArrayList<>();
        for (Location l : locations()) {
            File[] files = l.dir.listFiles((d, name) -> name.endsWith(".json"));
            if (files == null) continue;
            for (File m : files) {
                try {
                    JSONObject j = new JSONObject(new String(Files.readAllBytes(m.toPath()), StandardCharsets.UTF_8));
                    File f = new File(l.dir, j.optString("file"));
                    if (f.isFile()) out.add(new Recording(f, m, j));
                } catch (Exception ignored) { }
            }
        }
        Collections.sort(out, (a, b) -> Long.compare(b.start(), a.start()));
        return out;
    }

    void delete(Recording r) {
        Session s = session;
        if (s != null && s.file.equals(r.file)) stop("Deleted");
        if (!r.file.delete()) Log.w(TAG, "couldn't delete " + r.file);
        if (!r.meta.delete()) Log.w(TAG, "couldn't delete " + r.meta);
        File poster = RecordingsView.posterFile(r.file);
        if (poster.isFile() && !poster.delete()) Log.w(TAG, "couldn't delete " + poster);
        host.onDvrChanged();
    }

    static String safe(String s) {
        String t = s == null ? "" : s.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").replaceAll("\\s+", " ").trim();
        if (t.isEmpty()) t = "Recording";
        return t.length() > 60 ? t.substring(0, 60).trim() : t;
    }

    private static File unique(File dir, String base, String ext) {
        File f = new File(dir, base + "." + ext);
        for (int i = 2; f.exists(); i++) f = new File(dir, base + " (" + i + ")." + ext);
        return f;
    }

    static String size(long bytes) {
        if (bytes >= 1L << 30) return String.format(Locale.US, "%.1f GB", bytes / (double) (1L << 30));
        if (bytes >= 1L << 20) return String.format(Locale.US, "%.0f MB", bytes / (double) (1L << 20));
        return Math.max(0, bytes / 1024) + " KB";
    }
}
