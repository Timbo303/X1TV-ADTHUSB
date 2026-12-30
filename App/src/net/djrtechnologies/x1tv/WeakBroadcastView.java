// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;
import java.util.Locale;

/**
 * Weak Broadcasts, full screen: the list of ATSC 3.0 RFs the last scan saw but couldn't list, and,
 * for one of them, a live read of its signaling laid out like Broadcast Data Capacity's tuner page:
 * status badges, the bootstrap, the preamble (common PHY, L1-Basic, L1-Detail) and a card per PLP,
 * each with its A/327 required SNR and how far the received SNR is from it.
 */
final class WeakBroadcastView extends FrameLayout {
    interface Host {
        void weakOpen(int index);
        void weakRescan();
    }

    private static final int BG = 0xFF0E0E0E, CARD = 0x0AFFFFFF, CARD_STROKE = 0x2EFFFFFF, MUTED = 0x8CFFFFFF;

    private final Host host;
    private final TextView title, subtitle, hint;
    private final ScrollView scroll;
    private final LinearLayout content;
    private boolean detail;
    private String shown = "";

    WeakBroadcastView(Context c, Host host) {
        super(c);
        this.host = host;
        setBackgroundColor(BG);

        LinearLayout header = Ui.column(c);
        title = Ui.text(c, 32, Ui.TEXT, Ui.BOLD);
        header.addView(title);
        subtitle = Ui.text(c, 15, Ui.TEXT_2, Ui.REGULAR);
        header.addView(subtitle, Ui.margins(c, 0, 8, 0, 0));
        LayoutParams hp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        hp.setMargins(dp(48), dp(36), dp(48), 0);
        addView(header, hp);

        scroll = new ScrollView(c);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        scroll.setPadding(dp(48), dp(6), dp(48), dp(24));
        content = Ui.column(c);
        scroll.addView(content, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LayoutParams sp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        sp.topMargin = dp(118);
        sp.bottomMargin = dp(52);
        addView(scroll, sp);

        hint = Ui.text(c, 14, MUTED, Ui.REGULAR);
        LayoutParams np = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.START);
        np.setMargins(dp(48), 0, 0, dp(22));
        addView(hint, np);
        setVisibility(GONE);
    }

    private int dp(float v) { return Ui.dp(getContext(), v); }

    boolean inDetail() { return detail; }

    /** Detail only: moves the page a step. */
    void scrollBy(int direction) { scroll.smoothScrollBy(0, direction * dp(150)); }

    // ------------------------------------------------------------ list

    void showList(List<WeakBroadcast> weak, int focus) {
        detail = false;
        shown = "";
        Context c = getContext();
        title.setText("Weak Broadcasts");
        subtitle.setText(weak.size() == 1 ? "This ATSC 3.0 broadcast is coming in, but is not strong enough to watch TV with."
                : "These ATSC 3.0 broadcasts are coming in, but are not strong enough to watch TV with.");
        hint.setText("OK  Signal details      Back  Settings");
        content.removeAllViews();
        scroll.scrollTo(0, 0);

        TextView again = Ui.text(c, 17, Ui.TEXT, Ui.MEDIUM);
        again.setText("Measure all again");
        again.setPadding(dp(22), dp(12), dp(22), dp(12));
        again.setFocusable(true);
        again.setBackground(Ui.pill(c));
        again.setOnFocusChangeListener((v, f) -> again.setTextColor(f ? 0xFF000000 : Ui.TEXT));
        again.setOnClickListener(v -> host.weakRescan());
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ap.bottomMargin = dp(18);
        content.addView(again, ap);

        View first = again;
        for (int i = 0; i < weak.size(); i++) {
            WeakBroadcast w = weak.get(i);
            int index = i;
            LinearLayout row = Ui.row(c);
            row.setFocusable(true);
            row.setPadding(dp(22), dp(16), dp(22), dp(16));
            row.setBackground(rowBackground());
            row.setOnClickListener(v -> host.weakOpen(index));

            LinearLayout left = Ui.column(c);
            TextView name = Ui.text(c, 22, Ui.TEXT, Ui.BOLD);
            name.setText(String.format(Locale.US, "RF %d  ·  %d MHz", w.rf, Channel.hzFor(w.rf) / 1000000));
            left.addView(name);
            TextView stage = Ui.text(c, 15, Ui.TEXT_2, Ui.REGULAR);
            stage.setText("ATSC 3.0  ·  " + w.stage());
            left.addView(stage, Ui.margins(c, 0, 6, 0, 0));
            row.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

            LinearLayout right = Ui.column(c);
            right.setGravity(Gravity.END);
            TextView snr = Ui.text(c, 20, Double.isNaN(w.snr) ? Ui.POOR : Ui.FAIR, Typeface.MONOSPACE);
            snr.setText(Double.isNaN(w.snr) ? "SNR —" : String.format(Locale.US, "%.1f dB SNR", w.snr));
            right.addView(snr, wrap(0));
            TextView rssi = Ui.text(c, 14, MUTED, Typeface.MONOSPACE);
            rssi.setText(Double.isNaN(w.rssi) ? "Strength —" : String.format(Locale.US, "%.0f dBm", w.rssi));
            right.addView(rssi, wrap(6));
            row.addView(right);

            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rp.bottomMargin = dp(10);
            content.addView(row, rp);
            if (i == Math.max(0, Math.min(focus, weak.size() - 1))) first = row;
        }
        View f = first;
        post(f::requestFocus);
    }

    private StateListDrawable rowBackground() {
        StateListDrawable s = new StateListDrawable();
        GradientDrawable on = Ui.rounded(getContext(), 0x1FFFFFFF, 12, 0);
        on.setStroke(dp(2), 0xFFFFFFFF);
        s.addState(new int[]{android.R.attr.state_focused}, on);
        GradientDrawable off = Ui.rounded(getContext(), CARD, 12, 0);
        off.setStroke(dp(1), CARD_STROKE);
        s.addState(new int[]{}, off);
        return s;
    }

    // ------------------------------------------------------------ detail

    /** Live read of one weak broadcast. Rebuilt only when what it shows changes. */
    void showDetail(WeakBroadcast w, Engine.Status s, SignalReport r, String sq, boolean more) {
        if (!detail) { detail = true; shown = ""; scroll.scrollTo(0, 0); requestFocus(); }
        title.setText(String.format(Locale.US, "RF %d  ·  %d MHz", w.rf, Channel.hzFor(w.rf) / 1000000));
        subtitle.setText("ATSC 3.0  ·  signaling only, no picture or sound  ·  live");
        hint.setText("↑ ↓  Scroll      " + (more ? "← →  Other broadcasts      " : "") + "OK  Measure again      Back  List");
        double snr = s != null && s.snrValid ? s.snr : Double.NaN;
        StringBuilder key = new StringBuilder();
        key.append(s == null ? "-" : String.format(Locale.US, "%.1f|%.0f|%b|%s", snr, s.rssiValid ? s.rssi : 0, s.locked, sq));
        if (r != null) {
            key.append(r.syncState).append(r.bootstrapValid).append(r.basicValid).append(r.detailCrcOk);
            for (List<String[]> l : java.util.Arrays.asList(r.bootstrap, r.bootstrapPreamble, r.common, r.basicFields, r.detailFields))
                for (String[] f : l) key.append(f[0]).append(f[1]);
            for (SignalReport.Plp p : r.plps) key.append(p.id).append(p.lock).append(p.modulation).append(p.codeRate).append(p.fec);
        }
        if (key.toString().equals(shown)) return;
        shown = key.toString();

        Context c = getContext();
        content.removeAllViews();

        // Status badges, as on Broadcast Data Capacity's tuner page.
        LinearLayout badges = Ui.row(c);
        badge(badges, "Sync " + (r == null || r.syncState < 0 ? "—" : r.syncState + "/6"), r != null && r.syncState == 6 ? Ui.GOOD : 0);
        badge(badges, "Bootstrap", r != null && r.bootstrapValid ? Ui.GOOD : 0);
        badge(badges, "L1 Basic", r == null || !r.basicValid ? 0 : r.basicCrcOk ? Ui.GOOD : Ui.POOR);
        badge(badges, "L1 Detail", r == null || !r.basicCrcOk ? 0 : r.detailCrcOk ? Ui.GOOD : Ui.POOR);
        if (r != null) for (SignalReport.Plp p : r.plps)
            badge(badges, "PLP" + p.id + " " + (p.lock.equals("Locked") ? "Locked" : "No lock"), p.lock.equals("Locked") ? Ui.GOOD : Ui.POOR);
        LinearLayout.LayoutParams bp = full(0);
        bp.bottomMargin = dp(14);
        content.addView(badges, bp);

        // Signal
        LinearLayout sig = card(c, "Signal");
        LinearLayout cols = Ui.row(c);
        cols.setGravity(Gravity.TOP);
        cols.addView(metric(c, "SNR", Double.isNaN(snr) ? (s == null ? "Tuning…" : "Not measurable") : String.format(Locale.US, "%.2f dB", snr),
                Double.isNaN(snr) ? Ui.POOR : Ui.TEXT, 30), weight());
        cols.addView(metric(c, "Strength", s != null && s.rssiValid ? String.format(Locale.US, "%.1f dBm", s.rssi) : "—", Ui.TEXT, 30), weight());
        String lockedPlps = "";
        if (r != null) for (SignalReport.Plp p : r.plps) if (p.lock.equals("Locked")) lockedPlps += (lockedPlps.isEmpty() ? "PLP " : ", ") + p.id;
        boolean demod = s != null && (s.locked || !lockedPlps.isEmpty());
        cols.addView(metric(c, "Demodulator", s == null ? "—" : !lockedPlps.isEmpty() ? lockedPlps + " locked" : s.locked ? "Locked" : "Not locked",
                demod ? Ui.GOOD : Ui.FAIR, 30), weight());
        cols.addView(metric(c, "Symbol quality", sq == null ? "—" : sq, Ui.TEXT, 30), weight());
        sig.addView(cols, full(0));
        if (r != null && !r.plps.isEmpty()) {
            TextView h = Ui.text(c, 13, MUTED, Ui.REGULAR);
            h.setText("Required SNR for each PLP  ·  A/327 ModCod");
            sig.addView(h, full(16));
            for (SignalReport.Plp p : r.plps) sig.addView(requiredLine(c, p, snr), full(6));
        }
        TextView last = Ui.text(c, 13, MUTED, Ui.REGULAR);
        last.setText("Last scan: " + w.stage() + "  ·  " + w.level());
        sig.addView(last, Ui.margins(c, 0, 12, 0, 0));
        content.addView(sig, cardParams());

        // Bootstrap (A/321)
        LinearLayout boot = card(c, "Bootstrap");
        if (r == null || !r.bootstrapValid) {
            boot.addView(note(c, s == null ? "Tuning…" : "Waiting for the bootstrap"));
        } else {
            LinearLayout two = Ui.row(c);
            two.setGravity(Gravity.TOP);
            two.addView(column(c, "SYSTEM  ·  SYMBOLS 1-2", r.bootstrap), weight());
            LinearLayout ps = column(c, "PREAMBLE STRUCTURE  ·  SYMBOL 3", r.bootstrapPreamble);
            if (r.basicThreshold != null) threshold(c, ps, "L1-Basic threshold SNR", r.basicThreshold, snr);
            two.addView(ps, weight());
            boot.addView(two, full(0));
        }
        content.addView(boot, cardParams());

        // Preamble (L1 Basic + L1 Detail)
        LinearLayout pre = card(c, "Preamble (L1 Basic + L1 Detail)");
        if (r == null || !r.basicValid) {
            pre.addView(note(c, r == null || !r.bootstrapValid ? "Waiting for the bootstrap" : "Waiting for L1-Basic"));
        } else {
            LinearLayout three = Ui.row(c);
            three.setGravity(Gravity.TOP);
            three.addView(column(c, "COMMON PHY / SUBFRAME", r.common), weight());
            three.addView(column(c, "L1 BASIC", r.basicFields), weight());
            LinearLayout det = column(c, "L1 DETAIL", r.detailFields);
            if (r.detailThreshold != null) threshold(c, det, "L1-Detail threshold SNR / C/N", r.detailThreshold, snr);
            three.addView(det, weight());
            pre.addView(three, full(0));
        }
        content.addView(pre, cardParams());

        // ATSC 3.0 PHY: a card per PLP
        if (r != null && !r.plps.isEmpty()) {
            TextView phy = Ui.text(c, 14, MUTED, Ui.BOLD);
            phy.setText("ATSC 3.0 PHY");
            content.addView(phy, Ui.margins(c, 4, 4, 0, 10));
            for (SignalReport.Plp p : r.plps) content.addView(plpCard(c, p, snr), cardParams());
        }
    }

    private LinearLayout plpCard(Context c, SignalReport.Plp p, double snr) {
        LinearLayout card = Ui.column(c);
        card.setPadding(dp(18), dp(14), dp(18), dp(16));
        card.setBackground(cardBackground());
        LinearLayout head = Ui.row(c);
        TextView name = Ui.text(c, 20, Ui.TEXT, Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        name.setText("PLP " + p.id);
        head.addView(name);
        TextView lock = Ui.text(c, 14, p.lock.equals("Locked") ? Ui.GOOD : Ui.POOR, Ui.BOLD);
        lock.setText(p.lock.equals("Locked") ? "Locked" : p.lock.equals("Acquiring") ? "Acquiring" : "No lock");
        head.addView(lock, Ui.margins(c, 14, 0, 0, 0));
        if (p.lls) {
            TextView lls = Ui.chip(c, "LLS");
            head.addView(lls, Ui.margins(c, 12, 0, 0, 0));
        }
        card.addView(head);

        LinearLayout fields = Ui.row(c);
        fields.setGravity(Gravity.TOP);
        fields.addView(metric(c, "Modulation", p.modulation, Ui.TEXT, 16), weight());
        fields.addView(metric(c, "Code rate", p.codeRate, Ui.TEXT, 16), weight());
        fields.addView(metric(c, "FEC", p.fec, Ui.TEXT, 16), weight());
        fields.addView(metric(c, "Layer", p.layer, Ui.TEXT, 16), weight());
        fields.addView(metric(c, "Time interleaving", p.interleaving, Ui.TEXT, 16), weight());
        fields.addView(metric(c, "Cells", p.cells < 0 ? "—" : String.format(Locale.US, "%,d", p.cells), Ui.TEXT, 16), weight());
        card.addView(fields, full(12));

        TextView ref = Ui.text(c, 13, MUTED, Ui.REGULAR);
        ref.setText("A/327 ModCod required SNR");
        card.addView(ref, Ui.margins(c, 0, 14, 0, 0));
        if (p.threshold == null) {
            card.addView(note(c, p.modulation.equals("—") ? "Waiting for this PLP's modulation and code rate"
                    : "No A/327 reference for this mode"));
        } else {
            LinearLayout req = Ui.row(c);
            req.setGravity(Gravity.TOP);
            req.addView(requirement(c, "AWGN", p.threshold[0], snr), weight());
            req.addView(requirement(c, "i.i.d. Rayleigh", p.threshold[1], snr), weight());
            card.addView(req, full(6));
        }
        return card;
    }

    /** One line under the live SNR: PLP, its mode, and each required SNR with the live margin. */
    private View requiredLine(Context c, SignalReport.Plp p, double snr) {
        LinearLayout line = Ui.row(c);
        TextView id = Ui.text(c, 17, Ui.TEXT, Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        id.setText("PLP " + p.id);
        line.addView(id, new LinearLayout.LayoutParams(dp(90), ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView mode = Ui.text(c, 17, Ui.TEXT_2, Typeface.MONOSPACE);
        mode.setText(p.modulation + " " + p.codeRate + (p.fec.endsWith("K") ? "  ·  " + p.fec.substring(p.fec.lastIndexOf(' ') + 1) : ""));
        line.addView(mode, new LinearLayout.LayoutParams(dp(250), ViewGroup.LayoutParams.WRAP_CONTENT));
        if (p.threshold == null) {
            TextView none = Ui.text(c, 15, MUTED, Ui.REGULAR);
            none.setText(p.modulation.equals("—") ? "Waiting for its modulation and code rate" : "No A/327 reference for this mode");
            line.addView(none);
            return line;
        }
        line.addView(requiredPart(c, "AWGN", p.threshold[0], snr), new LinearLayout.LayoutParams(dp(380), ViewGroup.LayoutParams.WRAP_CONTENT));
        line.addView(requiredPart(c, "Rayleigh", p.threshold[1], snr), new LinearLayout.LayoutParams(dp(380), ViewGroup.LayoutParams.WRAP_CONTENT));
        return line;
    }

    private View requiredPart(Context c, String label, double required, double snr) {
        LinearLayout part = Ui.row(c);
        TextView l = Ui.text(c, 15, MUTED, Ui.REGULAR);
        l.setText(label + " ");
        part.addView(l);
        TextView v = Ui.text(c, 17, Ui.TEXT, Typeface.MONOSPACE);
        v.setText(String.format(Locale.US, "%.2f dB", required));
        part.addView(v);
        if (!Double.isNaN(snr)) {
            TextView m = Ui.text(c, 15, snr >= required ? Ui.GOOD : Ui.POOR, Ui.BOLD);
            m.setText(SignalReport.margin(snr, required));
            part.addView(m, Ui.margins(c, 12, 0, 0, 0));
        }
        return part;
    }

    /** "15.55 dB" with "needs +7.4 dB" (red) or "3.2 dB to spare" (green) under it. */
    private View requirement(Context c, String label, double required, double snr) {
        LinearLayout v = Ui.column(c);
        TextView l = Ui.text(c, 13, MUTED, Ui.REGULAR);
        l.setText(label);
        v.addView(l);
        LinearLayout line = Ui.row(c);
        TextView need = Ui.text(c, 18, Ui.TEXT, Typeface.MONOSPACE);
        need.setText(String.format(Locale.US, "%.2f dB", required));
        line.addView(need);
        if (!Double.isNaN(snr)) {
            boolean ok = snr >= required;
            TextView m = Ui.text(c, 16, ok ? Ui.GOOD : Ui.POOR, Ui.BOLD);
            m.setText(SignalReport.margin(snr, required));
            line.addView(m, Ui.margins(c, 14, 0, 0, 0));
        }
        v.addView(line, Ui.margins(c, 0, 4, 0, 0));
        return v;
    }

    private void threshold(Context c, LinearLayout col, String heading, double[] t, double snr) {
        TextView h = Ui.text(c, 12, MUTED, Ui.REGULAR);
        h.setText(heading);
        col.addView(h, Ui.margins(c, 0, 12, 0, 2));
        field(c, col, "AWGN", String.format(Locale.US, "%.1f dB", t[0]) + marginText(snr, t[0]), marginColor(snr, t[0]));
        field(c, col, "Rayleigh", String.format(Locale.US, "%.1f dB", t[1]) + marginText(snr, t[1]), marginColor(snr, t[1]));
    }

    private static String marginText(double snr, double required) {
        return Double.isNaN(snr) ? "" : "  ·  " + SignalReport.margin(snr, required);
    }

    private static int marginColor(double snr, double required) {
        return Double.isNaN(snr) ? Ui.TEXT : snr >= required ? Ui.GOOD : Ui.POOR;
    }

    private LinearLayout column(Context c, String heading, List<String[]> rows) {
        LinearLayout col = Ui.column(c);
        col.setPadding(0, 0, dp(14), 0);
        TextView h = Ui.text(c, 12, MUTED, Ui.BOLD);
        h.setLetterSpacing(0.06f);
        h.setText(heading);
        col.addView(h, Ui.margins(c, 0, 0, 0, 8));
        if (rows.isEmpty()) field(c, col, "Status", "Waiting", Ui.TEXT);
        for (String[] f : rows) field(c, col, f[0], f[1], Ui.TEXT);
        return col;
    }

    private void field(Context c, LinearLayout col, String label, String value, int color) {
        TextView t = Ui.text(c, 13, Ui.TEXT, Ui.REGULAR);
        t.setSingleLine(false);
        t.setMaxLines(3);
        android.text.SpannableStringBuilder b = new android.text.SpannableStringBuilder();
        b.append(label).append(": ");
        b.setSpan(new android.text.style.ForegroundColorSpan(MUTED), 0, b.length(), 0);
        int at = b.length();
        b.append(value);
        b.setSpan(new android.text.style.TypefaceSpan("monospace"), at, b.length(), 0);
        b.setSpan(new android.text.style.ForegroundColorSpan(color), at, b.length(), 0);
        t.setText(b);
        col.addView(t, Ui.margins(c, 0, 0, 0, 6));
    }

    private View metric(Context c, String label, String value, int color, float sp) {
        LinearLayout v = Ui.column(c);
        TextView l = Ui.text(c, 13, MUTED, Ui.REGULAR);
        l.setText(label);
        v.addView(l);
        TextView t = Ui.text(c, sp, color, sp > 20 ? Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) : Typeface.MONOSPACE);
        t.setText(value);
        v.addView(t, Ui.margins(c, 0, 4, 0, 0));
        return v;
    }

    private void badge(LinearLayout row, String label, int color) {
        Context c = getContext();
        TextView t = Ui.text(c, 14, color == 0 ? MUTED : 0xFF000000, Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        t.setText(label);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(14), dp(7), dp(14), dp(7));
        GradientDrawable bg = Ui.rounded(c, color == 0 ? 0x33FFFFFF : (color & 0x00FFFFFF) | 0xEB000000, 6, 0);
        bg.setStroke(dp(1), 0x40FFFFFF);
        t.setBackground(bg);
        row.addView(t, Ui.margins(c, 0, 0, 10, 0));
    }

    private LinearLayout card(Context c, String heading) {
        LinearLayout card = Ui.column(c);
        card.setPadding(dp(18), dp(14), dp(18), dp(16));
        card.setBackground(cardBackground());
        TextView h = Ui.text(c, 18, Ui.TEXT, Ui.BOLD);
        h.setText(heading);
        card.addView(h, Ui.margins(c, 0, 0, 0, 12));
        return card;
    }

    private GradientDrawable cardBackground() {
        GradientDrawable g = Ui.rounded(getContext(), CARD, 10, 0);
        g.setStroke(dp(1), CARD_STROKE);
        return g;
    }

    private TextView note(Context c, String s) {
        TextView t = Ui.text(c, 14, MUTED, Typeface.MONOSPACE);
        t.setText(s);
        return t;
    }

    private LinearLayout.LayoutParams cardParams() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.bottomMargin = dp(14);
        return p;
    }

    private LinearLayout.LayoutParams full(int topDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(topDp);
        return p;
    }

    private LinearLayout.LayoutParams wrap(int topDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(topDp);
        return p;
    }

    private static LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
    }
}
