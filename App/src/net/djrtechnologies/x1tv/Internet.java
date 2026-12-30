// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.Socket;
import java.net.InetAddress;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** One HTTP entry per hop. Internet traffic is opt-in by selecting a program or service. */
final class Internet {
    static final Internet INSTANCE = new Internet();
    static final class Entry {
        final long start = System.currentTimeMillis();
        final String purpose, address;
        volatile String result = "Loading";
        volatile int bytes;
        volatile String peer="";
        Entry(String purpose, String address) {
            this.purpose = purpose;
            this.address = address;
        }
    }
    private final List<Entry> entries = new ArrayList<>();
    private long received;
    private int attempted, denied;
    volatile boolean enabled = true;

    synchronized int count() { return entries.size(); }
    synchronized Entry at(int index) { return entries.get(index); }
    synchronized String summary() {
        return String.format(Locale.US, "%,d requests    ·    %,d B received    ·    %,d blocked", attempted, received, denied);
    }
    /** A broadcaster app's traffic, one entry per host (the WebView fetches; this only records). */
    synchronized Entry app(String host, String result) {
        Entry entry = new Entry("Broadcaster app", host == null ? "app" : host);
        entry.result = result;
        entries.add(entry);
        if (result.startsWith("Blocked") || result.startsWith("Denied")) denied++; else attempted++;
        return entry;
    }
    synchronized void handoff(String channel) {
        Entry entry = new Entry("GTMedia",channel);
        entry.result = "External player · traffic unavailable";
        entries.add(entry);
    }
    // RF metadata is untrusted. No LAN targets, third-party analytics, JS, cookies,
    // nonstandard ports or arbitrary URLs from the guide. Recheck redirects too.
    static boolean permitted(URI uri, boolean image) {
        if (uri == null || uri.getHost()==null || uri.getUserInfo()!=null || uri.getPort()!=-1
                || uri.getFragment()!=null || uri.getRawPath()==null) return false;
        if (drm(uri)) return false;
        String path = uri.getRawPath(), host = uri.getHost().toLowerCase(Locale.US);
        if (image) {
            String q = uri.getRawQuery();
            return ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                    && host.equals("tmsimg.com") && path.matches("/assets/[A-Za-z0-9_-]+[.](jpg|png|jpeg|webp)")
                    && (q == null || q.matches("[wh]=[0-9]{1,4}(&[wh]=[0-9]{1,4})?"));
        }
        return "https".equals(uri.getScheme()) && host.equals("wutv-sbgtv.atsc.stream")
                && uri.getRawQuery()==null && path.matches("/(t2|pickleball)/(video|a0)-[A-Za-z0-9_-]+[.]mp4[va]?");
    }
    // Broadcast DRM is offline only: never a license, provisioning or key server, whatever
    // the allow list later admits. Checked ahead of it for every hop, redirects included.
    private static final String DRM = ".*(drm|licen[cs]e|widevine|provision|a3sa|keyserver|keydelivery|wvproxy|playready|fairplay|certificateprovisioning).*";
    static boolean drm(URI uri) {
        if (uri == null) return false;
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.US);
        String rest = ((uri.getRawPath() == null ? "" : uri.getRawPath()) + "?" + (uri.getRawQuery() == null ? "" : uri.getRawQuery())).toLowerCase(Locale.US);
        return host.matches(DRM) || rest.matches(DRM);
    }
    static String blockedReason(String host) {
        if (host != null && host.toLowerCase(Locale.US).matches(DRM)) return "Blocked · DRM stays offline";
        return host != null && host.toLowerCase(Locale.US).matches(".*(analytics|doubleclick|adservice|telemetry|metrics).*")
                ? "Blocked · possible analytics" : "Blocked · outside service list";
    }
    // One instance per serial media fetcher. Observe sockets opened by the
    // platform without changing certificate checks or doing extra DNS lookups.
    static final class MediaConnection extends SSLSocketFactory {
        private final SSLSocketFactory tls=HttpsURLConnection.getDefaultSSLSocketFactory();
        private Socket last;
        volatile String peer="";
        long serverDate;
        private Socket record(Socket socket) { last=socket; return socket; }
        @Override public String[] getDefaultCipherSuites() { return tls.getDefaultCipherSuites(); }
        @Override public String[] getSupportedCipherSuites() { return tls.getSupportedCipherSuites(); }
        @Override public Socket createSocket() throws IOException { return record(tls.createSocket()); }
        @Override public Socket createSocket(Socket s,String h,int p,boolean close) throws IOException {
            return record(tls.createSocket(s,h,p,close));
        }
        @Override public Socket createSocket(String h,int p) throws IOException { return record(tls.createSocket(h,p)); }
        @Override public Socket createSocket(InetAddress h,int p) throws IOException { return record(tls.createSocket(h,p)); }
        @Override public Socket createSocket(String h,int p,InetAddress a,int b) throws IOException {
            return record(tls.createSocket(h,p,a,b));
        }
        @Override public Socket createSocket(InetAddress h,int p,InetAddress a,int b) throws IOException {
            return record(tls.createSocket(h,p,a,b));
        }
        void connected(HttpsURLConnection c) {
            serverDate=c.getDate();
            if(last==null || last.getInetAddress()==null) return;
            String address=last.getInetAddress().getHostAddress();
            peer=(address.contains(":")?"["+address+"]":address)+":"+last.getPort();
        }
    }
    byte[] get(String purpose, String address, boolean image, int limit) throws IOException {
        return get(purpose,address,image,limit,null);
    }
    byte[] get(String purpose, String address, boolean image, int limit, MediaConnection media) throws IOException {
        boolean requireTLS = !image;
        for (int hop=0; hop<=2; hop++) {
            if(Thread.currentThread().isInterrupted()) throw new IOException("Cancelled");
            URI uri;
            try { uri = URI.create(address); } catch (IllegalArgumentException invalid) { uri=null; }
            String host=uri==null ? null : uri.getHost();
            boolean online=enabled;
            boolean allowed=online && permitted(uri,image) && (!requireTLS || "https".equals(uri.getScheme()));
            // Only approved paths and numeric image dimensions can appear in full.
            String display = allowed ? uri.toASCIIString() : host==null ? "Invalid address" : host;
            Entry entry=new Entry(purpose,display);
            synchronized (this) {
                entries.add(entry);
                if (allowed) attempted++; else denied++;
            }
            if(!allowed) {
                entry.result=!online?"Offline":drm(uri)?"Blocked · DRM stays offline":blockedReason(host);
                throw new IOException(entry.result);
            }
            requireTLS = "https".equals(uri.getScheme());
            HttpURLConnection c=null;
            try {
                c=(HttpURLConnection)uri.toURL().openConnection();
                if(media!=null) ((HttpsURLConnection)c).setSSLSocketFactory(media);
                c.setInstanceFollowRedirects(false);
                c.setUseCaches(false);
                c.setConnectTimeout(3500);
                c.setReadTimeout(4500);
                c.setRequestProperty("Accept-Encoding","identity");
                c.setRequestProperty("User-Agent","X1TV/0.3");
                int code=c.getResponseCode();
                if(media!=null) {
                    media.connected((HttpsURLConnection)c);
                    entry.peer=media.peer;
                }
                entry.result="HTTP "+code;
                if(code>=300 && code<400 && hop<2 && c.getHeaderField("Location")!=null) {
                    address=uri.resolve(c.getHeaderField("Location")).toASCIIString();
                    continue;
                }
                if(code!=200) throw new IOException(entry.result);
                entry.result="Receiving";
                if(c.getContentLengthLong()>limit) throw new IOException("Response too large");
                ByteArrayOutputStream out=new ByteArrayOutputStream(Math.max(4096,c.getContentLength()));
                try(InputStream in=c.getInputStream()) {
                    byte[] buf=new byte[32768];
                    int n;
                    while((n=in.read(buf))!=-1) {
                        entry.bytes+=n;
                        synchronized(this) { received+=n; }
                        if(entry.bytes>limit) throw new IOException("Response too large");
                        if(!enabled || Thread.currentThread().isInterrupted()) throw new IOException("Cancelled");
                        out.write(buf,0,n);
                    }
                }
                if (entry.bytes == 0 || (c.getContentLengthLong()>=0 && entry.bytes!=c.getContentLengthLong()))
                    throw new IOException("Incomplete response");
                entry.result="HTTP 200";
                return out.toByteArray();
            } catch (IOException | IllegalArgumentException problem) {
                if(entry.result.equals("Loading") || entry.result.equals("Receiving")) {
                    String message=problem.getMessage();
                    entry.result="Cancelled".equals(message) || "Incomplete response".equals(message)
                            || "Response too large".equals(message) ? message : problem.getClass().getSimpleName();
                }
                throw new IOException(entry.result,problem);
            } finally {
                if(c!=null) c.disconnect();
            }
        }
        throw new IOException("Redirect limit");
    }
}
