// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import java.net.URI;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLStreamHandler;
import java.util.Arrays;
import java.util.Base64;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

public final class X1TVTest {
    private static void check(boolean ok) { if(!ok) throw new AssertionError(); }

    private static int extract(byte[] bytes, int offset, int length) {
        int v = 0;
        while(length-->0) {
            v = v*2+((bytes[offset/8]>>(7-offset%8))&1);
            offset++;
        }
        return v;
    }
    private static void signal() throws Exception {
        String text=new String(Files.readAllBytes(Paths.get("Tests/rf16-x1.txt")), StandardCharsets.US_ASCII).trim();
        byte[] wire=Base64.getDecoder().decode(text);
        byte[] data=new byte[32+8192];
        int[] m=new int[36];
        m[4]=m[6]=m[10]=m[11]=1;
        m[5]=6;
        m[12]=wire.length-25;
        data[0]=wire[0];
        data[1]=(byte)extract(wire,8,3);
        int start=(data[1]&1)==0?2:5;
        data[start]=(byte)extract(wire,11,8);
        data[start+1]=(byte)extract(wire,19,8);
        data[start+2]=(byte)extract(wire,27,7);
        for(int i=8,offset=34;i<29;i++) {
            int n=i==18?6:8;
            data[i]=(byte)extract(wire,offset,n);
            offset+=n;
        }
        System.arraycopy(wire,25,data,32,m[12]);
        SignalReport s=new SignalReport(m,data);
        for(String[] row:s.physical) System.out.println(Arrays.toString(row));
        for(String[] row:s.pipes) System.out.println(Arrays.toString(row));
        check(text.equals(s.wire)&&s.bsid==2140&&s.pipes.size()==2);
        check(s.pipes.get(0)[1].contains("NUQAM 16")&&s.pipes.get(1)[1].contains("NUQAM 256"));
        for(String[] p:s.pipes) check(p[1].contains("9/15")&&p[1].contains("HTI")&&p[1].contains("LLS"));
        check(s.physical.stream().anyMatch(r->r[1].contains("251.333 ms")));
        data[40]^=1;
        check(new SignalReport(m,data).wire==null);
        m[11]=0;
        check(new SignalReport(m,data).pipes.isEmpty());
        m[10]=0;
        check(new SignalReport(m,data).physical.size()==2);
        m[6]=0;
        check(new SignalReport(m,data).physical.size()==1);
    }

    private static void channels() {
        Channel c=new Channel();
        c.rf=16; c.tsid=2140; c.standard=3; c.category=1;
        for(int id:new int[]{5003,5004,5007}) {
            c.number=id;
            c.setDelivery(3,true);
            check(!c.playable() && c.watchTriplet().equals("15T2140T"+id));
            c.setDelivery(19,false);
            check(!c.playable()&&c.hasWatchTarget());
        }
        c.number=5002; c.setDelivery(11,false);
        check(c.playable() && c.broadcasterApp() && !c.hasWatchTarget());
        c.number=5006; c.setDelivery(5,false);
        check(c.broadband()&&!c.playable()&&!c.hasWatchTarget());
        c.setDelivery(5,true); check(!c.broadband());
        c.number=5010; c.category=3; c.setDelivery(9,false);
        check(c.broadcasterApp()&&!c.playable()&&!c.broadband());
        c.tsid=-1; check(!c.broadcasterApp());
        c.tsid=2140; c.standard=1; check(!c.broadcasterApp()&&!c.hasWatchTarget());
    }

    private static void sources(boolean network) throws Exception {
        Internet log=Internet.INSTANCE;
        String poster="http://tmsimg.com/assets/p27887998_b_v12_aa.jpg?w=240&h=360";
        check(Internet.permitted(URI.create(poster),true));
        for(String address:new String[]{"http://127.0.0.1/x","https://metrics.example.com/x",
                "https://wutv-sbgtv.atsc.stream/other/video-init.mp4",
                "https://wutv-sbgtv.atsc.stream@localhost/t2/video-init.mp4",
                "http://tmsimg.com/assets/../x","http://tmsimg.com/assets/test.jpg?tracker=1"}) {
            check(!Internet.permitted(URI.create(address),false) && !Internet.permitted(URI.create(address),true));
            try {log.get("Test",address,true,10); throw new AssertionError();}
            catch(java.io.IOException expected) {check(expected.getMessage().startsWith("Blocked"));}
        }
        check(log.count()==6 && log.at(1).result.contains("analytics"));
        if(network) {
            byte[] image=log.get("Artwork",poster,true,2097152);
            check((image[0]&255)==255 && (image[1]&255)==216 && log.at(6).bytes==image.length);
        }
        for(int service:new int[]{5006,5009}) {
            java.nio.file.Path local=Paths.get("build/a3out/sls_"+service+"_mpd.mpd");
            byte[] xml=Files.readAllBytes(Files.exists(local) ? local : Paths.get("Tests/"+service+".mpd"));
            LiveDash.Manifest m=new LiveDash.Manifest(xml);
            check(m.duration==2002000000L);
            String epoch=new String(xml,StandardCharsets.UTF_8)
                    .replace(" availabilityStartTime=\"1970-01-01T00:00:00Z\"","")
                    .replace(" start=\"PT0S\"","")
                    .replace("<MPD ","<MPD availabilityStartTime=\"1970-01-01T00:00:00Z\" ")
                    .replace("<Period ","<Period start=\"PT0S\" ");
            LiveDash.Manifest stale=new LiveDash.Manifest(epoch.getBytes(StandardCharsets.UTF_8));
            long origin=stale.tracks[0].last/240+1000*2002;
            check(stale.correction(origin,stale.received)+stale.liveIndex(stale.received)==996);
            check(stale.correction(origin-1000*2002,stale.received)==0);
            check(m.sameWindow(new LiveDash.Manifest(xml,20100)));
            check(m.liveIndex(m.received)==-2 && m.liveIndex(m.received+10*m.duration)==8);
            String fresh=new String(xml,StandardCharsets.UTF_8).replaceAll(" publishTime=\"[^\"]*\"","");
            long before=System.nanoTime();
            LiveDash.Manifest cached=new LiveDash.Manifest(fresh.getBytes(StandardCharsets.UTF_8),20020);
            check(cached.received>=before-20020000000L && cached.liveIndex(System.nanoTime())>=8);
            long pairTime=System.currentTimeMillis();
            for(int kind=0;kind<2;kind++) {
                LiveDash.Track t=m.tracks[kind];
                check(Internet.permitted(URI.create(t.init),false));
                check(Internet.permitted(URI.create(t.url(-2)),false));
                System.out.println(t.init+" "+t.url(-2));
                if(network) {
                    byte[] header=log.get("Init",t.init,false,262144);
                    Files.write(Paths.get("build/"+service+"-"+kind+".init"),header);
                    // These two manifests use UTC epoch, presentationTimeOffset=0.
                    long offset=(pairTime*t.scale/1000-t.last)/t.step-12;
                    byte[] fragment=log.get("Segment",t.url(offset),false,8388608);
                    Files.write(Paths.get("build/"+service+"-"+kind+".m4s"),fragment);
                }
            }
            byte[] protectedXml=new String(xml,StandardCharsets.UTF_8).replace("<Period ", "<ContentProtection/><Period ").getBytes(StandardCharsets.UTF_8);
            try { new LiveDash.Manifest(protectedXml); throw new AssertionError(); }
            catch(java.io.IOException expected) { check(expected.getMessage().contains("clear DASH")); }
        }
        // Broadcast DRM never goes online: license, provisioning and key servers, even on an allowed host.
        for(String address:new String[]{"https://drm-license.a3sa.yottacloud.tv/v1/wv/license?content_id=wgrz_g2_p2_1",
                "https://www.googleapis.com/certificateprovisioning/v1/devicecertificates/create",
                "https://wutv-sbgtv.atsc.stream/t2/video-license.mp4","https://license.widevine.com/getlicense/x"}) {
            check(Internet.drm(URI.create(address)) && !Internet.permitted(URI.create(address),false));
            try {log.get("Test",address,false,10); throw new AssertionError();}
            catch(java.io.IOException expected) {check(expected.getMessage().equals("Blocked · DRM stays offline"));}
        }
        check(!Internet.drm(URI.create("https://wutv-sbgtv.atsc.stream/t2/video-Video1_1-431344898144160.mp4v")));
        check(!Internet.drm(URI.create(poster)));
        System.out.println(log.summary());
    }

    // Never make a real connection from the no-argument test, including on redirects.
    private static void httpAccounting() throws Exception {
        int[] opened={0};
        URL.setURLStreamHandlerFactory(protocol -> new URLStreamHandler() {
            @Override protected HttpURLConnection openConnection(URL url) {
                opened[0]++;
                return new HttpURLConnection(url) {
                    public void connect() {}
                    public void disconnect() {}
                    public boolean usingProxy() { return false; }
                    @Override public int getResponseCode() {
                        if(url.getPath().contains("missing")) return 404;
                        return url.getPath().contains("redirect") ? 302 : 200;
                    }
                    @Override public String getHeaderField(String name) {
                        if(!name.equals("Location")) return null;
                        if(url.getPath().contains("tracking")) return "https://analytics.example.com/?private=1";
                        if(url.getPath().contains("downgrade")) return "http://tmsimg.com/assets/test.jpg";
                        return "/assets/test.jpg?w=240&h=360";
                    }
                    @Override public long getContentLengthLong() { return url.getPath().contains("short") ? 6 : 5; }
                    @Override public int getContentLength() { return (int)getContentLengthLong(); }
                    @Override public java.io.InputStream getInputStream() {
                        return new java.io.ByteArrayInputStream(new byte[5]);
                    }
                };
            }
        });
        Internet log=new Internet();
        String base="https://tmsimg.com/assets/";
        check(log.get("Artwork",base+"redirect.jpg",true,20).length==5);
        check(log.at(0).result.equals("HTTP 302") && log.at(1).address.equals(base+"test.jpg?w=240&h=360"));
        for(String file:new String[]{"redirect_tracking","redirect_downgrade","short","missing","offline"}) {
            log.enabled=!file.equals("offline");
            try { log.get("Artwork",base+file+".jpg",true,20); throw new AssertionError(); }
            catch(java.io.IOException expected) { }
        }
        check(log.count()==9 && opened[0]==6);
        check(log.at(3).address.equals("analytics.example.com") && log.at(3).result.contains("analytics"));
        check(log.at(5).result.startsWith("Blocked") && log.at(8).result.equals("Offline"));
        check(log.at(6).bytes==5 && log.at(6).result.equals("Incomplete response") && log.at(7).result.equals("HTTP 404"));
        log.handoff("7.1");
        check(log.count()==10 && log.summary().equals("6 requests    ·    10 B received    ·    3 blocked"));
        System.out.println("Redirect, partial transfer, offline, analytics and external handoff checks passed");
    }

    // Exercise the actual streaming thread. Slide the captured UTC timeline to today,
    // keeping both track templates, the 60 s window and 2.002 s cadence intact.
    private static void live() throws Exception {
        for(int service:new int[]{5006,5009}) {
            String mpd=new String(Files.readAllBytes(Paths.get("Tests/"+service+".mpd")), StandardCharsets.UTF_8);
            // Tune 10 segments after the previous 30-second manifest cycle.
            long start=(System.currentTimeMillis()*240L/480480-40)*480480;
            String publish=java.time.Instant.ofEpochMilli(System.currentTimeMillis()-20020L).toString();
            mpd=mpd.replaceAll(" t=\"[0-9]+\"", " t=\""+start+"\"")
                    .replace("<MPD ", "<MPD publishTime=\""+publish+"\" ");
            byte[] window=mpd.getBytes(StandardCharsets.UTF_8);
            LiveDash.Manifest expected=new LiveDash.Manifest(window);
            int begin=Internet.INSTANCE.count();
            java.util.concurrent.CountDownLatch latch=new java.util.concurrent.CountDownLatch(3);
            int[] calls={0,0};
            LiveDash live=new LiveDash(new LiveDash.Output(){
                public boolean push(int kind,byte[] init,byte[] data) {
                    if(init.length<256 || data.length<1024) return false;
                    calls[kind]++;
                    if(kind==1) latch.countDown();
                    return true;
                }
                public void status(String text) { System.out.println("Service "+service+" "+text); }
            });
            live.update(window);
            live.start();
            try {
                Thread.sleep(750);
                live.update(window);
                check(latch.await(18, java.util.concurrent.TimeUnit.SECONDS));
            }
            finally { live.stop(); }
            for(int kind=0;kind<=1;kind++) {
                String purpose=kind==0?"Video":"Audio";
                int segments=0;
                for(int i=begin;i<Internet.INSTANCE.count();i++) {
                    Internet.Entry entry=Internet.INSTANCE.at(i);
                    if(!entry.purpose.equals(purpose)||!entry.result.equals("HTTP 200")) continue;
                    check(entry.address.equals(expected.tracks[kind].url(8+segments)));
                    segments++;
                }
                check(segments>=3);
            }
            System.out.println(service+" received "+calls[0]+" video and "+calls[1]+" audio segments");
        }
        System.out.println(Internet.INSTANCE.summary());
    }

    // Broadcaster apps never reach the LAN, loopback or link-local, by literal or by name.
    private static void appPolicy() throws Exception {
        for(String h:new String[]{"192.168.1.20","10.0.0.1","172.20.1.1","127.0.0.1","169.254.1.1","100.64.0.1","[::1]","[fd00::1]","0.0.0.0"})
            check(BroadcasterApp.privateLiteral(h));
        for(String h:new String[]{"8.8.8.8","[2606:4700::1111]","wkbw-atsc3.scrippscloud.com"}) check(!BroadcasterApp.privateLiteral(h));
        check(BroadcasterApp.isPublic(java.net.InetAddress.getByName("52.84.1.1")));
        check(!BroadcasterApp.isPublic(java.net.InetAddress.getByName("192.168.1.10")));
        log("Broadcaster app policy checks passed");
    }
    private static void log(String s) { System.out.println(s); }

    /** A/337 app delivered over the air: a multipart/related package is unpacked and its entry page found. */
    private static void broadcastApps() throws Exception {
        java.io.File root = Files.createTempDirectory("x1apps").toFile();
        BroadcastApps apps = new BroadcastApps(root);
        Guide.Station st = new Guide.Station();
        st.channel = "4.1";
        st.broadcastApps.add(new String[]{"apps/news/package.mpart", "index.html"});
        check(apps.entry(st) == null && !apps.any());
        String pkg = "--b1\r\nContent-Type: text/html\r\nContent-Location: index.html\r\n\r\n<html>hi</html>\r\n"
                + "--b1\r\nContent-Type: application/javascript\r\nContent-Location: js/app.js\r\nContent-Transfer-Encoding: base64\r\n\r\n"
                + Base64.getEncoder().encodeToString("var x=1;".getBytes(StandardCharsets.UTF_8)) + "\r\n"
                + "--b1\r\nContent-Type: text/plain\r\nContent-Location: ../escape.txt\r\n\r\nno\r\n--b1--\r\n";
        // An unrelated file is not a package.
        check(!apps.offer("4.1", st, "esg/sgdu1.xml", "application/xml", "<x/>".getBytes(StandardCharsets.UTF_8)));
        // The FDT type may be cut short: the boundary is read from the body.
        check(apps.offer("4.1", st, "/apps/news/package.mpart", "multipart/related", pkg.getBytes(StandardCharsets.UTF_8)));
        String entry = apps.entry(st);
        check(BroadcastApps.local(entry) && entry.endsWith("/index.html"));
        java.io.File dir = new java.io.File(new java.io.File(root, "4.1"), "apps_news_package.mpart");
        check(new String(Files.readAllBytes(new java.io.File(dir, "js/app.js").toPath()), StandardCharsets.UTF_8).equals("var x=1;"));
        check(!new java.io.File(root, "4.1/escape.txt").exists() && !new java.io.File(dir.getParentFile().getParentFile(), "escape.txt").exists());
        // Internet apps are never local ones.
        check(!BroadcastApps.local("https://apps.example.com/index.html"));
        log("broadcast app package: " + entry);
    }

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.US);
        appPolicy();
        channels(); signal(); broadcastApps(); sources(args.length>0 && args[0].equals("--online"));
        if(args.length>0 && args[0].equals("--live")) live();
        if(args.length==0) httpAccounting();
        System.out.println("X1 TV checks passed");
    }
}
