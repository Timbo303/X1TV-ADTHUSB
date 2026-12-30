// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.net.Uri;
import android.util.Log;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Broadcaster apps delivered over the air (A/337 HELD bcastEntryPackageUrl / bcastEntryPageUrl):
 * the package arrives as a ROUTE file on the service's own flows, is unpacked here (multipart/related,
 * also inside multipart/signed) and is served to the app's WebView from the reserved origin
 * https://bcast.x1tv.invalid/, so it runs with Internet services off. Apps whose entry page is an
 * internet (unicast) address are not these, and need Internet services.
 */
final class BroadcastApps {
    static final String HOST = "bcast.x1tv.invalid";
    private static final String TAG = "X1TV";
    private static final long MAX_PACKAGE = 32L << 20;
    static final String OFFLINE_POLICY = "default-src 'self' data: blob: 'unsafe-inline' 'unsafe-eval'; "
            + "connect-src 'self' data: blob: ws://127.0.0.1:*; frame-src 'self' data: blob:; form-action 'self'";

    private final File root;

    BroadcastApps(File root) {
        this.root = root;
        root.mkdirs();
    }

    static boolean local(String entry) {
        return entry != null && entry.startsWith("https://" + HOST + "/");
    }

    /** Any over-the-air app package received at all. */
    boolean any() {
        String[] dirs = root.list();
        return dirs != null && dirs.length > 0;
    }

    /**
     * One ROUTE file of a service. Stores it if it's a broadcaster app package: one the channel's HELD
     * names, or any multipart package (the HELD can arrive after the package). True if stored.
     */
    boolean offer(String channel, Guide.Station s, String location, String type, byte[] data) {
        boolean named = false;
        if (s != null) for (String[] a : s.broadcastApps) if (same(a[0], location)) named = true;
        String boundary = boundary(type, data);
        if (!named && boundary == null) return false;
        File dir = new File(new File(root, safe(channel)), safe(strip(location)));
        try {
            delete(dir);
            dir.mkdirs();
            int files = boundary != null ? unpack(dir, data, boundary, 0) : 0;
            if (boundary == null) write(dir, strip(location), data);
            log("broadcast app package " + channel + " " + location + " (" + data.length + " B, "
                    + (boundary != null ? files + " files" : "single file") + ")");
            return true;
        } catch (IOException e) {
            log("broadcast app package " + location + ": " + e);
            return false;
        }
    }

    /** The local entry URL of the channel's over-the-air app, if its package and entry page are here. */
    String entry(Guide.Station s) {
        if (s == null) return null;
        for (String[] a : s.broadcastApps) {
            String pkg = safe(strip(a[0])), page = strip(a[1].isEmpty() ? a[0] : a[1]);
            File dir = new File(new File(root, safe(s.channel)), pkg);
            File f = file(dir, page);
            if (f != null && f.isFile()) return "https://" + HOST + "/" + safe(s.channel) + "/" + pkg + "/" + page;
        }
        return null;
    }

    /** A request to the reserved origin: the file from the package, or 404. */
    WebResourceResponse serve(Uri u) {
        List<String> seg = u.getPathSegments();
        File f = null;
        if (seg.size() >= 3) {
            StringBuilder rest = new StringBuilder();
            for (int i = 2; i < seg.size(); i++) rest.append(i > 2 ? "/" : "").append(seg.get(i));
            f = file(new File(new File(root, safe(seg.get(0))), safe(seg.get(1))), rest.toString());
        }
        try {
            if (f != null && f.isFile()) {
                WebResourceResponse r = new WebResourceResponse(mime(f.getName()), null, new FileInputStream(f));
                Map<String, String> h = new HashMap<>();
                h.put("Cache-Control", "no-cache");
                // Offline, the page may reach only its own package and X1 TV's receiver API on this box.
                // The WebView's request filter can't see WebSockets; this policy covers them too.
                if (!Internet.INSTANCE.enabled) h.put("Content-Security-Policy", OFFLINE_POLICY);
                r.setResponseHeaders(h);
                return r;
            }
        } catch (IOException ignored) {
        }
        WebResourceResponse r = new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
        r.setStatusCodeAndReasonPhrase(404, "Not Found");
        return r;
    }

    // ------------------------------------------------------------ packages

    /** RFC 2387 multipart/related (or multipart/signed around one). Returns files written. */
    private int unpack(File dir, byte[] data, String boundary, int depth) throws IOException {
        if (depth > 3 || data.length > MAX_PACKAGE) return 0;
        byte[] delim = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        List<int[]> parts = new ArrayList<>();
        int at = indexOf(data, delim, 0), files = 0;
        while (at >= 0) {
            int start = at + delim.length;
            if (start + 1 < data.length && data[start] == '-' && data[start + 1] == '-') break;   // closing delimiter
            start = lineEnd(data, start);
            int next = indexOf(data, delim, start);
            if (next < 0) break;
            int end = next;
            if (end > start && data[end - 1] == '\n') end--;
            if (end > start && data[end - 1] == '\r') end--;
            parts.add(new int[]{start, end});
            at = next;
        }
        for (int[] p : parts) {
            int body = headerEnd(data, p[0], p[1]);
            if (body < 0) continue;
            Map<String, String> h = headers(new String(data, p[0], body - p[0], StandardCharsets.ISO_8859_1));
            byte[] content = java.util.Arrays.copyOfRange(data, body, p[1]);
            String type = h.getOrDefault("content-type", "");
            if ("base64".equalsIgnoreCase(h.getOrDefault("content-transfer-encoding", "").trim()))
                content = java.util.Base64.getMimeDecoder().decode(content);
            String inner = type.toLowerCase(Locale.US).startsWith("multipart/") ? boundary(type, content) : null;
            if (inner != null) { files += unpack(dir, content, inner, depth + 1); continue; }
            String location = h.get("content-location");
            if (location == null || location.trim().isEmpty()) continue;   // e.g. a signature part
            if (write(dir, strip(location.trim()), content)) files++;
        }
        return files;
    }

    private static boolean write(File dir, String path, byte[] content) throws IOException {
        File f = file(dir, path);
        if (f == null) return false;
        f.getParentFile().mkdirs();
        try (FileOutputStream out = new FileOutputStream(f)) { out.write(content); }
        return true;
    }

    /** dir/path, or null if the path would leave dir. */
    private static File file(File dir, String path) {
        if (path == null || path.isEmpty()) return null;
        try {
            File f = new File(dir, path).getCanonicalFile();
            String base = dir.getCanonicalPath() + File.separator;
            return f.getPath().startsWith(base) ? f : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static String boundary(String type, byte[] data) {
        if (type != null) {
            int at = type.toLowerCase(Locale.US).indexOf("boundary=");
            if (at >= 0) {
                String b = type.substring(at + 9).trim();
                int semi = b.indexOf(';');
                if (semi >= 0) b = b.substring(0, semi).trim();
                b = b.replace("\"", "");
                if (!b.isEmpty()) return b;
            }
        }
        // FDT types can be cut short: a body that opens with "--boundary" and MIME headers is one.
        int i = 0;
        while (i < data.length && (data[i] == '\r' || data[i] == '\n' || data[i] == ' ')) i++;
        if (i + 2 >= data.length || data[i] != '-' || data[i + 1] != '-') return null;
        int end = lineEnd(data, i);
        String line = new String(data, i + 2, Math.max(0, end - i - 2), StandardCharsets.ISO_8859_1).trim();
        if (line.isEmpty() || line.length() > 200) return null;
        int h = headerEnd(data, end, Math.min(data.length, end + 4096));
        if (h < 0) return null;
        String head = new String(data, end, h - end, StandardCharsets.ISO_8859_1).toLowerCase(Locale.US);
        return head.contains("content-") ? line : null;
    }

    private static Map<String, String> headers(String text) {
        Map<String, String> h = new HashMap<>();
        String last = null;
        for (String line : text.split("\r?\n")) {
            if (line.isEmpty()) continue;
            if ((line.startsWith(" ") || line.startsWith("\t")) && last != null) { h.put(last, h.get(last) + " " + line.trim()); continue; }
            int c = line.indexOf(':');
            if (c <= 0) continue;
            last = line.substring(0, c).trim().toLowerCase(Locale.US);
            h.put(last, line.substring(c + 1).trim());
        }
        return h;
    }

    private static int headerEnd(byte[] d, int from, int to) {
        for (int i = from; i < to; i++) {
            if (d[i] == '\n' && i + 1 < to && d[i + 1] == '\n') return i + 2;
            if (d[i] == '\r' && i + 3 < to && d[i + 1] == '\n' && d[i + 2] == '\r' && d[i + 3] == '\n') return i + 4;
        }
        return from < to && (d[from] == '\n' || d[from] == '\r') ? lineEnd(d, from) : -1;   // no headers
    }

    private static int lineEnd(byte[] d, int from) {
        int i = from;
        while (i < d.length && d[i] != '\n') i++;
        return Math.min(d.length, i + 1);
    }

    private static int indexOf(byte[] d, byte[] p, int from) {
        outer:
        for (int i = Math.max(0, from); i <= d.length - p.length; i++) {
            for (int k = 0; k < p.length; k++) if (d[i + k] != p[k]) continue outer;
            return i;
        }
        return -1;
    }

    private static void log(String s) {
        try { Log.i(TAG, s); } catch (RuntimeException jvm) { System.out.println(s); }
    }

    // ------------------------------------------------------------ names

    /** A Content-Location as a relative path: no scheme, host, query or leading slash. */
    static String strip(String location) {
        String s = location.trim().replace('\\', '/');
        int scheme = s.indexOf("://");
        if (scheme > 0) { int slash = s.indexOf('/', scheme + 3); s = slash < 0 ? "" : s.substring(slash); }
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        int frag = s.indexOf('#');
        if (frag >= 0) s = s.substring(0, frag);
        while (s.startsWith("/") || s.startsWith("./")) s = s.substring(s.startsWith("/") ? 1 : 2);
        try { return java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8"); } catch (Exception e) { return s; }
    }

    private static boolean same(String a, String b) {
        return !a.isEmpty() && strip(a).equals(strip(b));
    }

    private static String safe(String s) {
        String out = s.replaceAll("[^A-Za-z0-9._-]", "_");
        return out.isEmpty() || out.startsWith(".") ? "_" + out : out;
    }

    private static void delete(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) delete(k);
        f.delete();
    }

    private static String mime(String name) {
        String n = name.toLowerCase(Locale.US);
        if (n.endsWith(".html") || n.endsWith(".htm")) return "text/html";
        if (n.endsWith(".js") || n.endsWith(".mjs")) return "application/javascript";
        if (n.endsWith(".css")) return "text/css";
        if (n.endsWith(".json")) return "application/json";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".svg")) return "image/svg+xml";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".woff2")) return "font/woff2";
        if (n.endsWith(".woff")) return "font/woff";
        if (n.endsWith(".ttf")) return "font/ttf";
        if (n.endsWith(".xml")) return "application/xml";
        if (n.endsWith(".mp4") || n.endsWith(".m4s")) return "video/mp4";
        if (n.endsWith(".mpd")) return "application/dash+xml";
        return "application/octet-stream";
    }
}
