// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.concurrent.TimeUnit;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

/** Clear HEVC + AC-4 broadband services with over-the-air dynamic DASH signaling. */
final class LiveDash {
    interface Output {
        boolean push(int kind, byte[] header, byte[] segment);
        void status(String text);
    }
    private static Element child(Element parent, String tag) {
        for(Node n=parent.getFirstChild(); n!=null; n=n.getNextSibling())
            if(n instanceof Element && tag.equals(n.getLocalName())) return (Element)n;
        return null;
    }
    private static long number(Element e,String key,long fallback) {
        return e.hasAttribute(key)?Long.parseLong(e.getAttribute(key)):fallback;
    }

    static final class Track {
        final String init, media;
        final long scale, last, step;
        Track(Element period,Element set,Element rep) {
            Element base=child(rep,"BaseURL");
            if(base==null) base=child(set,"BaseURL");
            if(base==null) base=child(period,"BaseURL");
            Element t=child(rep,"SegmentTemplate");
            if(t==null) t=child(set,"SegmentTemplate");
            if(base==null||t==null||child(t,"SegmentTimeline")==null) throw new IllegalArgumentException();
            String id=rep.getAttribute("id");
            if(!id.matches("[a-zA-Z0-9_-]{1,64}")) throw new IllegalArgumentException();
            String prefix=base.getTextContent().trim();
            init=prefix+t.getAttribute("initialization").replace("$RepresentationID$",id);
            media=prefix+t.getAttribute("media").replace("$RepresentationID$",id);
            if(!media.contains("$Time$")) throw new IllegalArgumentException();
            scale=number(t,"timescale",1);
            long at=0,duration=0;
            for(Node n=child(t,"SegmentTimeline").getFirstChild();n!=null;n=n.getNextSibling()) {
                if(!(n instanceof Element)||!"S".equals(n.getLocalName())) continue;
                Element s=(Element)n;
                at=number(s,"t",at);
                duration=number(s,"d",0);
                long repeat=number(s,"r",0);
                if(at<0||repeat<0||repeat>4096||scale<1||scale>100000000||duration<=0
                        || duration*1.0/scale<0.2 || duration*1.0/scale>10) throw new IllegalArgumentException();
                at=Math.addExact(at,Math.multiplyExact(repeat+1,duration));
            }
            if(duration==0) throw new IllegalArgumentException();
            last=at-duration;
            step=duration;
        }
        String url(long index) { return media.replace("$Time$",String.valueOf(last+step*index)); }
    }
    static final class Manifest {
        final Track[] tracks=new Track[2];
        final long received, duration;
        final boolean utc;
        Manifest(byte[] data) throws Exception {
            this(data,0);
        }
        Manifest(byte[] data,long cachedMillis) throws Exception {
            long now=System.nanoTime();
            if(data.length>256*1024) throw new IOException("Manifest too large");
            String xml=new String(data,StandardCharsets.UTF_8);
            if(xml.contains("<!DOCTYPE")||xml.contains("<!ENTITY")) throw new IOException("External DTD");
            DocumentBuilderFactory f=DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setExpandEntityReferences(false);
            Element root=f.newDocumentBuilder().parse(new InputSource(new StringReader(xml))).getDocumentElement();
            if(!"MPD".equals(root.getLocalName()) || !"dynamic".equals(root.getAttribute("type"))
                    ||root.getElementsByTagNameNS("*","ContentProtection").getLength()!=0) throw new IOException("Not clear DASH");
            // RF 16 repeats a 60 s window about every 30 s. A receiver can join
            // anywhere in that interval. Use publishTime only with a plausible
            // clock, then advance from a monotonic anchor during playback.
            long ageMillis=Math.max(0,cachedMillis);
            if(root.hasAttribute("publishTime")) {
                try {
                    long published=Instant.parse(root.getAttribute("publishTime")).toEpochMilli();
                    long age=System.currentTimeMillis()-published;
                    if(age>=0 && age<60000) ageMillis=Math.max(ageMillis,age);
                } catch(DateTimeParseException | ArithmeticException ignored) { }
            }
            received=now-TimeUnit.MILLISECONDS.toNanos(ageMillis);
            Element period=child(root,"Period");
            if(period==null) throw new IOException("Missing period");
            utc="1970-01-01T00:00:00Z".equals(root.getAttribute("availabilityStartTime"))
                    && "PT0S".equals(period.getAttribute("start")) && !xml.contains("presentationTimeOffset=");
            for(Node n=period.getFirstChild();n!=null;n=n.getNextSibling()) {
                if(!(n instanceof Element)||!"AdaptationSet".equals(n.getLocalName())) continue;
                Element set=(Element)n;
                int kind="video".equals(set.getAttribute("contentType"))?0:"audio".equals(set.getAttribute("contentType"))?1:-1;
                if(kind<0 || tracks[kind]!=null) continue;
                Element best=null;
                for(Node r=n.getFirstChild();r!=null;r=r.getNextSibling()) {
                    if(!(r instanceof Element)||!"Representation".equals(r.getLocalName())) continue;
                    Element rep=(Element)r;
                    String codec=rep.getAttribute("codecs");
                    if(kind==0?!codec.startsWith("hev1")&&!codec.startsWith("hvc1"):!codec.startsWith("ac-4")) continue;
                    if(best==null||number(rep,"bandwidth",0)>number(best,"bandwidth",0)) best=rep;
                }
                if(best!=null) tracks[kind]=new Track(period,set,best);
            }
            Track video=tracks[0],audio=tracks[1];
            if(video==null||audio==null||video.step!=audio.step||video.scale!=audio.scale||video.last!=audio.last)
                throw new IOException("Unsupported A/V timeline");
            duration=video.step*1000000000L/video.scale;
        }
        boolean sameWindow(Manifest other) {
            if(other==null || utc!=other.utc) return false;
            for(int i=0;i<2;i++) {
                Track a=tracks[i], b=other.tracks[i];
                if(a.last!=b.last || a.step!=b.step || a.scale!=b.scale ||
                        !a.init.equals(b.init) || !a.media.equals(b.media)) return false;
            }
            return true;
        }
        long liveIndex(long now) { return (now-received)/duration-2; }

        // Some stations cycle a stale MPD while the origin continues publishing
        // on the same UTC grid. Keep the exact representation and $Time$ phase.
        long correction(long serverMillis,long now) {
            Track v=tracks[0];
            if(!utc || serverMillis<=0 || v.last/v.scale<1262304000L) return 0;
            long utcIndex=(serverMillis/1000*v.scale + serverMillis%1000*v.scale/1000-v.last)/v.step;
            long delta=utcIndex-liveIndex(now);
            return delta*duration>TimeUnit.SECONDS.toNanos(60) ? delta-4 : 0;
        }
    }

    private final Output output;
    private final Thread thread;
    private volatile Manifest current;
    private volatile long announced;
    private volatile String videoPeer="", audioPeer="";
    String peer() {
        String video=videoPeer, audio=audioPeer;
        if(video.isEmpty()) return audio;
        return audio.isEmpty() || video.equals(audio) ? video : "V "+video+"\nA "+audio;
    }
    LiveDash(Output output) {
        this.output=output;
        thread=new Thread(this::stream,"x1-broadband");
    }
    void start() { thread.start(); }
    void stop() { thread.interrupt(); }
    void update(byte[] data) { update(data,0); }
    void update(byte[] data,long cachedMillis) {
        try {
            Manifest next=new Manifest(data,cachedMillis);
            announced=System.nanoTime()-TimeUnit.MILLISECONDS.toNanos(cachedMillis);
            if(!next.sameWindow(current)) current=next;
        }
        catch(Exception unsupported) { current=null; output.status("Unsupported or protected DASH manifest"); }
    }
    private void stream() {
        Internet.MediaConnection connection=new Internet.MediaConnection();
        String[] init=new String[2];
        byte[][] headers=new byte[2][];
        long last=-1, deadline=0;
        Manifest window=null;
        long correction=0;
        int failures=0;
        try {
            while(!Thread.currentThread().isInterrupted()) {
                Manifest m=current;
                long now=System.nanoTime();
                if(m==null||now-announced>TimeUnit.SECONDS.toNanos(65)) {
                    if(m!=null) output.status("Waiting for an updated broadcast manifest");
                    Thread.sleep(500);
                    continue;
                }
                Track video=m.tracks[0];
                if(window!=m) {
                    window=m;
                    correction=0;
                    if(init[0]!=null && m.utc) correction=m.correction(System.currentTimeMillis(),now);
                }
                long live=m.liveIndex(now)+correction;
                long index=last<0?live:Math.max(live-2,(last-video.last)/video.step+1);
                if(index>live+1) { Thread.sleep(150); continue; }
                try {
                    byte[][] payload=new byte[2][];
                    for(int i=0;i<2;i++) {
                        if(Thread.interrupted()) return;
                        Track t=m.tracks[i];
                        if(!t.init.equals(init[i])) {
                            headers[i]=Internet.INSTANCE.get(i==0?"Video init":"Audio init",t.init,false,262144,connection);
                            init[i]=t.init;
                            if(i==0 && last<0 && m.utc) {
                                long origin=connection.serverDate;
                                long local=System.currentTimeMillis();
                                if(origin<=0 || Math.abs(local-origin)>120000L) origin=local;
                                now=System.nanoTime();
                                correction=m.correction(origin,now);
                                index=m.liveIndex(now)+correction;
                            }
                        }
                        payload[i]=Internet.INSTANCE.get(i==0?"Video":"Audio",t.url(index),false,8388608,connection);
                        if(i==0) videoPeer=connection.peer;
                        else audioPeer=connection.peer;
                    }
                    if(Thread.interrupted()) return;
                    if(current==null) continue;
                    for(int i=0;i<2;i++) if(!output.push(i,headers[i],payload[i])) throw new IOException("No media");
                    last=video.last+index*video.step;
                    failures=0;
                    // Fetch one pair ahead, then pace at the announced duration.
                    long end=System.nanoTime();
                    if(deadline==0 || end-deadline>m.duration) deadline=end;
                    else deadline+=m.duration;
                    if(deadline>end) TimeUnit.NANOSECONDS.sleep(deadline-end);
                } catch(IOException e) {
                    if(Thread.currentThread().isInterrupted()) return;
                    output.status("Internet video · "+e.getMessage());
                    if(e.getMessage()!=null && e.getMessage().startsWith("Blocked")) return;
                    last=-1;
                    deadline=0;
                    Thread.sleep(Math.min(8000,1000L<<Math.min(3,failures++)));
                }
            }
        } catch(InterruptedException done) { Thread.currentThread().interrupt(); }
    }
}
