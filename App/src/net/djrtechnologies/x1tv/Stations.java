// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * North American TV stations (StationData/stations.tsv.deflate, built from FCC and ISED data)
 * and how a scanned multiplex is matched to one: by IDs the broadcast carries, never by name.
 *
 *  1. ATSC 1.0 TSID (PAT), or the ATSC 3.0 BSID (SLT), which US stations set to their TSID.
 *     Where a TSID is listed twice, the RF channel picks, then distance.
 *  2. Otherwise (most low-power stations and translators, and most of Canada, have no published
 *     TSID), nearest to where the receiver is (the given location, or else the middle of the
 *     multiplexes step 1 placed):
 *     ATSC 1.0: a station on the same RF channel whose own TSID, if published, is this one;
 *       one whose PSIP major channel is the multiplex's is preferred.
 *     ATSC 3.0: a service is one station's channel (often a guest on a shared "lighthouse"
 *       transmitter): the station whose PSIP major channel it carries.
 */
public final class Stations {
    public static final class Station {
        public final int tsid, facility, rf, virtual;
        public final String country, callsign, city, region, service, status;
        public final boolean atsc3;
        public final double lat, lon;     // NaN when unknown

        Station(String[] f) {
            tsid = num(f[0]); facility = num(f[1]); country = f[2]; callsign = f[3]; rf = num(f[4]);
            virtual = num(f[5]); city = f[6]; region = f[7]; service = f[8]; atsc3 = "Y".equals(f[9]); status = f[10];
            lat = f[11].isEmpty() ? Double.NaN : Double.parseDouble(f[11]);
            lon = f[12].isEmpty() ? Double.NaN : Double.parseDouble(f[12]);
        }

        /** "Batavia, NY" */
        public String community() { return city.isEmpty() ? null : region.isEmpty() ? city : city + ", " + region; }

        boolean located() { return !Double.isNaN(lat); }
    }

    /** One scanned multiplex: its RF channel, TSID or BSID (-1 if none), and a PSIP major channel (0 if none). */
    public static final class Mux {
        public final int rf, id, major;
        public final boolean atsc3;

        public Mux(int rf, int id, int major, boolean atsc3) { this.rf = rf; this.id = id; this.major = major; this.atsc3 = atsc3; }

        @Override public boolean equals(Object o) {
            return o instanceof Mux && ((Mux) o).rf == rf && ((Mux) o).id == id && ((Mux) o).major == major && ((Mux) o).atsc3 == atsc3;
        }

        @Override public int hashCode() { return ((rf * 31 + id) * 31 + major) * 2 + (atsc3 ? 1 : 0); }
    }

    /** Farthest a station matched by RF and major channel alone may be from the receiver. */
    private static final double MAX_KM = 200;

    private final List<Station> all = new ArrayList<>();
    private final Map<Integer, List<Station>> byTsid = new HashMap<>();
    private final Map<Integer, List<Station>> byRf = new HashMap<>();

    /** Reads stations.tsv.deflate (raw DEFLATE). */
    public static Stations read(InputStream deflated) throws IOException {
        Stations s = new Stations();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                new InflaterInputStream(deflated, new Inflater(true), 1 << 16), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                if (line.isEmpty() || line.charAt(0) == '#') continue;
                String[] f = line.split("\t", -1);
                if (f.length < 13) continue;
                Station st = new Station(f);
                s.all.add(st);
                if (st.tsid > 0) s.byTsid.computeIfAbsent(st.tsid, k -> new ArrayList<>()).add(st);
                if (st.rf > 0) s.byRf.computeIfAbsent(st.rf, k -> new ArrayList<>()).add(st);
            }
        }
        return s;
    }

    public int size() { return all.size(); }

    /**
     * The station behind each scanned multiplex, where one can be told. [lat, lon] is the
     * receiver's location, or NaN when unknown.
     */
    public Map<Mux, Station> match(List<Mux> scanned, double lat, double lon) {
        Map<Mux, Station> out = new HashMap<>();
        // 1. By TSID / BSID.
        List<Mux> rest = new ArrayList<>();
        for (Mux m : scanned) {
            Station s = m.id > 0 ? byId(m, lat, lon) : null;
            if (s != null) out.put(m, s); else rest.add(m);
        }
        if (rest.isEmpty()) return out;
        // Where the receiver is: given, or the middle of what the IDs placed.
        if (Double.isNaN(lat)) {
            double sLat = 0, sLon = 0;
            int n = 0;
            for (Station s : out.values()) if (s.located()) { sLat += s.lat; sLon += s.lon; n++; }
            if (n > 0) { lat = sLat / n; lon = sLon / n; }
        }
        // 2. Nearest, by RF channel (ATSC 1.0) or PSIP major channel (ATSC 3.0).
        if (Double.isNaN(lat)) return out;
        for (Mux m : rest) {
            Station s = m.atsc3 ? byMajor(m, lat, lon) : byRf(m, scanned, lat, lon);
            if (s != null) out.put(m, s);
        }
        return out;
    }

    private Station byId(Mux m, double lat, double lon) {
        List<Station> list = byTsid.get(m.id);
        if (list == null) return null;
        if (list.size() == 1 && !(m.atsc3 && list.get(0).rf != m.rf)) return list.get(0);
        List<Station> onRf = new ArrayList<>();
        for (Station s : list) if (s.rf == m.rf) onRf.add(s);
        if (onRf.isEmpty() && m.atsc3) return null;   // A BSID need not be the TSID: trust it only on its own RF channel.
        List<Station> pick = onRf.isEmpty() ? list : onRf;
        return pick.size() == 1 ? pick.get(0) : nearest(pick, lat, lon, Double.MAX_VALUE);
    }

    private Station byRf(Mux m, List<Mux> scanned, double lat, double lon) {
        List<Station> list = byRf.get(m.rf);
        if (list == null) return null;
        // Any major channel on the same multiplex says which station it is.
        List<Station> fits = new ArrayList<>(), named = new ArrayList<>();
        for (Station s : list) {
            if (m.id > 0 && s.tsid > 0 && s.tsid != m.id) continue;   // Its own TSID says it isn't.
            fits.add(s);
            if (s.virtual <= 0) continue;
            for (Mux o : scanned) {
                if (o.rf == m.rf && o.id == m.id && o.atsc3 == m.atsc3 && o.major == s.virtual) { named.add(s); break; }
            }
        }
        Station s = nearest(named, lat, lon, MAX_KM);
        return s != null ? s : nearest(fits, lat, lon, MAX_KM);
    }

    private Station byMajor(Mux m, double lat, double lon) {
        if (m.major <= 0) return null;
        List<Station> list = new ArrayList<>();
        for (Station s : all) if (s.virtual == m.major) list.add(s);
        return nearest(list, lat, lon, MAX_KM);
    }

    private static Station nearest(List<Station> list, double lat, double lon, double maxKm) {
        if (Double.isNaN(lat)) return null;
        Station best = null;
        double bestKm = maxKm;
        for (Station s : list) {
            if (!s.located()) continue;
            double km = km(lat, lon, s.lat, s.lon);
            if (km < bestKm) { bestKm = km; best = s; }
        }
        return best;
    }

    static double km(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dp = p2 - p1, dl = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 6371 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    private static int num(String s) {
        if (s.isEmpty()) return 0;
        try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return 0; }
    }

    /** All stations (read-only). */
    public List<Station> all() { return Collections.unmodifiableList(all); }
}
