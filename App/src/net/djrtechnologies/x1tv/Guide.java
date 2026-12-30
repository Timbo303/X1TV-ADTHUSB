// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.content.Context;
import android.util.Log;
import android.util.Xml;
import java.io.File;
import java.io.FileOutputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

/**
 * Program guide built from what the antenna delivers: the ATSC 3.0 ESG (OMA BCAST
 * Service/Content/Schedule fragments, station logos as PNG files) and ATSC 1.0 PSIP
 * EIT/ETT. Internet listings (DASH BaseURLs, broadcaster app URLs, program artwork URLs) are
 * recorded but never fetched while the app is offline. Stored in files/guide/.
 */
final class Guide {
    private static final String TAG = "X1Guide";
    private static final long NTP_TO_UNIX = 2208988800L;

    static final class Program {
        String channel = "", title = "", description = "", genre = "", rating = "", image = "", source = "";
        String id = "";           // ESG content id (carries the Gracenote program id), "" for PSIP
        long start, end;          // Unix seconds
        boolean cc;

        JSONObject toJson() throws Exception {
            return new JSONObject().put("c", channel).put("t", title).put("d", description).put("g", genre)
                    .put("r", rating).put("i", image).put("s", source).put("b", start).put("e", end).put("cc", cc).put("id", id);
        }

        static Program fromJson(JSONObject j) {
            Program p = new Program();
            p.channel = j.optString("c"); p.title = j.optString("t"); p.description = j.optString("d");
            p.genre = j.optString("g"); p.rating = j.optString("r"); p.image = j.optString("i");
            p.source = j.optString("s"); p.start = j.optLong("b"); p.end = j.optLong("e"); p.cc = j.optBoolean("cc");
            p.id = j.optString("id");
            return p;
        }
    }

    /** What the broadcast says about one channel beyond its schedule. */
    static final class Station {
        String channel = "", name = "", logo = "";     // logo: file in guide/img
        final List<String> internet = new ArrayList<>();   // DASH servers and app pages
        final List<String> apps = new ArrayList<>();       // HELD broadband entry pages only
        // HELD apps delivered over the air: {bcastEntryPackageUrl, bcastEntryPageUrl}. These need no internet.
        final List<String[]> broadcastApps = new ArrayList<>();
        String globalId = "";                              // USBD globalServiceID

        JSONObject toJson() throws Exception {
            JSONArray a = new JSONArray(), b = new JSONArray();
            for (String s : internet) a.put(s);
            for (String s : apps) b.put(s);
            JSONArray p = new JSONArray();
            for (String[] x : broadcastApps) p.put(new JSONArray().put(x[0]).put(x[1]));
            return new JSONObject().put("c", channel).put("n", name).put("l", logo).put("u", a).put("a", b).put("g", globalId)
                    .put("p", p);
        }

        static Station fromJson(JSONObject j) {
            Station s = new Station();
            s.channel = j.optString("c"); s.name = j.optString("n"); s.logo = j.optString("l");
            JSONArray a = j.optJSONArray("u");
            for (int i = 0; a != null && i < a.length(); i++) s.internet.add(a.optString(i));
            JSONArray b = j.optJSONArray("a");
            for (int i = 0; b != null && i < b.length(); i++) s.apps.add(b.optString(i));
            s.globalId = j.optString("g");
            JSONArray p = j.optJSONArray("p");
            for (int i = 0; p != null && i < p.length(); i++) {
                JSONArray x = p.optJSONArray(i);
                if (x != null) s.broadcastApps.add(new String[]{x.optString(0), x.optString(1)});
            }
            return s;
        }
    }

    interface Listener { void onGuideChanged(); }

    private final File dir, images;
    private final Map<String, Station> stations = new HashMap<>();             // by "major.minor"
    private final Map<String, List<Program>> esg = new HashMap<>(), psip = new HashMap<>();
    // ESG fragments by id, joined into programs whenever any of them changes.
    private final Map<String, String[]> esgServices = new HashMap<>();         // id -> {channel, name, icon}
    private final Map<String, JSONObject> esgContent = new HashMap<>();
    private final Map<String, List<long[]>> esgSchedule = new HashMap<>();      // service id -> windows
    private final Map<String, List<String>> esgScheduleRefs = new HashMap<>();
    private final Map<String, String> ettText = new HashMap<>();              // tsid/source/event -> text
    private final Map<String, String> serviceChannels = new HashMap<>();      // "rf/service" -> channel
    private boolean dirty;
    private long savedAt;

    Guide(Context context) {
        dir = new File(context.getFilesDir(), "guide");
        images = new File(dir, "img");
        images.mkdirs();
        load();
    }

    File image(String name) { return name.isEmpty() ? null : new File(images, name); }

    /**
     * The ATSC 3.0 service's station record (ESG name and logo, SLS internet listings). An ATSC 1.0
     * channel with the same number is a different service and never borrows it.
     */
    synchronized Station station(String channel, boolean atsc3) { return atsc3 ? stations.get(channel) : null; }

    /** The channel an ATSC 3.0 service's files belong to, or null. */
    synchronized String channelFor(int rf, int service) { return serviceChannels.get(rf + "/" + service); }

    /** Lets SLS files (keyed by ATSC 3.0 service id) be filed under their channel. */
    synchronized void mapService(int rf, int service, String channel) { serviceChannels.put(rf + "/" + service, channel); }

    /**
     * Programs for a channel ("major.minor") overlapping [from, to). An ATSC 3.0 channel uses its ESG,
     * then the simulcast's PSIP; an ATSC 1.0 channel uses only its own PSIP, never the 3.0 ESG.
     */
    synchronized List<Program> programs(String channel, boolean atsc3, long from, long to) {
        List<Program> source = atsc3 ? esg.get(channel) : null;
        if (source == null || source.isEmpty() || source.get(source.size() - 1).end < from) source = psip.get(channel);
        List<Program> out = new ArrayList<>();
        if (source == null) return out;
        List<Program> extra = atsc3 && source == esg.get(channel) ? psip.get(channel) : null;
        for (Program p : source) {
            if (p.end <= from || p.start >= to) continue;
            // An ATSC 1.0 simulcast's PSIP often adds the rating, captions and a longer description.
            if (extra != null && (p.rating.isEmpty() || !p.cc || p.description.isEmpty()))
                for (Program x : extra) {
                    if (x.start != p.start) continue;
                    if (p.rating.isEmpty()) p.rating = x.rating;
                    p.cc |= x.cc;
                    if (p.description.isEmpty()) p.description = x.description;
                    if (p.genre.isEmpty()) p.genre = x.genre;
                    break;
                }
            out.add(p);
        }
        return out;
    }

    synchronized Program now(String channel, boolean atsc3, long at) {
        List<Program> l = programs(channel, atsc3, at, at + 1);
        return l.isEmpty() ? null : l.get(0);
    }

    synchronized Program next(String channel, boolean atsc3, long at) {
        Program now = now(channel, atsc3, at);
        long from = now != null ? now.end : at;
        List<Program> l = programs(channel, atsc3, from, from + 12 * 3600);
        for (Program p : l) if (p.start >= from) return p;
        return null;
    }

    synchronized boolean isEmpty() { return esg.isEmpty() && psip.isEmpty(); }

    // ------------------------------------------------------------------ ingest

    /** One file from Engine.nextObject(). Returns true if the guide changed. */
    synchronized boolean ingest(int rf, int service, String name, String type, byte[] data) {
        try {
            if (name.startsWith("psip/")) return psip(new JSONObject(new String(data, StandardCharsets.UTF_8)));
            if (name.startsWith("file/")) {
                String file = name.substring(name.indexOf('/', 5) + 1);
                if (file.endsWith(".png") || file.endsWith(".jpg") || type.startsWith("image/")) return saveImage(file, data);
                if (type.contains("sgdu") || file.startsWith("sgdu")) return sgdu(data);
                return false;
            }
            if (name.startsWith("sls/")) return sls(rf, service, name, new String(data, StandardCharsets.UTF_8));
            if (name.equals("lls/1")) return slt(rf, new String(data, StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "guide file " + name + ": " + e);
        }
        return false;
    }

    private boolean saveImage(String file, byte[] data) throws Exception {
        String clean = file.replaceAll("[^A-Za-z0-9._-]", "_");
        File f = new File(images, clean);
        if (f.exists() && f.length() == data.length) return false;
        File tmp = new File(images, clean + ".tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(data); }
        if (!tmp.renameTo(f)) tmp.delete();
        Log.i(TAG, "image " + clean + " " + data.length + " B");
        return true;
    }

    // Internet listings from service signaling: DASH servers (MPD BaseURL) and broadcaster
    // application entry pages (HELD bbandEntryPageUrl).
    private boolean sls(int rf, int service, String name, String text) {
        String channel = serviceChannels.get(rf + "/" + service);
        if (channel == null) return false;
        List<String> urls = new ArrayList<>(), apps = new ArrayList<>();
        if (name.endsWith(".mpd") || text.contains("<MPD")) urls.addAll(between(text, "<BaseURL>", "<"));
        if (text.contains("HTMLEntryPackage")) apps.addAll(between(text, "bbandEntryPageUrl=\"", "\""));
        urls.addAll(apps);
        boolean changed = false;
        Station s = stationFor(channel);
        for (String u : apps) {
            u = u.trim().replace("&amp;", "&");
            if (!u.startsWith("http") || s.apps.contains(u)) continue;
            s.apps.add(u);
            changed = true;
        }
        if (text.contains("UserServiceDescription")) {
            for (String g : between(text, "globalServiceID=\"", "\""))
                if (!g.isEmpty() && !g.equals(s.globalId)) { s.globalId = g.trim(); changed = true; break; }
        }
        // A/337: an entry package may instead come over the air, as a ROUTE file of the service.
        if (text.contains("HTMLEntryPackage")) {
            for (String tag : between(text, "<HTMLEntryPackage", ">")) {
                List<String> pkg = between(tag, "bcastEntryPackageUrl=\"", "\""), page = between(tag, "bcastEntryPageUrl=\"", "\"");
                if (pkg.isEmpty() || pkg.get(0).trim().isEmpty()) continue;
                String[] app = {pkg.get(0).trim().replace("&amp;", "&"), page.isEmpty() ? "" : page.get(0).trim().replace("&amp;", "&")};
                boolean known = false;
                for (String[] x : s.broadcastApps) known |= x[0].equals(app[0]) && x[1].equals(app[1]);
                if (!known) { s.broadcastApps.add(app); changed = true; }
            }
        }
        for (String u : urls) {
            u = u.trim().replace("&amp;", "&");
            if (!u.startsWith("http") || s.internet.contains(u)) continue;
            s.internet.add(u);
            changed = true;
        }
        if (changed) dirty = true;
        return changed;
    }

    // The SLT's globalServiceID per service: broadcaster apps (A/344) key their configuration on it.
    private boolean slt(int rf, String text) {
        boolean changed = false;
        for (int at = text.indexOf("<Service "); at >= 0; at = text.indexOf("<Service ", at + 1)) {
            int end = text.indexOf('>', at);
            if (end < 0) break;
            String tag = text.substring(at, end);
            String id = attribute(tag, "serviceId"), global = attribute(tag, "globalServiceID");
            if (id.isEmpty() || global.isEmpty()) continue;
            String channel = serviceChannels.get(rf + "/" + id);
            if (channel == null) continue;
            Station s = stationFor(channel);
            if (!global.equals(s.globalId)) { s.globalId = global; changed = true; }
        }
        if (changed) dirty = true;
        return changed;
    }

    private static String attribute(String tag, String name) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\b" + name + "=\"([^\"]*)\"").matcher(tag);
        return m.find() ? m.group(1).trim().replace("&amp;", "&") : "";
    }

    private static List<String> between(String text, String open, String close) {
        List<String> out = new ArrayList<>();
        for (int at = text.indexOf(open); at >= 0; at = text.indexOf(open, at + 1)) {
            int end = text.indexOf(close, at + open.length());
            if (end > 0) out.add(text.substring(at + open.length(), end));
        }
        return out;
    }

    private Station stationFor(String channel) {
        Station s = stations.get(channel);
        if (s == null) { s = new Station(); s.channel = channel; stations.put(channel, s); }
        return s;
    }

    // ATSC A/332 SGDU: extension_offset(32) reserved(16) n_fragments(24)
    // {transportID(32) version(32) offset(32)}*n, then fragments: encoding(8) [type(8)] XML.
    private boolean sgdu(byte[] d) throws Exception {
        if (d.length < 9) return false;
        long ext = u32(d, 0);
        int n = (d[6] & 0xff) << 16 | (d[7] & 0xff) << 8 | (d[8] & 0xff);
        int base = 9 + 12 * n, limit = ext > 0 && base + ext <= d.length ? (int) (base + ext) : d.length;
        if (base > d.length) return false;
        int[] offsets = new int[n + 1];
        for (int i = 0; i < n; i++) offsets[i] = base + (int) u32(d, 9 + 12 * i + 8);
        offsets[n] = limit;
        int services = 0, contents = 0, schedules = 0;
        for (int i = 0; i < n; i++) {
            int start = offsets[i], end = limit;
            for (int k = 0; k < n; k++) if (offsets[k] > start && offsets[k] < end) end = offsets[k];
            if (end <= start || end > d.length || start + 2 > end || d[start] != 0) continue;
            int type = d[start + 1] & 0xff;
            String xml = new String(d, start + 2, end - start - 2, StandardCharsets.UTF_8).trim();
            if (type == 1) { esgService(xml); services++; }
            else if (type == 2) { esgContent(xml); contents++; }
            else if (type == 3) { esgSchedule(xml); schedules++; }
        }
        Log.i(TAG, "ESG unit: " + services + " services, " + contents + " programs, " + schedules + " schedules");
        rebuildEsg();
        return true;
    }

    private static long u32(byte[] d, int at) {
        return (d[at] & 0xffL) << 24 | (d[at + 1] & 0xffL) << 16 | (d[at + 2] & 0xffL) << 8 | (d[at + 3] & 0xffL);
    }

    private static XmlPullParser parser(String xml) throws Exception {
        XmlPullParser p = Xml.newPullParser();
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
        p.setInput(new StringReader(xml));
        return p;
    }

    private static String attr(XmlPullParser p, String name) {
        for (int i = 0; i < p.getAttributeCount(); i++) if (p.getAttributeName(i).equals(name)) return p.getAttributeValue(i);
        return null;
    }

    private void esgService(String xml) throws Exception {
        XmlPullParser p = parser(xml);
        String id = null, name = "", icon = "", major = null, minor = null, element = null;
        for (int e = p.getEventType(); e != XmlPullParser.END_DOCUMENT; e = p.next()) {
            if (e == XmlPullParser.START_TAG) {
                element = p.getName();
                if (element.equals("Service")) id = attr(p, "id");
                else if (element.equals("Name") && name.isEmpty()) name = nz(attr(p, "text"));
            } else if (e == XmlPullParser.TEXT && element != null) {
                String t = p.getText().trim();
                if (t.isEmpty()) continue;
                if (element.equals("Icon")) icon = t;
                else if (element.equals("MajorChannelNum")) major = t;
                else if (element.equals("MinorChannelNum")) minor = t;
            } else if (e == XmlPullParser.END_TAG) element = null;
        }
        if (id == null || major == null) return;
        String channel = minor != null && !minor.equals("0") ? major + "." + minor : major;
        esgServices.put(id, new String[]{channel, name, icon});
        Station s = stationFor(channel);
        if (!name.isEmpty()) s.name = name;
        if (!icon.isEmpty() && !icon.startsWith("http")) s.logo = icon.replaceAll("[^A-Za-z0-9._-]", "_");
        else if (icon.startsWith("http") && !s.internet.contains(icon)) s.internet.add(icon);
    }

    private void esgContent(String xml) throws Exception {
        XmlPullParser p = parser(xml);
        JSONObject c = new JSONObject();
        String id = null, element = null;
        for (int e = p.getEventType(); e != XmlPullParser.END_DOCUMENT; e = p.next()) {
            if (e == XmlPullParser.START_TAG) {
                element = p.getName();
                switch (element) {
                    case "Content": id = attr(p, "id"); break;
                    case "ServiceReference": c.put("service", nz(attr(p, "idRef"))); break;
                    case "Name": if (!c.has("title")) c.put("title", nz(attr(p, "text"))); break;
                    case "Description": if (!c.has("description")) c.put("description", nz(attr(p, "text"))); break;
                    case "Genre": {
                        String href = nz(attr(p, "href"));
                        int colon = href.lastIndexOf(':');
                        String code = colon >= 0 ? href.substring(colon + 1) : "";
                        String g = genreName(code);
                        if (!g.isEmpty()) c.put("genre", c.has("genre") ? c.getString("genre") + ", " + g : g);
                        break;
                    }
                    case "ContentAdvisoryRatings": case "RatingValue": break;
                    default: break;
                }
            } else if (e == XmlPullParser.TEXT && element != null) {
                String t = p.getText().trim();
                if (t.isEmpty()) continue;
                if (element.equals("ContentIcon") && !c.has("image")) c.put("image", t);
                else if (element.equals("Length")) c.put("length", t);
                else if (element.equals("RatingValue") || element.equals("ContentAdvisoryRatings")) c.put("rating", t);
            } else if (e == XmlPullParser.END_TAG) element = null;
        }
        if (id != null) esgContent.put(id, c);
    }

    private void esgSchedule(String xml) throws Exception {
        XmlPullParser p = parser(xml);
        String service = null, content = null;
        List<long[]> windows = new ArrayList<>();
        List<String> refs = new ArrayList<>();
        for (int e = p.getEventType(); e != XmlPullParser.END_DOCUMENT; e = p.next()) {
            if (e != XmlPullParser.START_TAG) continue;
            switch (p.getName()) {
                case "ServiceReference": service = attr(p, "idRef"); break;
                case "ContentReference": content = attr(p, "idRef"); break;
                case "PresentationWindow": {
                    String s = attr(p, "startTime"), en = attr(p, "endTime");
                    if (s == null || en == null || content == null) break;
                    windows.add(new long[]{Long.parseLong(s) - NTP_TO_UNIX, Long.parseLong(en) - NTP_TO_UNIX});
                    refs.add(content);
                    break;
                }
                default: break;
            }
        }
        if (service == null) return;
        // A service can have several schedule fragments (one per day): merge by start time.
        List<long[]> w = esgSchedule.get(service);
        List<String> r = esgScheduleRefs.get(service);
        if (w == null) { w = new ArrayList<>(); r = new ArrayList<>(); esgSchedule.put(service, w); esgScheduleRefs.put(service, r); }
        for (int i = 0; i < windows.size(); i++) {
            int replace = -1;
            for (int k = 0; k < w.size(); k++) if (w.get(k)[0] == windows.get(i)[0]) { replace = k; break; }
            if (replace >= 0) { w.set(replace, windows.get(i)); r.set(replace, refs.get(i)); }
            else { w.add(windows.get(i)); r.add(refs.get(i)); }
        }
    }

    private void rebuildEsg() {
        long cutoff = System.currentTimeMillis() / 1000 - 3 * 3600;
        for (Map.Entry<String, List<long[]>> e : esgSchedule.entrySet()) {
            String[] svc = esgServices.get(e.getKey());
            if (svc == null) continue;
            List<String> refs = esgScheduleRefs.get(e.getKey());
            // Details already known (from disk or an earlier unit) stay until the Content unit
            // arrives again; the carousel sends schedules before programs.
            Map<Long, Program> known = new HashMap<>();
            List<Program> old = esg.get(svc[0]);
            if (old != null) for (Program o : old) known.put(o.start, o);
            List<Program> list = new ArrayList<>();
            for (int i = 0; i < e.getValue().size(); i++) {
                long[] w = e.getValue().get(i);
                if (w[1] < cutoff) continue;
                JSONObject c = esgContent.get(refs.get(i));
                Program p = new Program();
                p.channel = svc[0];
                p.start = w[0];
                p.end = w[1];
                p.source = "ESG";
                p.id = refs.get(i);
                Program before = known.get(w[0]);
                if (c != null) {
                    p.title = c.optString("title");
                    p.description = c.optString("description");
                    p.genre = c.optString("genre");
                    p.rating = c.optString("rating");
                    p.image = c.optString("image");
                } else if (before != null && before.end == w[1]) {
                    p.title = before.title;
                    p.description = before.description;
                    p.genre = before.genre;
                    p.rating = before.rating;
                    p.image = before.image;
                    p.cc = before.cc;
                }
                if (p.title.isEmpty()) p.title = svc[1];
                list.add(p);
            }
            Collections.sort(list, (a, b) -> Long.compare(a.start, b.start));
            esg.put(svc[0], list);
        }
        dirty = true;
    }

    // ATSC 1.0 PSIP, as JSON from the engine (App/jni/engine.c parse_eit/parse_ett).
    private boolean psip(JSONObject j) throws Exception {
        String channel = j.optInt("minor") > 0 ? j.optInt("major") + "." + j.optInt("minor") : String.valueOf(j.optInt("major"));
        String prefix = j.optInt("tsid") + "/" + j.optInt("source") + "/";
        if (j.optString("kind").equals("ett")) {
            int event = j.optInt("event", -1);
            String text = j.optString("text");
            if (event < 0 || text.isEmpty()) return false;
            ettText.put(prefix + event, text);
            boolean changed = false;
            for (Program p : listFor(psip, channel))
                if (p.source.equals("PSIP:" + prefix + event) && !text.equals(p.description)) { p.description = text; changed = true; }
            if (changed) dirty = true;
            return changed;
        }
        JSONArray events = j.optJSONArray("events");
        if (events == null) return false;
        List<Program> list = listFor(psip, channel);
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.getJSONObject(i);
            Program p = new Program();
            p.channel = channel;
            p.start = e.optLong("start");
            p.end = p.start + e.optLong("duration");
            p.title = e.optString("title");
            p.cc = e.optBoolean("cc");
            p.rating = e.optString("rating");
            p.source = "PSIP:" + prefix + e.optInt("id");
            p.description = ettText.containsKey(prefix + e.optInt("id")) ? ettText.get(prefix + e.optInt("id")) : "";
            JSONArray g = e.optJSONArray("genre");
            StringBuilder genre = new StringBuilder();
            for (int k = 0; g != null && k < g.length(); k++) {
                String name = genreName(String.valueOf(g.optInt(k)));
                if (!name.isEmpty() && genre.indexOf(name) < 0) genre.append(genre.length() > 0 ? ", " : "").append(name);
            }
            p.genre = genre.toString();
            // Replace whatever this event (or an overlapping older version) was.
            for (int k = list.size() - 1; k >= 0; k--) {
                Program o = list.get(k);
                if (o.source.equals(p.source) || (o.start < p.end && o.end > p.start)) list.remove(k);
            }
            list.add(p);
        }
        Collections.sort(list, (a, b) -> Long.compare(a.start, b.start));
        long cutoff = System.currentTimeMillis() / 1000 - 3 * 3600;
        while (!list.isEmpty() && list.get(0).end < cutoff) list.remove(0);
        dirty = true;
        return true;
    }

    private static List<Program> listFor(Map<String, List<Program>> m, String channel) {
        List<Program> l = m.get(channel);
        if (l == null) { l = new ArrayList<>(); m.put(channel, l); }
        return l;
    }

    private static String nz(String s) { return s == null ? "" : s.trim(); }

    // ATSC A/65 Table 6.20 genre codes (also used by the ATSC 3.0 ESG genre scheme).
    private static final String[] GENRES = {
        "Education", "Entertainment", "Movie", "News", "Religious", "Sports", "Other", "Action", "Advertisement",
        "Animated", "Anthology", "Automobile", "Awards", "Baseball", "Basketball", "Bulletin", "Business", "Classical",
        "College", "Combat", "Comedy", "Commentary", "Concert", "Consumer", "Contemporary", "Crime", "Dance",
        "Documentary", "Drama", "Elementary", "Erotica", "Exercise", "Fantasy", "Farm", "Fashion", "Fiction", "Food",
        "Football", "Foreign", "Fund Raiser", "Game/Quiz", "Garden", "Golf", "Government", "Health", "High School",
        "History", "Hobby", "Hockey", "Home", "Horror", "Information", "Instruction", "International", "Interview",
        "Language", "Legal", "Live", "Local", "Math", "Medical", "Meeting", "Military", "Miniseries", "Music",
        "Mystery", "National", "Nature", "Police", "Politics", "Premiere", "Prerecorded", "Product", "Professional",
        "Public", "Racing", "Reading", "Repair", "Repeat", "Review", "Romance", "Science", "Series", "Service",
        "Shopping", "Soap Opera", "Special", "Suspense", "Talk", "Technical", "Tennis", "Travel", "Variety", "Video",
        "Weather", "Western"};

    static String genreName(String code) {
        try {
            int v = Integer.parseInt(code.trim());
            return v >= 0x20 && v <= 0x7f ? GENRES[v - 0x20] : "";
        } catch (NumberFormatException e) {
            return "";
        }
    }

    /** An ATSC 3.0 emergency alert (LLS AEAT, A/331 6.5): {headline, text}, or null if none. */
    static String[] alert(String xml) {
        try {
            XmlPullParser p = parser(xml);
            String headline = "", text = "", element = null;
            boolean any = false;
            for (int e = p.getEventType(); e != XmlPullParser.END_DOCUMENT; e = p.next()) {
                if (e == XmlPullParser.START_TAG) {
                    element = p.getName();
                    if (element.equals("AEA")) any = true;
                } else if (e == XmlPullParser.TEXT && element != null) {
                    String t = p.getText().trim();
                    if (t.isEmpty()) continue;
                    if (element.equals("EventDesc") && headline.isEmpty()) headline = t;
                    else if (element.equals("AEAText") && text.isEmpty()) text = t;
                } else if (e == XmlPullParser.END_TAG) element = null;
            }
            if (!any || (headline.isEmpty() && text.isEmpty())) return null;
            return new String[]{headline.isEmpty() ? "Emergency alert" : headline, text};
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ storage

    /** Writes guide.json if anything changed and the last write is a few seconds old. */
    synchronized void saveIfDirty(boolean force) {
        long now = System.currentTimeMillis();
        if (!dirty || (!force && now - savedAt < 5000)) return;
        try {
            JSONObject root = new JSONObject();
            JSONArray st = new JSONArray();
            for (Station s : stations.values()) st.put(s.toJson());
            root.put("stations", st);
            root.put("esg", programsJson(esg));
            root.put("psip", programsJson(psip));
            File tmp = new File(dir, "guide.json.tmp");
            try (FileOutputStream o = new FileOutputStream(tmp)) {
                o.write(root.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(new File(dir, "guide.json"))) tmp.delete();
            dirty = false;
            savedAt = now;
        } catch (Exception e) {
            Log.w(TAG, "save: " + e);
        }
    }

    private static JSONArray programsJson(Map<String, List<Program>> m) throws Exception {
        JSONArray a = new JSONArray();
        long cutoff = System.currentTimeMillis() / 1000 - 3 * 3600;
        for (List<Program> l : m.values()) for (Program p : l) if (p.end >= cutoff) a.put(p.toJson());
        return a;
    }

    private void load() {
        try {
            File f = new File(dir, "guide.json");
            if (!f.exists()) return;
            JSONObject root = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            JSONArray st = root.optJSONArray("stations");
            for (int i = 0; st != null && i < st.length(); i++) {
                Station s = Station.fromJson(st.getJSONObject(i));
                stations.put(s.channel, s);
            }
            loadPrograms(root.optJSONArray("esg"), esg);
            loadPrograms(root.optJSONArray("psip"), psip);
        } catch (Exception e) {
            Log.w(TAG, "load: " + e);
        }
    }

    private static void loadPrograms(JSONArray a, Map<String, List<Program>> m) throws Exception {
        long cutoff = System.currentTimeMillis() / 1000 - 3 * 3600;
        for (int i = 0; a != null && i < a.length(); i++) {
            Program p = Program.fromJson(a.getJSONObject(i));
            if (p.end >= cutoff) listFor(m, p.channel).add(p);
        }
        for (List<Program> l : m.values()) Collections.sort(l, (x, y) -> Long.compare(x.start, y.start));
    }
}
