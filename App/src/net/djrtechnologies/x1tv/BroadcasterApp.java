// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ServiceWorkerClient;
import android.webkit.ServiceWorkerController;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * ATSC 3.0 broadcaster applications (A/344): the HELD entry page in a transparent WebView over
 * the live picture, with the receiver's JSON-RPC API on a loopback WebSocket that only this page
 * learns about (a random token in its path, passed as wsURL).
 *
 * Containment: runs only while Internet services are on; no file or content access, no JavaScript
 * bridge, no third-party cookies; every permission request is denied, including protected media,
 * so a page can never use Widevine or reach a licence server; DRM, analytics and LAN addresses are
 * refused for every request the WebView lets an app intercept (pages and service workers).
 */
final class BroadcasterApp extends FrameLayout {
    private static final String TAG = "X1TV.App";

    /** What the receiver tells the app, and what the app may ask of it. Called on the UI thread. */
    interface Host {
        void onAppScale(double scale, double xPercent, double yPercent);
        boolean onAppAcquire(String serviceId);
        void onAppClosed(String reason);
        void onAppConnected();
        /** The app put itself away (A/344: it asks for BAAppear again) while it had the remote. */
        void onAppHidden();
    }

    /** Receiver state for queries from the socket thread. */
    static final class Snapshot {
        final String serviceId, channel, name, entry;
        final long startedAt;
        Snapshot(String serviceId, String channel, String name, String entry) {
            this.serviceId = serviceId; this.channel = channel; this.name = name; this.entry = entry;
            startedAt = SystemClock.elapsedRealtime();
        }
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Host host;
    private final SecureRandom random = new SecureRandom();
    private WebView web;
    private Server server;
    private volatile Snapshot snapshot;
    private boolean focused;
    private Channel channel;
    private final Map<String, Boolean> hostVerdicts = new HashMap<>();
    private final Map<String, Internet.Entry> hostEntries = new HashMap<>();

    BroadcasterApp(Context c, Host host) {
        super(c);
        this.host = host;
        setVisibility(View.GONE);
        setFocusable(false);
    }

    Channel channel() { return channel; }
    boolean running() { return web != null; }
    /** Running and on screen: not put away with Back. */
    boolean shown() { return web != null && !hidden; }

    /** The page has reached the receiver API. */
    boolean connected() { return connected; }

    // A/344 BAAppear: the key that brings a hidden app on screen. X1 TV declares it as OK (13), and
    // choosing Broadcast App presses it once the app has asked for it.
    private volatile boolean connected, appearGranted, appearPending;
    // appeared: BAAppear has been pressed this run, so the app's UI is up (pressing it again would be
    // a Select). hidden: put away with Back, still running, so choosing it again is instant.
    private boolean appeared, hidden;
    private long focusUptime, pressUptime;
    private int presses;   // BAAppear presses since the viewer chose Broadcast App

    private void pressAppear() {
        if (web == null || !appearPending || !appearGranted) return;
        appearPending = false;
        appeared = true;
        presses++;
        pressUptime = SystemClock.uptimeMillis();
        long t = SystemClock.uptimeMillis();
        web.dispatchKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0));
        web.dispatchKeyEvent(new KeyEvent(t, t + 60, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, 0));
        Log.i(TAG, "BAAppear");
    }
    boolean focused() { return web != null && focused; }

    /** The first HELD entry page that the policy admits, or null. */
    private volatile BroadcastApps packages;

    void setPackages(BroadcastApps p) { packages = p; }

    static String entryFor(Guide.Station s) {
        if (s == null) return null;
        for (String u : s.apps) {
            URI uri = parse(u);
            if (uri != null && "https".equals(uri.getScheme()) && uri.getHost() != null && !Internet.drm(uri)
                    && !privateLiteral(uri.getHost())) return u;
        }
        return null;
    }

    /** A stable A/344 service identifier: the USBD globalServiceID when signaled. */
    static String serviceId(Channel c, Guide.Station s) {
        if (s != null && !s.globalId.isEmpty()) return s.globalId;
        return String.format(Locale.US, "tag:x1tv,2026:%d:%d", c.tsid, c.number);
    }

    @SuppressLint("SetJavaScriptEnabled")
    void start(Channel c, String entry, String serviceId) {
        stop(null);
        connected = appearGranted = appearPending = appeared = hidden = false;
        if (entry == null || (!Internet.INSTANCE.enabled && !BroadcastApps.local(entry))) return;
        channel = c;
        snapshot = new Snapshot(serviceId, c.numberLabel(), c.name, entry);
        String token = token();
        try {
            server = new Server(token);
        } catch (IOException e) {
            Log.w(TAG, "app server", e);
            return;
        }
        web = new WebView(getContext());
        web.setBackgroundColor(Color.TRANSPARENT);
        // A running app takes the remote only when chosen (Broadcast App); until then the
        // receiver keeps every key, so the WebView can't take focus on its own.
        web.setFocusable(false);
        web.setFocusableInTouchMode(false);
        setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setGeolocationEnabled(false);
        s.setSupportMultipleWindows(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setUserAgentString(s.getUserAgentString() + " ATSC3/A344 X1TV/0.5");
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false);
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new WebChromeClient() {
            // Pages put a <video> element behind their UI; WebView would draw its grey "play"
            // poster there, over live TV. Nothing instead.
            @Override public android.graphics.Bitmap getDefaultVideoPoster() {
                return android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888);
            }
            @Override public boolean onConsoleMessage(android.webkit.ConsoleMessage m) {
                Log.i(TAG, "console " + m.messageLevel() + ": " + (m.message().length() > 300 ? m.message().substring(0, 300) + "…" : m.message()));
                return true;
            }
            @Override public void onPermissionRequest(PermissionRequest request) {
                Internet.INSTANCE.app(hostOf(request.getOrigin()), "Denied · " + String.join(", ", request.getResources()));
                request.deny();   // Protected media (Widevine), camera, microphone, MIDI: never.
            }
        });
        try {
            ServiceWorkerController.getInstance().setServiceWorkerClient(new ServiceWorkerClient() {
                @Override public WebResourceResponse shouldInterceptRequest(WebResourceRequest request) {
                    return screen(request.getUrl());
                }
            });
        } catch (RuntimeException ignored) {
        }
        addView(web, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        setVisibility(View.VISIBLE);
        Uri launch = withWsUrl(entry, "ws://127.0.0.1:" + server.port() + "/" + token);
        Log.i(TAG, "launch " + c.numberLabel() + " " + Uri.parse(entry).getHost());
        Internet.INSTANCE.app(Uri.parse(entry).getHost(), "Broadcaster app · " + c.numberLabel() + " " + c.name);
        web.loadUrl(launch.toString());
    }

    /** Gives the app the remote (Back returns it to the receiver). */
    void focus(boolean on) {
        if (web == null) return;
        focused = on;
        appearPending = on && !appeared;
        focusUptime = SystemClock.uptimeMillis();
        pressed.clear();
        presses = 0;
        if (on && hidden) { hidden = false; setVisibility(View.VISIBLE); web.onResume(); }
        setDescendantFocusability(on ? FOCUS_AFTER_DESCENDANTS : FOCUS_BLOCK_DESCENDANTS);
        web.setFocusable(on);
        web.setFocusableInTouchMode(on);
        if (on) { web.requestFocus(); if (appearPending) ui.postDelayed(this::pressAppear, 250); }
        else web.clearFocus();
        if (server != null) server.notifyAll("org.atsc.notify", notice("appVisibility", "visible", on));
    }

    /** Back: the receiver takes the remote and the app leaves the screen, but keeps running. */
    void hide() {
        if (web == null) return;
        focus(false);
        hidden = true;
        setVisibility(View.INVISIBLE);
        web.onPause();   // pauses the page's media and animations while it's put away
    }

    /** Keys while the app has focus; the WebView sees them as the A/344 key codes. */
    boolean key(KeyEvent e) {
        if (web == null) return false;
        // Until X1 TV has brought the app up, the viewer's own OK (the press that chose Broadcast App,
        // or one more while waiting) must not reach it: on top of BAAppear it would select something.
        if (appearPending && SystemClock.uptimeMillis() - focusUptime < 10_000) return true;
        // A release whose press went to TV (the OK that chose Broadcast App) stays with TV.
        if (e.getAction() == KeyEvent.ACTION_DOWN) pressed.add(e.getKeyCode());
        else if (e.getAction() == KeyEvent.ACTION_UP && !pressed.remove(e.getKeyCode())) return true;
        return web.dispatchKeyEvent(e);
    }

    private final java.util.Set<Integer> pressed = new java.util.HashSet<>();

    void stop(String reason) {
        focused = false;
        hidden = appeared = appearPending = false;
        channel = null;
        snapshot = null;
        if (server != null) { server.close(); server = null; }
        if (web != null) {
            WebView w = web;
            web = null;
            removeView(w);
            w.stopLoading();
            w.loadUrl("about:blank");
            w.destroy();
            if (reason != null) host.onAppClosed(reason);
        }
        hostVerdicts.clear();
        hostEntries.clear();
        setVisibility(View.GONE);
    }

    /** The service's real globalServiceID arrived (the SLT): tell the app, which picks its content by it. */
    void updateService(String serviceId) {
        Snapshot old = snapshot;
        if (old == null || old.serviceId.equals(serviceId)) return;
        snapshot = new Snapshot(serviceId, old.channel, old.name, old.entry);
        Log.i(TAG, "service " + serviceId);
        if (server != null) {
            JSONObject p = new JSONObject();
            try { p.put("msgType", "serviceChange").put("service", serviceId); } catch (Exception ignored) {}
            server.notifyAll("org.atsc.notify", p);
        }
    }

    private static JSONObject notice(String type, String key, Object value) {
        JSONObject p = new JSONObject();
        try { p.put("msgType", type).put(key, value); } catch (Exception ignored) {}
        return p;
    }

    private String token() {
        byte[] b = new byte[18];
        random.nextBytes(b);
        return Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
    }

    private static Uri withWsUrl(String entry, String ws) {
        // The fragment (e.g. "#/atsc,…") stays after the query, as the page expects.
        Uri u = Uri.parse(entry);
        return u.buildUpon().appendQueryParameter("wsURL", ws).build();
    }

    // ------------------------------------------------------------ request policy

    private final class Client extends WebViewClient {
        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri u = request.getUrl();
            String scheme = u.getScheme() == null ? "" : u.getScheme();
            // Top-level navigation stays on http(s); intent:, file:, market: and the like never open.
            if (!scheme.equals("https") && !scheme.equals("http")) {
                Internet.INSTANCE.app(u.getHost() == null ? scheme : u.getHost(), "Blocked · " + scheme + " link");
                return true;
            }
            if (BroadcastApps.HOST.equalsIgnoreCase(u.getHost())) return false;   // its own stored pages
            return screen(u) != null;
        }

        @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            return screen(request.getUrl());
        }

        @Override public void onReceivedError(WebView view, WebResourceRequest request, android.webkit.WebResourceError error) {
            if (request.isForMainFrame()) Log.w(TAG, "page error " + error.getErrorCode() + " " + error.getDescription());
        }

        @Override public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse response) {
            Log.w(TAG, "http " + response.getStatusCode() + " " + request.getUrl().getHost() + request.getUrl().getPath());
        }

        @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            ui.post(() -> stop("The broadcaster app stopped."));
            return true;
        }
    }

    /** Null to let the request through, or an empty refusal. Runs on WebView worker threads. */
    private WebResourceResponse screen(Uri u) {
        String scheme = u.getScheme() == null ? "" : u.getScheme();
        if (scheme.equals("data") || scheme.equals("blob") || scheme.equals("about")) return null;
        String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.US);
        // An app delivered over the air is served from its stored package, Internet services or not.
        if (host.equals(BroadcastApps.HOST) && packages != null) { count(host, null); return packages.serve(u); }
        String verdict = verdict(u, scheme, host);
        if (verdict == null) { count(host, null); return null; }
        count(host, verdict);
        WebResourceResponse r = new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
        r.setStatusCodeAndReasonPhrase(403, "Forbidden");
        return r;
    }

    private String verdict(Uri u, String scheme, String host) {
        if (!Internet.INSTANCE.enabled) return "Offline";
        if (!scheme.equals("https") && !scheme.equals("http")) return "Blocked · " + scheme;
        URI uri = parse(u.toString());
        if (uri == null || host.isEmpty()) return "Blocked · invalid address";
        if (Internet.drm(uri)) return "Blocked · DRM stays offline";
        if (host.matches(".*(analytics|doubleclick|adservice|telemetry|metrics).*")) return "Blocked · possible analytics";
        if (!publicHost(host)) return "Blocked · local network";
        return null;
    }

    private void count(String host, String blocked) {
        String key = host + (blocked == null ? "" : "\n" + blocked);
        Internet.Entry e;
        synchronized (hostEntries) {
            e = hostEntries.get(key);
            if (e == null) {
                e = Internet.INSTANCE.app(host, blocked == null ? "1 request" : blocked);
                hostEntries.put(key, e);
                e.bytes = 1;
                return;
            }
        }
        e.bytes++;
        e.result = blocked == null ? e.bytes + " requests" : blocked + " · " + e.bytes;
    }

    /** LAN, loopback and link-local are out of bounds, including names that resolve there. */
    private boolean publicHost(String host) {
        synchronized (hostVerdicts) {
            Boolean v = hostVerdicts.get(host);
            if (v != null) return v;
        }
        boolean ok;
        if (host.equals("localhost") || host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home")
                || host.endsWith(".internal") || !host.contains(".")) ok = false;
        else if (privateLiteral(host)) ok = false;
        else {
            try {
                ok = true;
                for (InetAddress a : InetAddress.getAllByName(host)) if (!isPublic(a)) ok = false;
            } catch (IOException | SecurityException unresolved) {
                ok = true;   // The WebView's own lookup fails the same way.
            }
        }
        synchronized (hostVerdicts) { hostVerdicts.put(host, ok); }
        return ok;
    }

    static boolean privateLiteral(String host) {
        String h = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        boolean literal = h.matches("[0-9.]+") || h.contains(":");
        if (!literal) return false;
        try {
            return !isPublic(InetAddress.getByName(h));
        } catch (IOException e) {
            return true;
        }
    }

    static boolean isPublic(InetAddress a) {
        if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress()
                || a.isMulticastAddress()) return false;
        byte[] b = a.getAddress();
        if (b.length == 4) {
            int x = b[0] & 255, y = b[1] & 255;
            if (x == 0 || x == 10 || x == 127 || (x == 100 && y >= 64 && y <= 127) || (x == 169 && y == 254)
                    || (x == 172 && y >= 16 && y <= 31) || (x == 192 && y == 168) || (x == 198 && (y == 18 || y == 19))
                    || x >= 224) return false;
        } else if (b.length == 16) {
            if ((b[0] & 0xfe) == 0xfc) return false;   // fc00::/7 unique local
        }
        return true;
    }

    private static URI parse(String s) {
        try { return URI.create(s); } catch (IllegalArgumentException e) { return null; }
    }

    private static String hostOf(Uri u) { return u == null || u.getHost() == null ? "app" : u.getHost(); }

    // ------------------------------------------------------------ A/344 JSON-RPC over WebSocket

    private final class Server implements Runnable {
        private final ServerSocket socket;
        private final String token;
        private final List<Connection> connections = new ArrayList<>();
        private volatile boolean open = true;

        Server(String token) throws IOException {
            this.token = token;
            socket = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
            Thread t = new Thread(this, "x1-a344");
            t.setDaemon(true);
            t.start();
        }

        int port() { return socket.getLocalPort(); }

        @Override public void run() {
            while (open) {
                try {
                    Socket s = socket.accept();
                    s.setTcpNoDelay(true);
                    Connection c = new Connection(this, s);
                    Thread t = new Thread(c, "x1-a344-conn");
                    t.setDaemon(true);
                    t.start();
                } catch (IOException e) {
                    if (open) Log.w(TAG, "accept", e);
                }
            }
        }

        void close() {
            open = false;
            try { socket.close(); } catch (IOException ignored) {}
            synchronized (connections) {
                for (Connection c : connections) c.close();
                connections.clear();
            }
        }

        void notifyAll(String method, JSONObject params) {
            List<Connection> list;
            synchronized (connections) { list = new ArrayList<>(connections); }
            for (Connection c : list) c.notifyIfSubscribed(method, params);
        }
    }

    private final class Connection implements Runnable {
        private final Server server;
        private final Socket socket;
        private OutputStream out;
        private final Set<String> subscribed = new HashSet<>();

        Connection(Server server, Socket socket) {
            this.server = server;
            this.socket = socket;
        }

        @Override public void run() {
            try {
                socket.setSoTimeout(0);
                InputStream in = socket.getInputStream();
                out = socket.getOutputStream();
                if (!handshake(in)) { Log.w(TAG, "api connection refused"); socket.close(); return; }
                Log.i(TAG, "api connected");
                connected = true;
                ui.post(host::onAppConnected);
                synchronized (server.connections) { server.connections.add(this); }
                ByteArrayOutputStream message = new ByteArrayOutputStream();
                while (server.open) {
                    int b0 = in.read(), b1 = in.read();
                    if (b0 < 0 || b1 < 0) break;
                    int op = b0 & 15;
                    boolean fin = (b0 & 0x80) != 0, masked = (b1 & 0x80) != 0;
                    long len = b1 & 127;
                    if (len == 126) len = (in.read() << 8) | in.read();
                    else if (len == 127) { len = 0; for (int i = 0; i < 8; i++) len = (len << 8) | in.read(); }
                    if (!masked || len > 1 << 20) break;   // Clients always mask; 1 MiB is plenty for JSON-RPC.
                    byte[] mask = readFully(in, 4), data = readFully(in, (int) len);
                    for (int i = 0; i < data.length; i++) data[i] ^= mask[i & 3];
                    if (op == 8) { frame(8, new byte[0]); break; }
                    if (op == 9) { frame(10, data); continue; }
                    if (op == 10) continue;
                    if (op == 1 || op == 0) {
                        message.write(data);
                        if (message.size() > 1 << 20) break;
                        if (fin) {
                            String text = message.toString("UTF-8");
                            message.reset();
                            handle(text);
                        }
                    }
                }
            } catch (IOException ignored) {
            } finally {
                close();
                synchronized (server.connections) { server.connections.remove(this); }
            }
        }

        private boolean handshake(InputStream in) throws IOException {
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int matched = 0;
            while (matched < 4) {
                int b = in.read();
                if (b < 0 || head.size() > 16384) return false;
                head.write(b);
                matched = (b == "\r\n\r\n".charAt(matched)) ? matched + 1 : (b == '\r' ? 1 : 0);
            }
            String[] lines = head.toString("ISO-8859-1").split("\r\n");
            String[] request = lines[0].split(" ");
            if (request.length < 2 || !request[0].equals("GET")) return false;
            String path = request[1];
            String key = null;
            for (String l : lines) {
                int colon = l.indexOf(':');
                if (colon > 0 && l.substring(0, colon).trim().equalsIgnoreCase("Sec-WebSocket-Key")) key = l.substring(colon + 1).trim();
            }
            // Only the page we launched knows the token. Accept "/token" and "/token/atscCmd".
            boolean ok = key != null && (path.equals("/" + server.token) || path.startsWith("/" + server.token + "/")
                    || path.startsWith("/" + server.token + "?"));
            if (!ok) {
                out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                return false;
            }
            String accept;
            try {
                MessageDigest sha = MessageDigest.getInstance("SHA-1");
                accept = Base64.encodeToString(sha.digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                        .getBytes(StandardCharsets.US_ASCII)), Base64.NO_WRAP);
            } catch (Exception e) {
                return false;
            }
            out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return true;
        }

        private byte[] readFully(InputStream in, int n) throws IOException {
            byte[] b = new byte[n];
            for (int at = 0; at < n; ) {
                int r = in.read(b, at, n - at);
                if (r < 0) throw new IOException("closed");
                at += r;
            }
            return b;
        }

        synchronized void frame(int op, byte[] data) throws IOException {
            if (out == null) return;
            out.write(0x80 | op);
            if (data.length < 126) out.write(data.length);
            else if (data.length < 65536) { out.write(126); out.write(data.length >> 8); out.write(data.length & 255); }
            else { out.write(127); for (int i = 7; i >= 0; i--) out.write(i >= 4 ? 0 : (data.length >>> (8 * i)) & 255); }
            out.write(data);
            out.flush();
        }

        void send(JSONObject o) {
            try { frame(1, o.toString().getBytes(StandardCharsets.UTF_8)); } catch (IOException ignored) {}
        }

        void notifyIfSubscribed(String method, JSONObject params) {
            String type = params.optString("msgType");
            synchronized (subscribed) { if (!subscribed.contains(type) && !type.equals("appVisibility")) return; }
            try { send(new JSONObject().put("jsonrpc", "2.0").put("method", method).put("params", params)); } catch (Exception ignored) {}
        }

        void close() {
            try { socket.close(); } catch (IOException ignored) {}
        }

        private void handle(String text) {
            Object id = null;
            try {
                JSONObject req = new JSONObject(text);
                id = req.opt("id");
                String method = req.optString("method");
                JSONObject params = req.optJSONObject("params");
                if (params == null) params = new JSONObject();
                Object result = call(method, params);
                Log.i(TAG, "api " + method + (result instanceof Error ? " → error " + ((Error) result).code : ""));
                if (id == null) return;   // A notification: no reply.
                if (result instanceof Error) {
                    Error e = (Error) result;
                    send(new JSONObject().put("jsonrpc", "2.0").put("id", id)
                            .put("error", new JSONObject().put("code", e.code).put("message", e.message)));
                } else send(new JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result));
            } catch (Exception e) {
                try {
                    send(new JSONObject().put("jsonrpc", "2.0").put("id", id == null ? JSONObject.NULL : id)
                            .put("error", new JSONObject().put("code", -32700).put("message", "Parse error")));
                } catch (Exception ignored) {}
            }
        }

        private Object call(String method, JSONObject p) throws Exception {
            Snapshot s = snapshot;
            if (s == null) return new Error(-32603, "No service");
            switch (method) {
                case "org.atsc.query.deviceInfo":
                    return new JSONObject().put("deviceMake", "DJR Technologies").put("deviceModel", "X1 TV")
                            .put("deviceInput", new JSONObject().put("ArrowUp", 38).put("ArrowDown", 40)
                                    .put("ArrowLeft", 37).put("ArrowRight", 39).put("Select", 13).put("Back", 461)
                                    .put("BAAppear", new JSONObject().put("keycode", 13)))
                            .put("deviceInfo", new JSONObject().put("numberOfTuners", 1).put("yearOfMfr", 2026));
                case "org.atsc.query.service":
                    return new JSONObject().put("service", s.serviceId);
                case "org.atsc.query.languages":
                    String lang = Locale.getDefault().getLanguage();
                    return new JSONObject().put("preferredAudioLang", lang).put("preferredUiLang", lang)
                            .put("preferredCaptionSubtitleLang", lang);
                case "org.atsc.query.cc":
                    return new JSONObject().put("ccEnabled", false);
                case "org.atsc.query.captionDisplay":
                    return new JSONObject().put("msgType", "captionDisplayPrefs");
                case "org.atsc.query.audioAccessibility":
                    return new JSONObject();
                case "org.atsc.query.ratingLevel":
                    return new JSONObject().put("rating", "");
                case "org.atsc.query.baseURI": {
                    // The app context's root: the entry page's origin. Apps join it with
                    // root-relative paths ("/buffalo/appsList.json"), so no trailing slash.
                    Uri e = Uri.parse(s.entry);
                    String port = e.getPort() > 0 ? ":" + e.getPort() : "";
                    return new JSONObject().put("baseURI", e.getScheme() + "://" + e.getHost() + port);
                }
                case "org.atsc.query.alerting":
                    return new JSONObject().put("alertList", new JSONArray());
                case "org.atsc.query.serviceGuideUrls":
                    return new JSONObject().put("urlList", new JSONArray());
                case "org.atsc.query.rmpMediaTime":
                    return new JSONObject().put("currentTime", (SystemClock.elapsedRealtime() - s.startedAt) / 1000.0);
                case "org.atsc.query.signaling":
                    return new JSONObject().put("objectList", new JSONArray());
                case "org.atsc.request.keys": {
                    JSONArray asked = p.optJSONArray("keys"), accepted = new JSONArray();
                    for (int i = 0; asked != null && i < asked.length(); i++) accepted.put(asked.optString(i));
                    if (accepted.toString().contains("\"BAAppear\"")) {
                        // Asking for BAAppear means the app is off screen and waiting to be called
                        // up, as at the start, or after hiding itself (WKBW's does after ~30 s).
                        // Asked again right after a press, it has gone one step (WKBW's: hidden →
                        // waiting → menu) and wants another; asked later, it has put itself away.
                        ui.post(() -> {
                            boolean wasUp = appeared;
                            appeared = false;
                            if (!focused || web == null) return;
                            if (wasUp && SystemClock.uptimeMillis() - pressUptime < 3000 && presses < 3) {
                                appearPending = true;
                                ui.postDelayed(BroadcasterApp.this::pressAppear, 300);
                            } else if (wasUp) host.onAppHidden();
                        });
                        appearGranted = true;
                        ui.postDelayed(BroadcasterApp.this::pressAppear, 400);
                    }
                    return new JSONObject().put("accepted", accepted);
                }
                case "org.atsc.relinquish.keys":
                    return new JSONObject();
                case "org.atsc.subscribe":
                case "org.atsc.unsubscribe": {
                    JSONArray types = p.optJSONArray("msgType"), done = new JSONArray();
                    boolean add = method.endsWith(".subscribe");
                    synchronized (subscribed) {
                        for (int i = 0; types != null && i < types.length(); i++) {
                            String t = types.optString(i);
                            if (t.equals("All")) t = "serviceChange";
                            if (add) subscribed.add(t); else subscribed.remove(t);
                            done.put(types.optString(i));
                        }
                    }
                    return new JSONObject().put("msgType", done);
                }
                case "org.atsc.scale-position": {
                    double scale = p.optDouble("scaleFactor", 100), x = p.optDouble("xPos", 0), y = p.optDouble("yPos", 0);
                    ui.post(() -> { if (snapshot == s) host.onAppScale(scale, x, y); });
                    return new JSONObject();
                }
                case "org.atsc.acquire.service": {
                    String target = p.optString("svcToAcquire");
                    boolean[] ok = new boolean[1];
                    Object lock = new Object();
                    synchronized (lock) {
                        ui.post(() -> { synchronized (lock) { ok[0] = snapshot == s && host.onAppAcquire(target); lock.notifyAll(); } });
                        lock.wait(2000);
                    }
                    return ok[0] ? new JSONObject() : new Error(-6, "Service not found");
                }
                default:
                    // setRMPURL, MPDUrl, xlinkResolution, media streaming and the like: not offered.
                    return new Error(-32601, "Method not found");
            }
        }
    }

    private static final class Error {
        final int code;
        final String message;
        Error(int code, String message) { this.code = code; this.message = message; }
    }
}
