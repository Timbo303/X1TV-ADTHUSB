// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.wifi.WifiManager;
import android.util.Base64;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * X1 TV on the home network:
 *  - a DLNA/UPnP MediaServer (SSDP discovery, ContentDirectory) with "Live TV" (the channels the
 *    tuner can serve right now, see TunerHub) and "Recordings";
 *  - live channels as broadcast: ATSC 1.0 as the program's MPEG transport stream (every stream its
 *    PMT lists: all audio tracks and the captions in the video), ATSC 3.0 as fragmented MP4 built
 *    from the broadcast's own DASH segments;
 *  - recordings with byte-range seeking;
 *  - a WebDAV share of the recordings laid out for Plex (TV Shows/Show/Season NN/Show - SNNENN.ext,
 *    the broadcast's own art as poster.jpg), where deleting a file deletes the recording.
 * Protected channels and recordings are never offered. Artwork follows the Internet setting.
 */
final class LanServer {
    private static final String TAG = "X1Lan";
    static final int PORT = 8200;
    private static final String SSDP_ADDR = "239.255.255.250";
    private static final String DEVICE = "urn:schemas-upnp-org:device:MediaServer:1";
    private static final String CDS = "urn:schemas-upnp-org:service:ContentDirectory:1";
    private static final String CMS = "urn:schemas-upnp-org:service:ConnectionManager:1";
    private static final String DLNA_FLAGS = "DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000";

    /** Set by X1 TV on screen: a recording was deleted over the LAN. */
    static volatile Runnable recordingsChanged;

    private final Context context;
    private final SharedPreferences prefs;
    private final Dvr dvr;
    private final String uuid;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile boolean running;
    private ServerSocket server;
    private MulticastSocket ssdp;
    private WifiManager.MulticastLock lock;

    LanServer(Context c) {
        context = c.getApplicationContext();
        prefs = context.getSharedPreferences("tv", Context.MODE_PRIVATE);
        String id = prefs.getString("lan_uuid", null);
        if (id == null) { id = UUID.randomUUID().toString(); prefs.edit().putString("lan_uuid", id).apply(); }
        uuid = id;
        dvr = new Dvr(context, prefs, new Dvr.Host() {
            @Override public void onDvrChanged() { Runnable r = recordingsChanged; if (r != null) r.run(); }
            @Override public boolean onDvrTune(Channel ch) { return false; }
        });
    }

    synchronized void start() {
        if (running) return;
        running = true;
        try {
            WifiManager wifi = context.getSystemService(WifiManager.class);
            if (wifi != null) { lock = wifi.createMulticastLock("x1tv-ssdp"); lock.setReferenceCounted(false); lock.acquire(); }
        } catch (SecurityException ignored) { }
        Thread http = new Thread(this::serve, "x1-lan-http");
        http.setDaemon(true);
        http.start();
        Thread discovery = new Thread(this::discovery, "x1-lan-ssdp");
        discovery.setDaemon(true);
        discovery.start();
    }

    synchronized void stop() {
        if (!running) return;
        running = false;
        try { notifyAll("ssdp:byebye"); } catch (Exception ignored) { }
        try { if (server != null) server.close(); } catch (IOException ignored) { }
        if (ssdp != null) ssdp.close();
        if (lock != null && lock.isHeld()) lock.release();
        pool.shutdownNow();
    }

    // --------------------------------------------------------------------------- HTTP ----

    private void serve() {
        try (ServerSocket s = new ServerSocket()) {
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(PORT));
            server = s;
            Log.i(TAG, "serving on " + address() + ":" + PORT);
            while (running) {
                Socket c = s.accept();
                pool.execute(() -> handle(c));
            }
        } catch (IOException e) {
            if (running) Log.w(TAG, "server stopped", e);
        }
    }

    private static final class Req {
        String method, path;
        final Map<String, String> h = new HashMap<>();
        byte[] body = new byte[0];
        String header(String name) { String v = h.get(name.toLowerCase(Locale.US)); return v == null ? "" : v; }
    }

    private void handle(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(30000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 64 * 1024);
            Req r = read(in);
            if (r == null) return;
            route(r, s, out);
            out.flush();
        } catch (IOException ignored) {
            // the client went away
        } catch (Exception e) {
            Log.w(TAG, "request", e);
        }
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int c; (c = in.read()) != -1; ) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 8192) throw new IOException("line too long");
        }
        return b.toString("ISO-8859-1");
    }

    private static Req read(InputStream in) throws IOException {
        String first = line(in);
        String[] p = first.split(" ");
        if (p.length < 2) return null;
        Req r = new Req();
        r.method = p[0].toUpperCase(Locale.US);
        String target = p[1];
        int q = target.indexOf('?');
        if (q >= 0) target = target.substring(0, q);
        if (target.startsWith("http://")) { int slash = target.indexOf('/', 7); target = slash < 0 ? "/" : target.substring(slash); }
        r.path = URLDecoder.decode(target.replace("+", "%2B"), "UTF-8");
        for (String l; !(l = line(in)).isEmpty(); ) {
            int c = l.indexOf(':');
            if (c > 0) r.h.put(l.substring(0, c).trim().toLowerCase(Locale.US), l.substring(c + 1).trim());
            if (r.h.size() > 100) throw new IOException("too many headers");
        }
        int n = 0;
        try { n = Integer.parseInt(r.header("content-length")); } catch (NumberFormatException ignored) { }
        if (n > 0 && n <= (1 << 20)) {
            r.body = new byte[n];
            int at = 0;
            while (at < n) { int k = in.read(r.body, at, n - at); if (k < 0) break; at += k; }
        }
        return r;
    }

    private static void respond(OutputStream out, int code, String type, byte[] body, String... headers) throws IOException {
        StringBuilder b = new StringBuilder("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
        b.append("Server: Android UPnP/1.0 DLNADOC/1.50 X1TV/1.0\r\n");
        b.append("Date: ").append(httpDate(System.currentTimeMillis())).append("\r\n");
        if (type != null) b.append("Content-Type: ").append(type).append("\r\n");
        if (body != null) b.append("Content-Length: ").append(body.length).append("\r\n");
        for (String h : headers) b.append(h).append("\r\n");
        b.append("Connection: close\r\n\r\n");
        out.write(b.toString().getBytes(StandardCharsets.UTF_8));
        if (body != null) out.write(body);
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK"; case 201: return "Created"; case 204: return "No Content"; case 206: return "Partial Content";
            case 207: return "Multi-Status"; case 400: return "Bad Request"; case 403: return "Forbidden";
            case 404: return "Not Found"; case 405: return "Method Not Allowed"; case 416: return "Range Not Satisfiable";
            case 423: return "Locked"; case 500: return "Internal Server Error"; case 503: return "Service Unavailable";
            default: return "OK";
        }
    }

    private static String httpDate(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("GMT"));
        return f.format(new Date(ms));
    }

    private void route(Req r, Socket s, OutputStream out) throws IOException {
        String p = r.path;
        if (p.equals("/description.xml")) { xml(out, description()); return; }
        if (p.equals("/cds.xml")) { xml(out, CDS_SCPD); return; }
        if (p.equals("/cms.xml")) { xml(out, CMS_SCPD); return; }
        if (p.startsWith("/event/")) {
            if (r.method.equals("SUBSCRIBE"))
                respond(out, 200, null, new byte[0], "SID: uuid:" + UUID.randomUUID(), "TIMEOUT: Second-1800");
            else respond(out, 200, null, new byte[0]);
            return;
        }
        if (p.equals("/control/cds") && r.method.equals("POST")) { cds(r, out); return; }
        if (p.equals("/control/cms") && r.method.equals("POST")) { cms(r, out); return; }
        if (p.startsWith("/live/")) { live(r, out, p.substring(6)); return; }
        if (p.startsWith("/rec/")) { recording(r, out, p.substring(5)); return; }
        if (p.startsWith("/art/")) { art(r, out, p.substring(5)); return; }
        if (p.equals("/dav") || p.startsWith("/dav/")) { dav(r, out); return; }
        if (p.equals("/")) {
            respond(out, 200, "text/plain; charset=utf-8", ("X1 TV on this network\n\nDLNA: X1 TV appears as a media server.\n"
                    + "Network drive (WebDAV): http://" + address() + ":" + PORT + "/dav/\n").getBytes(StandardCharsets.UTF_8));
            return;
        }
        respond(out, 404, "text/plain", "Not found".getBytes(StandardCharsets.UTF_8));
    }

    private static void xml(OutputStream out, String x) throws IOException {
        respond(out, 200, "text/xml; charset=\"utf-8\"", x.getBytes(StandardCharsets.UTF_8));
    }

    // ---------------------------------------------------------------------- Content ----

    private List<Channel> lineup() {
        List<Channel> all = Channel.load(context);
        Collections.sort(all);
        return TunerHub.available(all);
    }

    /** Recordings the LAN may see: never ones from protected channels. */
    private List<Dvr.Recording> recordings() {
        List<Dvr.Recording> out = new ArrayList<>();
        for (Dvr.Recording r : dvr.recordings()) if (!r.fromProtected()) out.add(r);
        return out;
    }

    private static boolean inProgress(Dvr.Recording r) {
        return !r.info.optBoolean("complete") && System.currentTimeMillis() - r.file.lastModified() < 120_000;
    }

    private static String fileId(File f) { return Integer.toHexString(f.getAbsolutePath().hashCode()); }

    private Dvr.Recording byId(String id) {
        for (Dvr.Recording r : recordings()) if (fileId(r.file).equals(id)) return r;
        return null;
    }

    /** The broadcast's art for a recording, if it may be shown: http(s) art only while Internet is on. */
    private static File poster(Dvr.Recording r) {
        File f = RecordingsView.posterFile(r.file);
        String image = r.info.optString("image");
        if (!Internet.INSTANCE.enabled && (image.startsWith("http://") || image.startsWith("https://"))) return null;
        return f.isFile() ? f : null;
    }

    private static String key64(String key) {
        return Base64.encodeToString(key.getBytes(StandardCharsets.UTF_8), Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    private static String unkey64(String s) {
        try { return new String(Base64.decode(s, Base64.URL_SAFE), StandardCharsets.UTF_8); } catch (Exception e) { return ""; }
    }

    private static String mime(String name) {
        String n = name.toLowerCase(Locale.US);
        if (n.endsWith(".ts")) return "video/mpeg";
        if (n.endsWith(".mkv")) return "video/x-matroska";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".png")) return "image/png";
        return "application/octet-stream";
    }

    private static String liveMime(Channel c) { return c.standard == 3 ? "video/mp4" : "video/mpeg"; }

    // --------------------------------------------------------------------- Live TV ----

    private void live(Req r, OutputStream out, String name) throws IOException {
        String key = unkey64(name.replaceAll("\\.[a-z0-9]+$", ""));
        Channel c = null;
        for (Channel x : Channel.load(context)) if (x.key().equals(key)) c = x;
        if (c == null) { respond(out, 404, "text/plain", "No such channel".getBytes(StandardCharsets.UTF_8)); return; }
        if (!TunerHub.allowed(c)) {
            respond(out, 503, "text/plain", ("The tuner is in use on another channel").getBytes(StandardCharsets.UTF_8));
            return;
        }
        String[] h = {"transferMode.dlna.org: Streaming", "contentFeatures.dlna.org: DLNA.ORG_OP=00;" + DLNA_FLAGS,
                "Cache-Control: no-cache"};
        if (!r.method.equals("GET") && !r.method.equals("HEAD")) { respond(out, 405, null, new byte[0], "Allow: GET, HEAD"); return; }
        if (!r.header("range").isEmpty()) { ranged(r, out, c); return; }
        if (r.method.equals("HEAD")) { respond(out, 200, liveMime(c), null, h); return; }
        int tap = TunerHub.lease(context, c);
        if (tap < 0) {
            respond(out, 503, "text/plain", "The tuner can't serve this channel now".getBytes(StandardCharsets.UTF_8));
            return;
        }
        Log.i(TAG, "live " + c.numberLabel() + " " + c.name + " to a LAN client");
        try {
            respond(out, 200, liveMime(c), null, h);
            out.flush();
            ByteBuffer buf = ByteBuffer.allocateDirect(4 << 20);
            byte[] bytes = new byte[4 << 20];
            long[] m = new long[3];
            DvrWriters.Mp4 mp4 = c.standard == 3 ? new DvrWriters.Mp4(out) : null;
            long lastData = System.currentTimeMillis(), lastCheck = 0;
            while (running) {
                int n = TunerHub.read(tap, c, buf, m, 500);
                long now = System.currentTimeMillis();
                if (n < 0) { buf = ByteBuffer.allocateDirect(-n + 65536); bytes = new byte[-n + 65536]; continue; }
                if (n > 0) {
                    buf.position(0);
                    buf.get(bytes, 0, n);
                    buf.clear();
                    if (mp4 != null) mp4.unit((int) m[0], bytes, n);
                    else if ((int) m[0] == Engine.REC_TS) { out.write(bytes, 0, n); out.flush(); }
                    lastData = now;
                } else if (now - lastData > 20_000) {
                    Log.i(TAG, "live " + c.numberLabel() + ": no data for 20 s");
                    break;
                } else if (!TunerHub.live(tap, c)) {
                    break;
                } else {
                    try { Thread.sleep(50); } catch (InterruptedException e) { break; }
                }
                if (now - lastCheck > 1000) {
                    lastCheck = now;
                    if (!TunerHub.live(tap, c) || !TunerHub.allowed(c)) { Log.i(TAG, "live " + c.numberLabel() + ": the TV needs the tuner"); break; }
                }
            }
        } finally {
            TunerHub.unlease(tap);
            Log.i(TAG, "live " + c.numberLabel() + " ended");
        }
    }

    // --------------------------------------------------- Live TV as a growing file ----
    // For players that read by byte range (and refuse a plain stream): the channel is a file of
    // LIVE_SIZE bytes that fills as it airs, from when the first request started the session.
    // One session per channel, shared by every request; it ends 20 s after the last one.

    static final long LIVE_SIZE = 1L << 40;
    private static final int RING = 48 << 20;
    private final Map<String, LiveSession> sessions = new HashMap<>();

    private final class LiveSession {
        final Channel channel;
        final byte[] ring = new byte[RING];
        byte[] head = new byte[0];       // ATSC 3.0: the MP4 header (ftyp, moov), kept for good
        boolean headDone;
        long edge, base;                 // bytes written; the oldest still in the ring
        int users, tap = -1;
        long idleSince;
        volatile boolean ended;

        LiveSession(Channel c) { channel = c; }

        synchronized void write(byte[] b, int at, int n) {
            if (!headDone && channel.standard == 3) {   // everything before the first fragment
                byte[] h = java.util.Arrays.copyOf(head, head.length + n);
                System.arraycopy(b, at, h, head.length, n);
                head = h;
            }
            for (int done = 0; done < n; ) {
                int pos = (int) (edge % RING), k = Math.min(n - done, RING - pos);
                System.arraycopy(b, at + done, ring, pos, k);
                done += k;
                edge += k;
            }
            base = Math.max(base, edge - RING);
            notifyAll();
        }

        synchronized void flushed() { headDone = true; }

        /** Copies up to n bytes at offset into dst, waiting up to waitMs for them; -1: gone from the ring, 0: none yet. */
        synchronized int read(long offset, byte[] dst, int n, long waitMs) throws InterruptedException {
            long until = System.currentTimeMillis() + waitMs;
            if (offset < head.length && channel.standard == 3) {
                int k = (int) Math.min(n, head.length - offset);
                System.arraycopy(head, (int) offset, dst, 0, k);
                return k;
            }
            while (!ended && edge <= offset) {
                long left = until - System.currentTimeMillis();
                if (left <= 0) return 0;
                wait(left);
            }
            if (offset < base) return -1;
            if (edge <= offset) return 0;
            int k = (int) Math.min(n, edge - offset), pos = (int) (offset % RING);
            k = Math.min(k, RING - pos);
            System.arraycopy(ring, pos, dst, 0, k);
            return k;
        }

        synchronized void end() { ended = true; notifyAll(); }
    }

    private LiveSession join(Channel c) {
        synchronized (sessions) {
            LiveSession s = sessions.get(c.key());
            if (s != null && !s.ended) { s.users++; return s; }
            s = new LiveSession(c);
            s.tap = TunerHub.lease(context, c);
            if (s.tap < 0) return null;
            s.users = 1;
            sessions.put(c.key(), s);
            LiveSession session = s;
            Thread pump = new Thread(() -> pump(session), "x1-lan-live");
            pump.setDaemon(true);
            pump.start();
            Log.i(TAG, "live session " + c.numberLabel() + " " + c.name + " (byte ranges)");
            return s;
        }
    }

    private void leave(LiveSession s) {
        synchronized (sessions) {
            if (--s.users <= 0) s.idleSince = System.currentTimeMillis();
        }
    }

    /** Tap → ring, until no request has used it for 20 s or the TV needs the tuner. */
    private void pump(LiveSession s) {
        Channel c = s.channel;
        OutputStream sink = new OutputStream() {
            @Override public void write(int b) { s.write(new byte[]{(byte) b}, 0, 1); }
            @Override public void write(byte[] b, int at, int n) { s.write(b, at, n); }
            @Override public void flush() { s.flushed(); }
        };
        try {
            ByteBuffer buf = ByteBuffer.allocateDirect(4 << 20);
            byte[] bytes = new byte[4 << 20];
            long[] m = new long[3];
            DvrWriters.Mp4 mp4 = c.standard == 3 ? new DvrWriters.Mp4(sink) : null;
            long lastCheck = 0;
            while (running) {
                int n = TunerHub.read(s.tap, c, buf, m, 500);
                if (n < 0) { buf = ByteBuffer.allocateDirect(-n + 65536); bytes = new byte[-n + 65536]; continue; }
                if (n > 0) {
                    buf.position(0);
                    buf.get(bytes, 0, n);
                    buf.clear();
                    if (mp4 != null) mp4.unit((int) m[0], bytes, n);
                    else if ((int) m[0] == Engine.REC_TS) s.write(bytes, 0, n);
                }
                long now = System.currentTimeMillis();
                if (now - lastCheck < 1000) continue;
                lastCheck = now;
                if (!TunerHub.live(s.tap, c) || !TunerHub.allowed(c)) { Log.i(TAG, "live session " + c.numberLabel() + ": the TV needs the tuner"); break; }
                synchronized (sessions) { if (s.users <= 0 && now - s.idleSince > 20_000) break; }
            }
        } catch (IOException e) {
            Log.w(TAG, "live session", e);
        } finally {
            synchronized (sessions) { s.ended = true; if (sessions.get(c.key()) == s) sessions.remove(c.key()); }
            s.end();
            TunerHub.unlease(s.tap);
            Log.i(TAG, "live session " + c.numberLabel() + " ended");
        }
    }

    private void ranged(Req r, OutputStream out, Channel c) throws IOException {
        Matcher m = RANGE.matcher(r.header("range"));
        long from = 0, to = LIVE_SIZE - 1;
        if (m.find()) {
            if (!m.group(1).isEmpty()) from = Long.parseLong(m.group(1));
            if (!m.group(2).isEmpty()) to = Math.min(LIVE_SIZE - 1, Long.parseLong(m.group(2)));
            if (m.group(1).isEmpty()) from = LIVE_SIZE;   // a suffix (the end): not there yet
        }
        String mime = liveMime(c);
        String[] dlna = {"transferMode.dlna.org: Streaming", "contentFeatures.dlna.org: DLNA.ORG_OP=01;" + DLNA_FLAGS,
                "Accept-Ranges: bytes", "Cache-Control: no-cache"};
        if (from >= LIVE_SIZE || from > to) { respond(out, 416, null, new byte[0], "Content-Range: bytes */" + LIVE_SIZE); return; }
        LiveSession s = join(c);
        if (s == null) { respond(out, 503, "text/plain", "The tuner can't serve this channel now".getBytes(StandardCharsets.UTF_8)); return; }
        try {
            // Far past what has aired, or already gone from the ring: not satisfiable.
            long edge, base, head;
            synchronized (s) { edge = s.edge; base = s.base; head = s.head.length; }
            boolean inHead = c.standard == 3 && from < head;
            if (!inHead && (from > edge + (64 << 20) || (from < base && edge > 0))) {
                respond(out, 416, null, new byte[0], "Content-Range: bytes */" + LIVE_SIZE);
                return;
            }
            List<String> h = new ArrayList<>();
            Collections.addAll(h, dlna);
            h.add("Content-Length: " + (to - from + 1));
            h.add("Content-Range: bytes " + from + "-" + to + "/" + LIVE_SIZE);
            respond(out, 206, mime, null, h.toArray(new String[0]));
            if (r.method.equals("HEAD")) return;
            out.flush();
            byte[] buf = new byte[256 * 1024];
            long at = from;
            while (at <= to && running) {
                int want = (int) Math.min(buf.length, to - at + 1);
                int n = s.read(at, buf, want, 30_000);
                if (n <= 0) break;   // gone from the ring, no data for 30 s, or the session ended
                out.write(buf, 0, n);
                at += n;
                if (n < want) out.flush();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            leave(s);
        }
    }

    // ------------------------------------------------------------------ Recordings ----

    private void recording(Req r, OutputStream out, String name) throws IOException {
        Dvr.Recording rec = byId(name.replaceAll("\\.[a-z0-9]+$", ""));
        if (rec == null) { respond(out, 404, "text/plain", "No such recording".getBytes(StandardCharsets.UTF_8)); return; }
        file(r, out, rec.file, "contentFeatures.dlna.org: DLNA.ORG_OP=01;" + DLNA_FLAGS, "transferMode.dlna.org: Streaming");
    }

    private void art(Req r, OutputStream out, String name) throws IOException {
        Dvr.Recording rec = byId(name.replaceAll("\\.[a-z0-9]+$", ""));
        File f = rec == null ? null : poster(rec);
        if (f == null) { respond(out, 404, "text/plain", "No art".getBytes(StandardCharsets.UTF_8)); return; }
        file(r, out, f, "contentFeatures.dlna.org: DLNA.ORG_PN=JPEG_TN;DLNA.ORG_OP=01;" + DLNA_FLAGS, "transferMode.dlna.org: Interactive");
    }

    private static final Pattern RANGE = Pattern.compile("bytes=(\\d*)-(\\d*)");

    /** A file with byte ranges (seeking). A recording still being written reports its current size. */
    private static void file(Req r, OutputStream out, File f, String... extra) throws IOException {
        if (!r.method.equals("GET") && !r.method.equals("HEAD")) { respond(out, 405, null, new byte[0], "Allow: GET, HEAD"); return; }
        long size = f.length(), from = 0, to = size - 1;
        boolean partial = false;
        Matcher m = RANGE.matcher(r.header("range"));
        if (m.find()) {
            String a = m.group(1), b = m.group(2);
            if (a.isEmpty() && !b.isEmpty()) { from = Math.max(0, size - Long.parseLong(b)); }
            else {
                from = a.isEmpty() ? 0 : Long.parseLong(a);
                if (!b.isEmpty()) to = Math.min(size - 1, Long.parseLong(b));
            }
            if (from >= size || from > to) {
                respond(out, 416, null, new byte[0], "Content-Range: bytes */" + size);
                return;
            }
            partial = true;
        }
        long length = to - from + 1;
        List<String> h = new ArrayList<>();
        Collections.addAll(h, extra);
        h.add("Accept-Ranges: bytes");
        h.add("Content-Length: " + length);
        h.add("Last-Modified: " + httpDate(f.lastModified()));
        if (partial) h.add("Content-Range: bytes " + from + "-" + to + "/" + size);
        respond(out, partial ? 206 : 200, mime(f.getName()), null, h.toArray(new String[0]));
        if (r.method.equals("HEAD")) return;
        try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
            in.seek(from);
            byte[] buf = new byte[256 * 1024];
            long left = length;
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                out.write(buf, 0, n);
                left -= n;
            }
        }
    }

    // ------------------------------------------------------------------- UPnP / DLNA ----

    private String base() { return "http://" + address() + ":" + PORT; }

    private String description() {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<root xmlns=\"urn:schemas-upnp-org:device-1-0\" xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">"
                + "<specVersion><major>1</major><minor>0</minor></specVersion><device>"
                + "<deviceType>" + DEVICE + "</deviceType><friendlyName>X1 TV</friendlyName>"
                + "<manufacturer>X1 TV</manufacturer><modelName>X1 TV</modelName><modelNumber>1</modelNumber>"
                + "<modelDescription>Live ATSC 1.0 and ATSC 3.0 TV and recordings</modelDescription>"
                + "<UDN>uuid:" + uuid + "</UDN><dlna:X_DLNADOC>DMS-1.50</dlna:X_DLNADOC>"
                + "<presentationURL>" + base() + "/</presentationURL><serviceList>"
                + "<service><serviceType>" + CDS + "</serviceType><serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>"
                + "<SCPDURL>/cds.xml</SCPDURL><controlURL>/control/cds</controlURL><eventSubURL>/event/cds</eventSubURL></service>"
                + "<service><serviceType>" + CMS + "</serviceType><serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>"
                + "<SCPDURL>/cms.xml</SCPDURL><controlURL>/control/cms</controlURL><eventSubURL>/event/cms</eventSubURL></service>"
                + "</serviceList></device></root>";
    }

    private static String tag(String body, String name) {
        Matcher m = Pattern.compile("<(?:\\w+:)?" + name + "(?:\\s[^>]*)?>(.*?)</(?:\\w+:)?" + name + ">", Pattern.DOTALL).matcher(body);
        return m.find() ? m.group(1).trim() : "";
    }

    private static void soap(OutputStream out, String service, String action, String inner) throws IOException {
        String x = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:" + action + "Response xmlns:u=\""
                + service + "\">" + inner + "</u:" + action + "Response></s:Body></s:Envelope>";
        respond(out, 200, "text/xml; charset=\"utf-8\"", x.getBytes(StandardCharsets.UTF_8), "EXT:");
    }

    private static void fault(OutputStream out, int code, String text) throws IOException {
        String x = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><s:Fault><faultcode>s:Client</faultcode>"
                + "<faultstring>UPnPError</faultstring><detail><UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>"
                + code + "</errorCode><errorDescription>" + esc(text) + "</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>";
        respond(out, 500, "text/xml; charset=\"utf-8\"", x.getBytes(StandardCharsets.UTF_8));
    }

    private static String action(Req r) {
        String a = r.header("soapaction").replace("\"", "");
        int hash = a.indexOf('#');
        return hash >= 0 ? a.substring(hash + 1) : a;
    }

    private void cms(Req r, OutputStream out) throws IOException {
        switch (action(r)) {
            case "GetProtocolInfo":
                soap(out, CMS, "GetProtocolInfo", "<Source>" + esc("http-get:*:video/mpeg:*,http-get:*:video/mp4:*,"
                        + "http-get:*:video/x-matroska:*,http-get:*:image/jpeg:*") + "</Source><Sink></Sink>");
                return;
            case "GetCurrentConnectionIDs":
                soap(out, CMS, "GetCurrentConnectionIDs", "<ConnectionIDs>0</ConnectionIDs>");
                return;
            case "GetCurrentConnectionInfo":
                soap(out, CMS, "GetCurrentConnectionInfo", "<RcsID>-1</RcsID><AVTransportID>-1</AVTransportID><ProtocolInfo></ProtocolInfo>"
                        + "<PeerConnectionManager></PeerConnectionManager><PeerConnectionID>-1</PeerConnectionID>"
                        + "<Direction>Output</Direction><Status>OK</Status>");
                return;
            default: fault(out, 401, "Invalid Action");
        }
    }

    /** Changes whenever the lineup or recordings do, so DLNA players refresh. */
    private int updateId() {
        int h = 17;
        for (Channel c : lineup()) h = h * 31 + c.key().hashCode();
        for (Dvr.Recording rec : recordings()) h = h * 31 + rec.file.getName().hashCode();
        return h & 0x7fffffff;
    }

    private void cds(Req r, OutputStream out) throws IOException {
        String body = new String(r.body, StandardCharsets.UTF_8);
        switch (action(r)) {
            case "GetSearchCapabilities": soap(out, CDS, "GetSearchCapabilities", "<SearchCaps></SearchCaps>"); return;
            case "GetSortCapabilities": soap(out, CDS, "GetSortCapabilities", "<SortCaps></SortCaps>"); return;
            case "GetSystemUpdateID": soap(out, CDS, "GetSystemUpdateID", "<Id>" + updateId() + "</Id>"); return;
            case "Browse": break;
            default: fault(out, 401, "Invalid Action"); return;
        }
        String object = tag(body, "ObjectID"), flag = tag(body, "BrowseFlag");
        int start = 0, count = 0;
        try { start = Integer.parseInt(tag(body, "StartingIndex")); } catch (NumberFormatException ignored) { }
        try { count = Integer.parseInt(tag(body, "RequestedCount")); } catch (NumberFormatException ignored) { }
        List<String> entries = new ArrayList<>();
        String self = null;
        if (object.equals("0")) {
            self = container("0", "-1", "X1 TV", 2);
            entries.add(container("live", "0", "Live TV", lineup().size()));
            entries.add(container("rec", "0", "Recordings", shows(recordings()).size()));
        } else if (object.equals("live")) {
            List<Channel> lineup = lineup();
            self = container("live", "0", "Live TV", lineup.size());
            for (Channel c : lineup) entries.add(channelItem(c));
        } else if (object.equals("rec")) {
            Map<String, List<Dvr.Recording>> shows = shows(recordings());
            self = container("rec", "0", "Recordings", shows.size());
            for (Map.Entry<String, List<Dvr.Recording>> e : shows.entrySet())
                entries.add(container("show:" + e.getKey(), "rec", e.getValue().get(0).title(), e.getValue().size()));
        } else if (object.startsWith("show:")) {
            List<Dvr.Recording> items = shows(recordings()).get(object.substring(5));
            if (items == null) { fault(out, 701, "No such object"); return; }
            self = container(object, "rec", items.get(0).title(), items.size());
            for (Dvr.Recording rec : items) entries.add(recordingItem(rec, object));
        } else if (object.startsWith("live:")) {
            String key = unkey64(object.substring(5));
            for (Channel c : lineup()) if (c.key().equals(key)) self = channelItem(c);
        } else if (object.startsWith("rec:")) {
            Dvr.Recording rec = byId(object.substring(4));
            if (rec != null) self = recordingItem(rec, "show:" + showKey(rec));
        }
        if (self == null) { fault(out, 701, "No such object"); return; }
        List<String> result;
        int total;
        if (flag.equals("BrowseMetadata")) { result = Collections.singletonList(self); total = 1; }
        else {
            total = entries.size();
            int from = Math.min(start, total), to = count > 0 ? Math.min(total, from + count) : total;
            result = entries.subList(from, to);
        }
        StringBuilder didl = new StringBuilder("<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" "
                + "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" "
                + "xmlns:dlna=\"urn:schemas-dlna-org:metadata-1-0/\">");
        for (String e : result) didl.append(e);
        didl.append("</DIDL-Lite>");
        soap(out, CDS, "Browse", "<Result>" + esc(didl.toString()) + "</Result><NumberReturned>" + result.size()
                + "</NumberReturned><TotalMatches>" + total + "</TotalMatches><UpdateID>" + updateId() + "</UpdateID>");
    }

    private static String container(String id, String parent, String title, int children) {
        return "<container id=\"" + esc(id) + "\" parentID=\"" + esc(parent) + "\" restricted=\"1\" childCount=\"" + children
                + "\" searchable=\"0\"><dc:title>" + esc(title) + "</dc:title><upnp:class>object.container.storageFolder</upnp:class></container>";
    }

    private String channelItem(Channel c) {
        String url = base() + "/live/" + key64(c.key()) + (c.standard == 3 ? ".mp4" : ".ts");
        return "<item id=\"live:" + esc(key64(c.key())) + "\" parentID=\"live\" restricted=\"1\"><dc:title>"
                + esc(c.numberLabel() + "  " + c.name) + "</dc:title><upnp:class>object.item.videoItem.videoBroadcast</upnp:class>"
                + "<upnp:channelName>" + esc(c.name) + "</upnp:channelName><upnp:channelNr>" + esc(c.numberLabel()) + "</upnp:channelNr>"
                + "<res protocolInfo=\"http-get:*:" + liveMime(c) + ":DLNA.ORG_OP=00;" + DLNA_FLAGS + "\">" + esc(url) + "</res></item>";
    }

    private String recordingItem(Dvr.Recording r, String parent) {
        String ext = r.file.getName().replaceAll("^.*\\.", "."), id = fileId(r.file);
        int[] se = RecordingsView.seasonEpisode(r);
        String title = r.title() + (se != null ? String.format(Locale.US, "  ·  S%02dE%02d", se[0], se[1])
                : "  ·  " + new SimpleDateFormat("MMM d, yyyy", Locale.US).format(new Date(r.start())));
        long seconds = (long) r.info.optDouble("seconds", 0);
        StringBuilder b = new StringBuilder("<item id=\"rec:" + id + "\" parentID=\"" + esc(parent) + "\" restricted=\"1\"><dc:title>")
                .append(esc(title)).append("</dc:title><upnp:class>object.item.videoItem</upnp:class>");
        String d = r.info.optString("description");
        if (!d.isEmpty()) b.append("<dc:description>").append(esc(d)).append("</dc:description>");
        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
        b.append("<dc:date>").append(iso.format(new Date(r.start()))).append("</dc:date>");
        b.append("<upnp:channelName>").append(esc(r.info.optString("channel") + " " + r.info.optString("name"))).append("</upnp:channelName>");
        if (poster(r) != null)
            b.append("<upnp:albumArtURI dlna:profileID=\"JPEG_TN\">").append(esc(base() + "/art/" + id + ".jpg")).append("</upnp:albumArtURI>");
        b.append("<res protocolInfo=\"http-get:*:").append(mime(r.file.getName())).append(":DLNA.ORG_OP=01;").append(DLNA_FLAGS)
                .append("\" size=\"").append(r.file.length()).append('"');
        if (seconds > 0) b.append(" duration=\"").append(String.format(Locale.US, "%d:%02d:%02d.000", seconds / 3600, seconds / 60 % 60, seconds % 60)).append('"');
        b.append('>').append(esc(base() + "/rec/" + id + ext)).append("</res></item>");
        return b.toString();
    }

    /** Shows the way the Recordings gallery groups them (Gracenote series id, else the title). */
    private static String showKey(Dvr.Recording r) {
        String s = RecordingsView.series(r);
        return s != null ? "tms" + s : Integer.toHexString(RecordingsView.norm(r.title()).hashCode());
    }

    private static Map<String, List<Dvr.Recording>> shows(List<Dvr.Recording> all) {
        Map<String, String> byTitle = new HashMap<>();
        for (Dvr.Recording r : all) { String s = RecordingsView.series(r); if (s != null) byTitle.put(RecordingsView.norm(r.title()), "tms" + s); }
        Map<String, List<Dvr.Recording>> out = new LinkedHashMap<>();
        for (Dvr.Recording r : all) {   // newest first
            String k = showKey(r);
            String known = byTitle.get(RecordingsView.norm(r.title()));
            if (known != null) k = known;
            List<Dvr.Recording> l = out.get(k);
            if (l == null) out.put(k, l = new ArrayList<>());
            l.add(r);
        }
        return out;
    }

    // --------------------------------------------------------------------- WebDAV ----

    /** One file or folder of the share. */
    private static final class Node {
        final String path;           // decoded, "/dav/..." (folders end with '/')
        final boolean dir;
        final File file;             // for files
        final Dvr.Recording rec;     // for a recording (DELETE removes it)
        final List<Node> children = new ArrayList<>();
        long modified;
        Node(String path, boolean dir, File file, Dvr.Recording rec) { this.path = path; this.dir = dir; this.file = file; this.rec = rec; }
    }

    private static boolean movie(Dvr.Recording r) { return r.info.optString("programId").startsWith("MV"); }

    private static String name(String s) {
        String t = Dvr.safe(s);
        while (t.endsWith(".")) t = t.substring(0, t.length() - 1).trim();
        return t.isEmpty() ? "Untitled" : t;
    }

    /** The share, built from the recordings each time (Plex's naming). */
    private Map<String, Node> tree() {
        Map<String, Node> all = new LinkedHashMap<>();
        Node root = put(all, null, "/dav/", true, null, null);
        Node tv = put(all, root, "/dav/TV Shows/", true, null, null);
        Node movies = put(all, root, "/dav/Movies/", true, null, null);
        SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd", Locale.US), year = new SimpleDateFormat("yyyy", Locale.US),
                minute = new SimpleDateFormat("HHmm", Locale.US);
        for (List<Dvr.Recording> items : shows(recordings()).values()) {
            for (Dvr.Recording r : items) {
                if (inProgress(r)) continue;   // Plex should see finished files only
                String ext = r.file.getName().replaceAll("^.*\\.", ".");
                String show = name(r.title());
                Node folder;
                String base;
                if (movie(r)) {
                    folder = put(all, movies, movies.path + show + "/", true, null, null);
                    base = show;
                } else {
                    Node showDir = put(all, tv, tv.path + show + "/", true, null, null);
                    File art = poster(r);
                    if (art != null && !all.containsKey(showDir.path + "poster.jpg")) put(all, showDir, showDir.path + "poster.jpg", false, art, null);
                    int[] se = RecordingsView.seasonEpisode(r);
                    Date when = new Date(r.info.optLong("showStart", 0) > 0 ? r.info.optLong("showStart") : r.start());
                    String season = se != null ? String.format(Locale.US, "Season %02d", se[0]) : "Season " + year.format(when);
                    folder = put(all, showDir, showDir.path + season + "/", true, null, null);
                    base = show + " - " + (se != null ? String.format(Locale.US, "S%02dE%02d", se[0], se[1]) : day.format(when));
                }
                String path = folder.path + base + ext;
                if (all.containsKey(path)) path = folder.path + base + " - " + minute.format(new Date(r.start())) + ext;
                for (int n = 2; all.containsKey(path); n++) path = folder.path + base + " (" + n + ")" + ext;
                put(all, folder, path, false, r.file, r);
                File art = poster(r);
                if (art != null) put(all, folder, path.substring(0, path.length() - ext.length()) + ".jpg", false, art, null);
            }
        }
        return all;
    }

    private static Node put(Map<String, Node> all, Node parent, String path, boolean dir, File file, Dvr.Recording rec) {
        Node n = all.get(path);
        if (n != null) return n;
        n = new Node(path, dir, file, rec);
        n.modified = file != null ? file.lastModified() : System.currentTimeMillis();
        all.put(path, n);
        if (parent != null) parent.children.add(n);
        return n;
    }

    private void dav(Req r, OutputStream out) throws IOException {
        String p = r.path.equals("/dav") ? "/dav/" : r.path;
        Map<String, Node> all = tree();
        Node n = all.get(p);
        if (n == null && !p.endsWith("/")) n = all.get(p + "/");
        if (n == null && p.endsWith("/")) n = all.get(p.substring(0, p.length() - 1));
        switch (r.method) {
            case "OPTIONS":
                respond(out, 200, null, new byte[0], "DAV: 1, 2", "MS-Author-Via: DAV",
                        "Allow: OPTIONS, GET, HEAD, PROPFIND, DELETE, LOCK, UNLOCK");
                return;
            case "PROPFIND": {
                if (n == null) { respond(out, 404, null, new byte[0]); return; }
                String depth = r.header("depth");
                StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<D:multistatus xmlns:D=\"DAV:\">");
                prop(b, n);
                if (n.dir && !depth.equals("0")) for (Node c : n.children) prop(b, c);
                b.append("</D:multistatus>");
                respond(out, 207, "application/xml; charset=\"utf-8\"", b.toString().getBytes(StandardCharsets.UTF_8));
                return;
            }
            case "GET": case "HEAD":
                if (n == null) { respond(out, 404, "text/plain", "Not found".getBytes(StandardCharsets.UTF_8)); return; }
                if (n.dir) {
                    StringBuilder b = new StringBuilder("X1 TV recordings\n\n");
                    for (Node c : n.children) b.append(c.path.substring(n.path.length())).append('\n');
                    respond(out, 200, "text/plain; charset=utf-8", r.method.equals("HEAD") ? null : b.toString().getBytes(StandardCharsets.UTF_8));
                    return;
                }
                file(r, out, n.file);
                return;
            case "DELETE": {
                if (n == null) { respond(out, 404, null, new byte[0]); return; }
                List<Dvr.Recording> doomed = new ArrayList<>();
                collect(n, doomed);
                if (doomed.isEmpty()) { respond(out, 403, "text/plain", "Only recordings can be deleted".getBytes(StandardCharsets.UTF_8)); return; }
                for (Dvr.Recording rec : doomed) {
                    if (inProgress(rec)) { respond(out, 423, "text/plain", "Still recording".getBytes(StandardCharsets.UTF_8)); return; }
                }
                for (Dvr.Recording rec : doomed) {
                    Log.i(TAG, "deleted over the network: " + rec.file.getName());
                    dvr.delete(rec);
                }
                respond(out, 204, null, null);
                return;
            }
            case "LOCK": {   // macOS Finder needs locks to allow Delete; nothing here is ever written
                String token = "opaquelocktoken:" + UUID.randomUUID();
                String x = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<D:prop xmlns:D=\"DAV:\"><D:lockdiscovery><D:activelock>"
                        + "<D:locktype><D:write/></D:locktype><D:lockscope><D:exclusive/></D:lockscope><D:depth>0</D:depth>"
                        + "<D:timeout>Second-3600</D:timeout><D:locktoken><D:href>" + token + "</D:href></D:locktoken>"
                        + "</D:activelock></D:lockdiscovery></D:prop>";
                respond(out, 200, "application/xml; charset=\"utf-8\"", x.getBytes(StandardCharsets.UTF_8), "Lock-Token: <" + token + ">");
                return;
            }
            case "UNLOCK": respond(out, 204, null, null); return;
            default:   // PUT, MKCOL, MOVE, COPY, PROPPATCH: the share is read-only apart from deleting recordings
                respond(out, 403, "text/plain", "Read-only: recordings can be deleted, nothing can be added or changed"
                        .getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void collect(Node n, List<Dvr.Recording> out) {
        if (n.rec != null) out.add(n.rec);
        for (Node c : n.children) collect(c, out);
    }

    private static void prop(StringBuilder b, Node n) {
        String name = n.path.equals("/dav/") ? "X1 TV" : n.path.replaceAll("/$", "").replaceAll("^.*/", "");
        b.append("<D:response><D:href>").append(esc(href(n.path))).append("</D:href><D:propstat><D:prop>")
                .append("<D:displayname>").append(esc(name)).append("</D:displayname>")
                .append("<D:getlastmodified>").append(httpDate(n.modified)).append("</D:getlastmodified>");
        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        iso.setTimeZone(TimeZone.getTimeZone("UTC"));
        b.append("<D:creationdate>").append(iso.format(new Date(n.modified))).append("</D:creationdate>");
        if (n.dir) b.append("<D:resourcetype><D:collection/></D:resourcetype>");
        else b.append("<D:resourcetype/><D:getcontentlength>").append(n.file.length()).append("</D:getcontentlength>")
                .append("<D:getcontenttype>").append(mime(n.file.getName())).append("</D:getcontenttype>");
        b.append("<D:supportedlock><D:lockentry><D:lockscope><D:exclusive/></D:lockscope><D:locktype><D:write/></D:locktype></D:lockentry></D:supportedlock>");
        b.append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>");
    }

    private static String href(String path) {
        StringBuilder b = new StringBuilder();
        for (String part : path.split("/", -1)) {
            if (b.length() > 0 || path.startsWith("/")) b.append('/');
            try { b.append(URLEncoder.encode(part, "UTF-8").replace("+", "%20")); } catch (Exception ignored) { }
        }
        String s = b.toString().replaceAll("^/+", "/");
        return s;
    }

    // ----------------------------------------------------------------------- SSDP ----

    private static final String[] TARGETS = {"upnp:rootdevice", DEVICE, CDS, CMS};

    private void discovery() {
        try {
            MulticastSocket s = new MulticastSocket(null);
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(1900));
            s.joinGroup(InetAddress.getByName(SSDP_ADDR));
            ssdp = s;
            Thread notifier = new Thread(() -> {
                while (running) {
                    try { notifyAll("ssdp:alive"); } catch (Exception ignored) { }
                    try { Thread.sleep(600_000); } catch (InterruptedException e) { return; }
                }
            }, "x1-lan-notify");
            notifier.setDaemon(true);
            notifier.start();
            byte[] buf = new byte[4096];
            while (running) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                s.receive(p);
                String m = new String(p.getData(), 0, p.getLength(), StandardCharsets.ISO_8859_1);
                if (!m.startsWith("M-SEARCH")) continue;
                String st = "";
                for (String l : m.split("\r\n")) if (l.toUpperCase(Locale.US).startsWith("ST:")) st = l.substring(3).trim();
                List<String> answer = new ArrayList<>();
                if (st.equals("ssdp:all")) { Collections.addAll(answer, TARGETS); answer.add("uuid:" + uuid); }
                else if (st.equals("uuid:" + uuid)) answer.add(st);
                else for (String t : TARGETS) if (t.equals(st)) answer.add(t);
                for (String t : answer) {
                    String usn = t.startsWith("uuid:") ? t : "uuid:" + uuid + "::" + t;
                    String reply = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nDATE: " + httpDate(System.currentTimeMillis())
                            + "\r\nEXT:\r\nLOCATION: " + base() + "/description.xml\r\nSERVER: Android UPnP/1.0 X1TV/1.0\r\nST: " + t
                            + "\r\nUSN: " + usn + "\r\n\r\n";
                    byte[] b = reply.getBytes(StandardCharsets.ISO_8859_1);
                    try (java.net.DatagramSocket out = new java.net.DatagramSocket()) {
                        out.send(new DatagramPacket(b, b.length, p.getAddress(), p.getPort()));
                    }
                }
            }
        } catch (IOException e) {
            if (running) Log.w(TAG, "discovery stopped", e);
        }
    }

    private void notifyAll(String nts) throws IOException {
        List<String> all = new ArrayList<>();
        all.add("uuid:" + uuid);
        Collections.addAll(all, TARGETS);
        try (MulticastSocket out = new MulticastSocket()) {
            out.setTimeToLive(4);
            InetAddress group = InetAddress.getByName(SSDP_ADDR);
            for (String t : all) {
                String usn = t.startsWith("uuid:") ? t : "uuid:" + uuid + "::" + t;
                String m = "NOTIFY * HTTP/1.1\r\nHOST: " + SSDP_ADDR + ":1900\r\nCACHE-CONTROL: max-age=1800\r\nLOCATION: "
                        + base() + "/description.xml\r\nNT: " + t + "\r\nNTS: " + nts + "\r\nSERVER: Android UPnP/1.0 X1TV/1.0\r\nUSN: "
                        + usn + "\r\n\r\n";
                byte[] b = m.getBytes(StandardCharsets.ISO_8859_1);
                out.send(new DatagramPacket(b, b.length, group, 1900));
            }
        }
    }

    /** This box's LAN address (Ethernet first). */
    static String address() {
        String best = "127.0.0.1";
        try {
            for (NetworkInterface i : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!i.isUp() || i.isLoopback()) continue;
                for (InetAddress a : Collections.list(i.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    if (i.getName().startsWith("eth")) return a.getHostAddress();
                    best = a.getHostAddress();
                }
            }
        } catch (Exception ignored) { }
        return best;
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': b.append("&amp;"); break;
                case '<': b.append("&lt;"); break;
                case '>': b.append("&gt;"); break;
                case '"': b.append("&quot;"); break;
                case '\'': b.append("&apos;"); break;
                default: if (c >= 0x20 || c == '\t' || c == '\n' || c == '\r') b.append(c);
            }
        }
        return b.toString();
    }

    // ------------------------------------------------------------------------ SCPDs ----

    private static String var(String name, String type, boolean events) {
        return "<stateVariable sendEvents=\"" + (events ? "yes" : "no") + "\"><name>" + name + "</name><dataType>" + type + "</dataType></stateVariable>";
    }

    private static String arg(String name, String dir, String var) {
        return "<argument><name>" + name + "</name><direction>" + dir + "</direction><relatedStateVariable>" + var + "</relatedStateVariable></argument>";
    }

    private static final String SCPD_HEAD = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">"
            + "<specVersion><major>1</major><minor>0</minor></specVersion>";

    private static final String CDS_SCPD = SCPD_HEAD + "<actionList>"
            + "<action><name>Browse</name><argumentList>"
            + arg("ObjectID", "in", "A_ARG_TYPE_ObjectID") + arg("BrowseFlag", "in", "A_ARG_TYPE_BrowseFlag")
            + arg("Filter", "in", "A_ARG_TYPE_Filter") + arg("StartingIndex", "in", "A_ARG_TYPE_Index")
            + arg("RequestedCount", "in", "A_ARG_TYPE_Count") + arg("SortCriteria", "in", "A_ARG_TYPE_SortCriteria")
            + arg("Result", "out", "A_ARG_TYPE_Result") + arg("NumberReturned", "out", "A_ARG_TYPE_Count")
            + arg("TotalMatches", "out", "A_ARG_TYPE_Count") + arg("UpdateID", "out", "A_ARG_TYPE_UpdateID")
            + "</argumentList></action>"
            + "<action><name>GetSearchCapabilities</name><argumentList>" + arg("SearchCaps", "out", "SearchCapabilities") + "</argumentList></action>"
            + "<action><name>GetSortCapabilities</name><argumentList>" + arg("SortCaps", "out", "SortCapabilities") + "</argumentList></action>"
            + "<action><name>GetSystemUpdateID</name><argumentList>" + arg("Id", "out", "SystemUpdateID") + "</argumentList></action>"
            + "</actionList><serviceStateTable>"
            + var("A_ARG_TYPE_ObjectID", "string", false)
            + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_BrowseFlag</name><dataType>string</dataType><allowedValueList>"
            + "<allowedValue>BrowseMetadata</allowedValue><allowedValue>BrowseDirectChildren</allowedValue></allowedValueList></stateVariable>"
            + var("A_ARG_TYPE_Filter", "string", false) + var("A_ARG_TYPE_Index", "ui4", false) + var("A_ARG_TYPE_Count", "ui4", false)
            + var("A_ARG_TYPE_SortCriteria", "string", false) + var("A_ARG_TYPE_Result", "string", false)
            + var("A_ARG_TYPE_UpdateID", "ui4", false) + var("SearchCapabilities", "string", false)
            + var("SortCapabilities", "string", false) + var("SystemUpdateID", "ui4", true)
            + "</serviceStateTable></scpd>";

    private static final String CMS_SCPD = SCPD_HEAD + "<actionList>"
            + "<action><name>GetProtocolInfo</name><argumentList>" + arg("Source", "out", "SourceProtocolInfo")
            + arg("Sink", "out", "SinkProtocolInfo") + "</argumentList></action>"
            + "<action><name>GetCurrentConnectionIDs</name><argumentList>" + arg("ConnectionIDs", "out", "CurrentConnectionIDs") + "</argumentList></action>"
            + "<action><name>GetCurrentConnectionInfo</name><argumentList>" + arg("ConnectionID", "in", "A_ARG_TYPE_ConnectionID")
            + arg("RcsID", "out", "A_ARG_TYPE_RcsID") + arg("AVTransportID", "out", "A_ARG_TYPE_AVTransportID")
            + arg("ProtocolInfo", "out", "A_ARG_TYPE_ProtocolInfo") + arg("PeerConnectionManager", "out", "A_ARG_TYPE_ConnectionManager")
            + arg("PeerConnectionID", "out", "A_ARG_TYPE_ConnectionID") + arg("Direction", "out", "A_ARG_TYPE_Direction")
            + arg("Status", "out", "A_ARG_TYPE_ConnectionStatus") + "</argumentList></action>"
            + "</actionList><serviceStateTable>"
            + var("SourceProtocolInfo", "string", true) + var("SinkProtocolInfo", "string", true) + var("CurrentConnectionIDs", "string", true)
            + var("A_ARG_TYPE_ConnectionID", "i4", false) + var("A_ARG_TYPE_RcsID", "i4", false) + var("A_ARG_TYPE_AVTransportID", "i4", false)
            + var("A_ARG_TYPE_ProtocolInfo", "string", false) + var("A_ARG_TYPE_ConnectionManager", "string", false)
            + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_Direction</name><dataType>string</dataType><allowedValueList>"
            + "<allowedValue>Input</allowedValue><allowedValue>Output</allowedValue></allowedValueList></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_ConnectionStatus</name><dataType>string</dataType><allowedValueList>"
            + "<allowedValue>OK</allowedValue><allowedValue>ContentFormatMismatch</allowedValue><allowedValue>InsufficientBandwidth</allowedValue>"
            + "<allowedValue>UnreliableChannel</allowedValue><allowedValue>Unknown</allowedValue></allowedValueList></stateVariable>"
            + "</serviceStateTable></scpd>";
}
