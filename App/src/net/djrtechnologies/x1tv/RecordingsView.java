// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Recordings as a full-screen gallery: one poster per show (the ATSC 3.0 guide's program art, or a
 * TV for ATSC 1.0), then a show's episodes in season/episode order, then one recording to play or
 * delete. Live TV stays on in the upper-right corner.
 */
final class RecordingsView extends FrameLayout {
    interface Host {
        void onDvrPlay(Dvr.Recording r);
        void onDvrDelete(Dvr.Recording r);
        void onDvrStop();
        void onRecordingsScheduled();
        void onDvrStorage();
    }

    private static final int BG = 0xFF0E0E0E, CARD = 0xFF1F1F21;
    private static final int COLUMNS = 8;
    private final Host host;
    private final TextView title, subtitle;
    private final LinearLayout pills;
    private final FrameLayout body;
    private final List<Runnable> backStack = new ArrayList<>();
    private Dvr dvr;
    private final RectF inset = new RectF();
    private final Paint fill = new Paint(), ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final DateFormat day = new SimpleDateFormat("EEE MMM d", Locale.getDefault());
    private final DateFormat when = new SimpleDateFormat("EEE MMM d  ·  h:mm a", Locale.getDefault());
    private String focusFile;   // the recording to focus when the gallery is shown again

    RecordingsView(Context c, Host host) {
        super(c);
        this.host = host;
        setWillNotDraw(false);
        fill.setColor(BG);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(dp(1.5f));
        ring.setColor(0x33FFFFFF);

        LinearLayout header = Ui.column(c);
        title = Ui.text(c, 32, Ui.TEXT, Ui.BOLD);
        header.addView(title);
        subtitle = Ui.text(c, 15, Ui.TEXT_2, Ui.REGULAR);
        header.addView(subtitle, Ui.margins(c, 0, 8, 0, 0));
        pills = Ui.row(c);
        header.addView(pills, Ui.margins(c, 0, 18, 0, 0));
        LayoutParams hp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        hp.setMargins(dp(48), dp(36), dp(48 + 256 + 32), 0);
        addView(header, hp);

        body = new FrameLayout(c);
        body.setClipChildren(false);
        LayoutParams bp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        bp.topMargin = dp(196);
        addView(body, bp);
        setVisibility(GONE);
    }

    private int dp(float v) { return Ui.dp(getContext(), v); }

    /** Where live TV shows: the upper-right corner. */
    RectF videoInset() {
        float w = dp(256), h = dp(144), right = getWidth() > 0 ? getWidth() : getResources().getDisplayMetrics().widthPixels;
        inset.set(right - dp(48) - w, dp(30), right - dp(48), dp(30) + h);
        return inset;
    }

    @Override protected void onDraw(Canvas canvas) {
        RectF r = videoInset();
        int w = getWidth(), h = getHeight();
        canvas.drawRect(0, 0, w, r.top, fill);
        canvas.drawRect(0, r.bottom, w, h, fill);
        canvas.drawRect(0, r.top, r.left, r.bottom, fill);
        canvas.drawRect(r.right, r.top, w, r.bottom, fill);
        canvas.drawRect(r, ring);
    }

    // ------------------------------------------------------------------ pages

    void open(Dvr dvr) {
        this.dvr = dvr;
        backStack.clear();
        gallery();
    }

    /** Back inside the gallery; false when it should close. */
    boolean back() {
        if (backStack.isEmpty()) return false;
        backStack.remove(backStack.size() - 1).run();
        return true;
    }

    /** The DVR changed (a recording started, stopped or was deleted): the gallery shows it. */
    void refresh() {
        if (dvr != null && backStack.isEmpty()) gallery();
    }

    void focusOn(Dvr.Recording r) { focusFile = r == null ? null : r.file.getPath(); }

    /** A panel (Scheduled, Storage) is open over the gallery: focus stays in the panel. */
    void cover(boolean covered) {
        setDescendantFocusability(covered ? FOCUS_BLOCK_DESCENDANTS : FOCUS_AFTER_DESCENDANTS);
    }

    private void gallery() {
        backStack.clear();
        Context c = getContext();
        title.setText("Recordings");
        Dvr.Location here = dvr.location();
        List<Dvr.Recording> all = dvr.recordings();
        long bytes = 0;
        for (Dvr.Recording r : all) bytes += r.file.length();
        subtitle.setText(all.size() + (all.size() == 1 ? " recording" : " recordings") + "  ·  " + Dvr.size(bytes)
                + "  ·  " + Dvr.size(here.free) + " free on " + here.label);
        setPills(true);

        List<Show> shows = shows(all);
        ScrollView scroll = scroller();
        LinearLayout grid = Ui.column(c);
        grid.setClipChildren(false);   // a focused poster's ring sits outside it,
        grid.setClipToPadding(false);  // into the grid's padding for the first column and top row
        grid.setPadding(dp(48), dp(14), dp(48), dp(40));
        View focus = null, first = null;
        LinearLayout row = null;
        for (int i = 0; i < shows.size(); i++) {
            Show s = shows.get(i);
            if (i % COLUMNS == 0) {
                row = Ui.row(c);
                row.setGravity(Gravity.TOP);
                row.setClipChildren(false);
                grid.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            View card = card(s);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(132), ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, i % COLUMNS == COLUMNS - 1 ? 0 : dp(16), dp(22));
            row.addView(card, lp);
            if (first == null) first = card;
            if (focusFile != null) for (Dvr.Recording r : s.items) if (r.file.getPath().equals(focusFile)) focus = card;
        }
        if (shows.isEmpty()) {
            TextView none = Ui.text(c, 20, Ui.TEXT_2, Ui.MEDIUM);
            none.setSingleLine(false);
            none.setText("No recordings yet.\nChoose Record on the bar to record what's on, or OK on a show later in the Guide.");
            grid.addView(none, Ui.margins(c, 0, dp(40) / 2, 0, 0));
        }
        scroll.addView(grid);
        show(scroll);
        View target = focus != null ? focus : first != null ? first : pills.getChildAt(0);
        focusFile = null;
        if (target != null) target.requestFocus();
    }

    private String showKey;   // the show whose episodes were last listed

    private void showPage(Show s) {
        backStack.add(this::gallery);
        focusFile = s.lead.file.getPath();
        episodes(s, null);
    }

    private void episodes(Show s, String focusOn) {
        Context c = getContext();
        showKey = s.key;
        title.setText(s.title);
        subtitle.setText(s.items.size() + (s.items.size() == 1 ? " recording" : " recordings") + "  ·  "
                + s.lead.info.optString("channel") + " " + s.lead.info.optString("name"));
        setPills(false);
        LinearLayout page = Ui.row(c);
        page.setGravity(Gravity.TOP);
        page.setPadding(dp(48), dp(8), dp(48), 0);
        page.addView(poster(s.lead, dp(200), dp(300), false), new LinearLayout.LayoutParams(dp(200), dp(300)));
        ScrollView scroll = scroller();
        LinearLayout list = Ui.column(c);
        list.setPadding(dp(8), 0, dp(8), dp(40));
        View focus = null;
        for (Dvr.Recording r : s.items) {
            LinearLayout item = Ui.column(c);
            item.setFocusable(true);
            item.setBackground(Ui.focusable(c, 14));
            item.setPadding(dp(18), dp(12), dp(18), dp(12));
            int[] se = seasonEpisode(r);
            String head = (se != null ? "S" + se[0] + " E" + se[1] + "  ·  " : "") + when.format(new Date(r.start()))
                    + "  ·  " + duration(r) + flags(r);
            TextView t = Ui.text(c, 18, Ui.TEXT, Ui.MEDIUM);
            t.setText(head);
            t.setDuplicateParentStateEnabled(true);
            t.setTextColor(Ui.onFocus(Ui.TEXT));
            item.addView(t);
            String d = r.info.optString("description");
            if (!d.isEmpty()) {
                TextView v = Ui.text(c, 14, Ui.TEXT_2, Ui.REGULAR);
                v.setSingleLine(false);
                v.setMaxLines(2);
                v.setText(d);
                v.setDuplicateParentStateEnabled(true);
                v.setTextColor(Ui.onFocus(Ui.TEXT_2));
                item.addView(v, Ui.margins(c, 0, 5, 0, 0));
            }
            item.setOnClickListener(x -> {
                backStack.add(() -> episodes(s, r.file.getPath()));
                detail(r);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, 0, dp(6));
            list.addView(item, lp);
            if (focus == null || r.file.getPath().equals(focusOn)) focus = item;
        }
        scroll.addView(list);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1);
        sp.leftMargin = dp(28);
        page.addView(scroll, sp);
        show(page);
        if (focus != null) focus.requestFocus();
    }

    private void detail(Dvr.Recording r) {
        Context c = getContext();
        focusFile = r.file.getPath();
        boolean live = live(r);
        title.setText(r.title());
        int[] se = seasonEpisode(r);
        subtitle.setText((se != null ? "Season " + se[0] + ", Episode " + se[1] + "  ·  " : "")
                + r.info.optString("channel") + " " + r.info.optString("name") + "  ·  " + when.format(new Date(r.start())));
        setPills(false);
        LinearLayout page = Ui.row(c);
        page.setGravity(Gravity.TOP);
        page.setPadding(dp(48), dp(8), dp(48), 0);
        page.addView(poster(r, dp(220), dp(330), false), new LinearLayout.LayoutParams(dp(220), dp(330)));
        LinearLayout info = Ui.column(c);
        LinearLayout chips = Ui.row(c);
        for (String chip : chips(r)) chips.addView(Ui.chip(c, chip), Ui.margins(c, 0, 0, 8, 0));
        info.addView(chips);
        String d = r.info.optString("description");
        TextView desc = Ui.text(c, 18, Ui.TEXT_2, Ui.REGULAR);
        desc.setSingleLine(false);
        desc.setMaxLines(6);
        desc.setLineSpacing(0, 1.15f);
        desc.setText(d.isEmpty() ? "No description in the guide." : d);
        info.addView(desc, Ui.margins(c, 0, 18, 0, 0));
        LinearLayout buttons = Ui.row(c);
        info.addView(buttons, Ui.margins(c, 0, 28, 0, 0));
        View main;
        if (live) {
            main = button(buttons, "■  Stop recording", host::onDvrStop);
        } else {
            main = button(buttons, "▶  Play", () -> host.onDvrPlay(r));
            button(buttons, "Delete", () -> confirm(buttons, r));
        }
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        ip.leftMargin = dp(32);
        page.addView(info, ip);
        show(page);
        main.requestFocus();
    }

    private void confirm(LinearLayout buttons, Dvr.Recording r) {
        buttons.removeAllViews();
        View keep = button(buttons, "Keep it", () -> detail(r));
        View delete = button(buttons, "Delete for good", () -> {
            boolean fromShow = !backStack.isEmpty() && backStack.size() > 1;
            host.onDvrDelete(r);
            focusFile = null;
            // Back to the show if it still has episodes, else the gallery.
            if (fromShow) for (Show s : shows(dvr.recordings()))
                if (s.key.equals(showKey)) {
                    backStack.clear();
                    backStack.add(this::gallery);
                    episodes(s, null);
                    return;
                }
            gallery();
        });
        ((TextView) delete).setTextColor(new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_focused}, {}}, new int[]{Ui.POOR, Ui.POOR}));
        TextView note = Ui.text(getContext(), 14, Ui.TEXT_3, Ui.REGULAR);
        note.setText(Dvr.size(r.file.length()) + "  ·  can't be undone");
        buttons.addView(note, Ui.margins(getContext(), 8, 0, 0, 0));
        keep.requestFocus();
    }

    private void setPills(boolean on) {
        pills.removeAllViews();
        pills.setVisibility(on ? VISIBLE : GONE);
        if (!on) return;
        int n = dvr.schedule().size();
        button(pills, n > 0 ? "Scheduled  ·  " + n : "Scheduled", host::onRecordingsScheduled);
        button(pills, "Storage", host::onDvrStorage);
    }

    private View button(LinearLayout parent, String label, Runnable action) {
        Context c = getContext();
        TextView b = Ui.text(c, 17, Ui.TEXT, Ui.MEDIUM);
        b.setText(label);
        b.setTextColor(Ui.onFocus(Ui.TEXT));
        b.setFocusable(true);
        b.setBackground(Ui.pill(c));
        b.setPadding(dp(22), dp(11), dp(22), dp(11));
        b.setOnClickListener(x -> action.run());
        parent.addView(b, Ui.margins(c, 0, 0, 12, 0));
        return b;
    }

    private ScrollView scroller() {
        ScrollView s = new ScrollView(getContext());
        s.setVerticalScrollBarEnabled(false);
        s.setClipToPadding(false);
        s.setClipChildren(false);
        s.setSmoothScrollingEnabled(true);
        return s;
    }

    private void show(View page) {
        body.removeAllViews();
        body.addView(page, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    // ------------------------------------------------------------------ cards

    private View card(Show s) {
        Context c = getContext();
        Dvr.Recording lead = s.lead;
        LinearLayout card = Ui.column(c);
        card.setFocusable(true);
        card.setClipChildren(false);
        FrameLayout art = poster(lead, dp(132), dp(198), true);
        if (s.items.size() > 1) {
            TextView count = Ui.text(c, 13, Color.BLACK, Ui.BOLD);
            count.setText(String.valueOf(s.items.size()));
            count.setGravity(Gravity.CENTER);
            count.setMinWidth(dp(24));
            count.setPadding(dp(6), dp(3), dp(6), dp(3));
            count.setBackground(Ui.rounded(c, 0xF2FFFFFF, 12, 0));
            LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
            lp.setMargins(0, dp(8), dp(8), 0);
            art.addView(count, lp);
        }
        if (s.live) {
            TextView rec = Ui.text(c, 12, Color.WHITE, Ui.BOLD);
            rec.setText("●  REC");
            rec.setPadding(dp(7), dp(3), dp(7), dp(3));
            rec.setBackground(Ui.rounded(c, Ui.POOR, 8, 0));
            LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
            lp.setMargins(dp(8), dp(8), 0, 0);
            art.addView(rec, lp);
        }
        // Focus: a white ring just outside the poster, with a gap, so the artwork is never covered
        // or resized (scaling or an inset ring made it look cropped).
        FrameLayout holder = new FrameLayout(c);
        holder.setClipChildren(false);
        holder.setDuplicateParentStateEnabled(true);
        holder.addView(art, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        View ringView = new View(c);
        StateListDrawable ringDrawable = new StateListDrawable();
        GradientDrawable on = new GradientDrawable();
        on.setCornerRadius(dp(17));
        on.setStroke(dp(3), Color.WHITE);
        ringDrawable.addState(new int[]{android.R.attr.state_focused}, on);
        ringDrawable.addState(new int[]{}, new GradientDrawable());
        ringView.setBackground(ringDrawable);
        ringView.setDuplicateParentStateEnabled(true);
        LayoutParams rl = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        rl.setMargins(-dp(5), -dp(5), -dp(5), -dp(5));
        holder.addView(ringView, rl);
        card.addView(holder, new LinearLayout.LayoutParams(dp(132), dp(198)));
        TextView t = Ui.text(c, 15, Ui.TEXT, Ui.MEDIUM);
        t.setText(s.title);
        card.addView(t, Ui.margins(c, 2, 10, 0, 0));
        TextView sub = Ui.text(c, 13, Ui.TEXT_2, Ui.REGULAR);
        sub.setText(s.items.size() > 1 ? s.items.size() + " recordings" : lead.info.optString("channel") + "  ·  " + day.format(new Date(lead.start())));
        card.addView(sub, Ui.margins(c, 2, 4, 0, 0));
        card.setOnClickListener(x -> {
            if (s.items.size() > 1) showPage(s);
            else { backStack.add(this::gallery); detail(lead); }
        });
        return card;
    }

    /** Program art (or the TV placeholder), rounded; a white ring when ringOnFocus and the parent has focus. */
    private FrameLayout poster(Dvr.Recording r, int w, int h, boolean ringOnFocus) {
        Context c = getContext();
        FrameLayout art = new FrameLayout(c);
        art.setBackground(Ui.rounded(c, CARD, 12, 0));
        art.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(12)); }
        });
        art.setClipToOutline(true);
        ImageView img = new ImageView(c);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        img.setImageDrawable(new TvArt(c, r.info.optString("channel"), r.info.optInt("standard")));
        art.addView(img, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        Posters.bind(c, img, r);
        return art;
    }

    // ------------------------------------------------------------------ shows

    static final class Show {
        String key, title;
        boolean live;
        Dvr.Recording lead;   // the card's art and details: the newest recording (or the one in progress)
        final List<Dvr.Recording> items = new ArrayList<>();   // episode order
    }

    private static final Pattern TMS = Pattern.compile("(EP|SH|MV|SP)(\\d{8})(\\d{4})");
    private static final Pattern SE = Pattern.compile("\\bS(?:eason)?\\s*(\\d{1,2})\\s*[,:·-]?\\s*E(?:p(?:isode)?)?\\s*(\\d{1,3})\\b",
            Pattern.CASE_INSENSITIVE);

    /** Gracenote's series id from the ESG content id, so a show's episodes group even when titles vary. */
    static String series(Dvr.Recording r) {
        Matcher m = TMS.matcher(r.info.optString("programId"));
        return m.find() && !m.group(1).equals("MV") ? m.group(2) : null;
    }

    private static int tmsEpisode(Dvr.Recording r) {
        Matcher m = TMS.matcher(r.info.optString("programId"));
        return m.find() && m.group(1).equals("EP") ? Integer.parseInt(m.group(3)) : -1;
    }

    /** Season and episode when the guide or description gives them; null otherwise. */
    static int[] seasonEpisode(Dvr.Recording r) {
        int s = r.info.optInt("season", 0), e = r.info.optInt("episode", 0);
        if (s > 0 && e > 0) return new int[]{s, e};
        Matcher m = SE.matcher(r.info.optString("description"));
        return m.find() ? new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))} : null;
    }

    static String norm(String title) { return title.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim(); }

    private static String showKey(Dvr.Recording r, Map<String, String> seriesByTitle) {
        String id = series(r);
        if (id != null) return "tms:" + id;
        String t = norm(r.title());
        String known = seriesByTitle.get(t);
        return known != null ? known : "title:" + t;
    }

    private List<Show> shows(List<Dvr.Recording> all) {
        Map<String, String> seriesByTitle = new HashMap<>();
        for (Dvr.Recording r : all) { String id = series(r); if (id != null) seriesByTitle.put(norm(r.title()), "tms:" + id); }
        Map<String, Show> byKey = new LinkedHashMap<>();
        for (Dvr.Recording r : all) {   // newest first, so each show's lead card is its newest recording
            String key = showKey(r, seriesByTitle);
            Show s = byKey.get(key);
            if (s == null) { s = new Show(); s.key = key; s.title = r.title(); s.lead = r; byKey.put(key, s); }
            s.items.add(r);
            if (live(r)) { s.live = true; s.lead = r; }
        }
        List<Show> out = new ArrayList<>(byKey.values());
        for (Show s : out) Collections.sort(s.items, RecordingsView::episodeOrder);
        // Shows recorded most recently come first; one being recorded leads.
        Collections.sort(out, (a, b) -> a.live != b.live ? (a.live ? -1 : 1) : Long.compare(b.lead.start(), a.lead.start()));
        return out;
    }

    /** Season/episode when both have it, then Gracenote's episode sequence, then air date: oldest first. */
    private static int episodeOrder(Dvr.Recording a, Dvr.Recording b) {
        int[] x = seasonEpisode(a), y = seasonEpisode(b);
        if (x != null && y != null && (x[0] != y[0] || x[1] != y[1])) return x[0] != y[0] ? Integer.compare(x[0], y[0]) : Integer.compare(x[1], y[1]);
        int p = tmsEpisode(a), q = tmsEpisode(b);
        if (p >= 0 && q >= 0 && p != q) return Integer.compare(p, q);
        return Long.compare(a.start(), b.start());
    }

    private boolean live(Dvr.Recording r) {
        Dvr.Session s = dvr.current();
        return s != null && s.file.equals(r.file);
    }

    private String flags(Dvr.Recording r) {
        return (live(r) ? "  ·  ● Recording" : "") + (r.fromProtected() ? "  ·  Protected" : "")
                + (r.info.optBoolean("complete", true) || live(r) ? "" : "  ·  Interrupted");
    }

    private List<String> chips(Dvr.Recording r) {
        List<String> out = new ArrayList<>();
        if (live(r)) out.add("● Recording now");
        out.add(duration(r));
        out.add(Dvr.size(r.file.length()));
        out.add("." + r.info.optString("format"));
        out.add(r.info.optInt("standard") == 3 ? "ATSC 3.0" : "ATSC 1.0");
        if (r.fromProtected()) out.add("From a protected channel · doesn't play here");
        if (!r.info.optBoolean("complete", true) && !live(r)) out.add("Interrupted");
        String rating = r.info.optString("rating");
        if (!rating.isEmpty()) out.add(rating);
        return out;
    }

    private static String duration(Dvr.Recording r) {
        long s = Math.round(r.info.optDouble("seconds", 0));
        if (s <= 0 && r.info.optLong("end") > r.start()) s = (r.info.optLong("end") - r.start()) / 1000;
        return s >= 3600 ? String.format(Locale.US, "%d hr %d min", s / 3600, (s % 3600) / 60) : Math.max(1, s / 60) + " min";
    }

    // ------------------------------------------------------------------ posters

    /** The poster kept beside a recording: same name, .jpg. */
    static File posterFile(File recording) {
        return new File(recording.getParentFile(), recording.getName().replaceAll("\\.[a-z0-9]+$", "") + ".jpg");
    }

    /** Copies the guide's art for a recording next to it, so the gallery has it offline and on other drives. Blocking. */
    static void savePoster(Context c, String image, File dest) {
        try {
            if (dest.isFile() || image == null || image.isEmpty()) return;
            byte[] bytes = null;
            if (image.startsWith("http://") || image.startsWith("https://")) {
                if (Internet.INSTANCE.enabled) bytes = Internet.INSTANCE.get("Artwork", image, true, 2 << 20);
            } else if (image.matches("[A-Za-z0-9_.-]+") && !image.startsWith(".")) {   // broadcast art in the guide cache
                File local = new File(c.getFilesDir(), "guide/img/" + image);
                if (local.isFile() && local.length() <= (2 << 20)) bytes = Files.readAllBytes(local.toPath());
            }
            if (bytes == null || decode(bytes, 64) == null) return;
            File tmp = new File(dest.getPath() + ".tmp");
            try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(bytes); }
            if (!tmp.renameTo(dest)) tmp.delete();
        } catch (Exception ignored) { /* the TV placeholder stays */ }
    }

    private static Bitmap decode(byte[] data, int max) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, o);
        if (o.outWidth < 1 || o.outHeight < 1 || o.outWidth > 8192 || o.outHeight > 8192) return null;
        o.inJustDecodeBounds = false;
        o.inSampleSize = 1;
        while (Math.max(o.outWidth, o.outHeight) / (o.inSampleSize * 2) >= max) o.inSampleSize *= 2;
        return BitmapFactory.decodeByteArray(data, 0, data.length, o);
    }

    /** Loads posters off the UI thread; a view shows the last one asked of it. */
    private static final class Posters {
        private static final ExecutorService pool = Executors.newFixedThreadPool(2);
        private static final LruCache<String, Bitmap> cache = new LruCache<String, Bitmap>(16 << 20) {
            @Override protected int sizeOf(String k, Bitmap b) { return b.getAllocationByteCount(); }
        };

        static void bind(Context c, ImageView v, Dvr.Recording r) {
            String key = r.file.getPath();
            v.setTag(key);
            String image = r.info.optString("image");
            // Art that came from the internet stays saved beside the recording, but is hidden while
            // Internet services are off: only art that was broadcast shows.
            if (!Internet.INSTANCE.enabled && (image.startsWith("http://") || image.startsWith("https://"))) return;
            Bitmap hit = cache.get(key);
            if (hit != null) { v.setImageBitmap(hit); return; }
            File poster = posterFile(r.file);
            if (!poster.isFile() && image.isEmpty()) return;   // ATSC 1.0, or no art in the guide
            pool.execute(() -> {
                try {
                    if (!poster.isFile()) savePoster(c, image, poster);
                    if (!poster.isFile() || poster.length() > (4 << 20)) return;
                    Bitmap b = decode(Files.readAllBytes(poster.toPath()), 480);
                    if (b == null) return;
                    cache.put(key, b);
                    v.post(() -> { if (key.equals(v.getTag())) v.setImageBitmap(b); });
                } catch (Exception ignored) { }
            });
        }
    }

    /** The placeholder: a TV and the channel number, for ATSC 1.0 and programs without art. */
    private static final class TvArt extends Drawable {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG), text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final String label;
        private final float d;
        private final int tint;

        TvArt(Context c, String channel, int standard) {
            d = c.getResources().getDisplayMetrics().density;
            label = channel == null ? "" : channel;
            tint = standard == 3 ? 0xFF2A3A55 : 0xFF3A3A3E;
            text.setColor(0xCCFFFFFF);
            text.setTextAlign(Paint.Align.CENTER);
            text.setTypeface(Ui.MEDIUM);
        }

        @Override public void draw(Canvas canvas) {
            android.graphics.Rect b = getBounds();
            float w = b.width(), h = b.height(), cx = b.exactCenterX(), cy = b.top + h * 0.44f;
            p.setStyle(Paint.Style.FILL);
            p.setShader(new LinearGradient(0, b.top, 0, b.bottom, tint, 0xFF161618, Shader.TileMode.CLAMP));
            canvas.drawRect(b, p);
            p.setShader(null);
            float tw = Math.min(w * 0.5f, 64 * d), th = tw * 0.62f;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(2, 2.5f * d));
            p.setColor(0xCCFFFFFF);
            p.setStrokeCap(Paint.Cap.ROUND);
            canvas.drawRoundRect(cx - tw / 2, cy - th / 2, cx + tw / 2, cy + th / 2, 6 * d, 6 * d, p);
            canvas.drawLine(cx - tw * 0.18f, cy - th / 2 - tw * 0.16f, cx, cy - th / 2, p);   // antenna
            canvas.drawLine(cx + tw * 0.18f, cy - th / 2 - tw * 0.16f, cx, cy - th / 2, p);
            canvas.drawLine(cx - tw * 0.22f, cy + th / 2 + 5 * d, cx + tw * 0.22f, cy + th / 2 + 5 * d, p);   // stand
            if (!label.isEmpty()) {
                text.setTextSize(Math.min(w * 0.13f, 18 * d));
                canvas.drawText(label, cx, cy + th / 2 + 30 * d, text);
            }
        }

        @Override public void setAlpha(int a) { p.setAlpha(a); }
        @Override public void setColorFilter(ColorFilter f) { p.setColorFilter(f); }
        @Override public int getOpacity() { return PixelFormat.OPAQUE; }
        @Override public int getIntrinsicWidth() { return -1; }
        @Override public int getIntrinsicHeight() { return -1; }
    }
}
