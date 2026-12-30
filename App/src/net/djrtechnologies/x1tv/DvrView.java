// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** The DVR's small panels: what's scheduled, and where recordings are stored. Recordings are in RecordingsView. */
final class DvrView extends LinearLayout {
    interface Host {
        void onDvrCancel(Dvr.Scheduled s);
        void onDvrLocation(String id);
    }

    private final Host host;
    private final TextView title, subtitle, hint;
    private final LinearLayout list;
    private final ScrollView scroll;
    private Runnable back;   // what Back does inside the panel; null closes it
    private final DateFormat when = new SimpleDateFormat("EEE MMM d  ·  h:mm a", Locale.getDefault());

    DvrView(Context c, Host host) {
        super(c);
        this.host = host;
        setOrientation(VERTICAL);
        setBackground(Ui.panel(c));
        setPadding(Ui.dp(c, 22), Ui.dp(c, 26), Ui.dp(c, 22), Ui.dp(c, 20));
        title = Ui.text(c, 26, Ui.TEXT, Ui.BOLD);
        title.setPadding(Ui.dp(c, 18), 0, 0, 0);
        addView(title);
        subtitle = Ui.text(c, 15, Ui.TEXT_2, Ui.REGULAR);
        subtitle.setPadding(Ui.dp(c, 18), Ui.dp(c, 6), 0, Ui.dp(c, 16));
        addView(subtitle);
        scroll = new ScrollView(c);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        list = Ui.column(c);
        scroll.addView(list, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addView(scroll, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, 470)));
        hint = Ui.text(c, 14, Ui.TEXT_3, Ui.REGULAR);
        hint.setPadding(Ui.dp(c, 18), Ui.dp(c, 14), 0, 0);
        addView(hint);
        setVisibility(GONE);
    }

    /** Back inside the panel; false when it should close. */
    boolean back() {
        Runnable b = back;
        if (b == null) return false;
        b.run();
        return true;
    }

    /** What's scheduled to record; OK cancels one. Opened over the Recordings gallery. */
    void showScheduled(Dvr dvr) {
        back = null;
        title.setText("Scheduled");
        subtitle.setText("Recordings set from the Guide. One tuner: one recording at a time.");
        hint.setText("OK  Cancel a recording    ·    Back  Recordings");
        list.removeAllViews();
        List<Dvr.Scheduled> sched = dvr.schedule();
        for (Dvr.Scheduled x : sched)
            row(x.title, x.label + "  ·  " + when.format(new Date(x.start * 1000)) + "\nOK  Cancel this recording", Ui.TEXT,
                    () -> host.onDvrCancel(x));
        if (sched.isEmpty())
            row("Nothing scheduled", "Press OK on a show later in the Guide to record it.", Ui.TEXT_2, null);
        focusFirst();
    }

    void showStorage(Dvr dvr) {
        back = null;
        title.setText("Storage");
        subtitle.setText("Recordings go to the selected drive. Plug in a USB drive and it appears here.");
        hint.setText("OK  Save recordings here    ·    Back  Close");
        list.removeAllViews();
        String chosen = dvr.location().id;
        List<Dvr.Recording> recs = dvr.recordings();
        for (Dvr.Location l : dvr.locations()) {
            long mine = 0;
            for (Dvr.Recording r : recs) if (r.file.getPath().startsWith(l.dir.getPath())) mine += r.file.length();
            String detail = Dvr.size(l.free) + " free of " + Dvr.size(l.total) + "  ·  about " + hours(l.free) + " of HD"
                    + (mine > 0 ? "\nRecordings here: " + Dvr.size(mine) : "") + (l.removable ? "\nRemovable" : "");
            View v = row((l.id.equals(chosen) ? "✓  " : "") + l.label, detail, Ui.TEXT, () -> { host.onDvrLocation(l.id); showStorage(dvr); });
            ((LinearLayout) v).addView(new Meter(getContext(), l.total <= 0 ? 0 : 1f - l.free / (float) l.total),
                    new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(getContext(), 14)));
        }
        focusFirst();
    }

    private static String hours(long bytes) {
        double h = bytes / (2.6 * (1L << 30));   // ~6 Mb/s, between ATSC 3.0 HEVC and ATSC 1.0 MPEG-2
        return h >= 10 ? Math.round(h) + " hours" : String.format(Locale.US, "%.1f hours", h);
    }

    private View row(String label, String detail, int color, Runnable action) {
        Context c = getContext();
        LinearLayout item = Ui.column(c);
        item.setFocusable(true);
        item.setBackground(Ui.focusable(c, 14));
        item.setPadding(Ui.dp(c, 18), Ui.dp(c, 13), Ui.dp(c, 18), Ui.dp(c, 13));
        TextView t = Ui.text(c, 19, color, Ui.MEDIUM);
        t.setText(label);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        t.setDuplicateParentStateEnabled(true);
        t.setTextColor(Ui.onFocus(color));
        item.addView(t);
        if (!detail.isEmpty()) {
            TextView v = Ui.text(c, 14, Ui.TEXT_2, Ui.REGULAR);
            v.setText(detail);
            v.setMaxLines(3);
            v.setDuplicateParentStateEnabled(true);
            v.setTextColor(Ui.onFocus(Ui.TEXT_2));
            item.addView(v, Ui.margins(c, 0, 4, 0, 0));
        }
        if (action != null) item.setOnClickListener(x -> action.run());
        LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, Ui.dp(c, 6));
        list.addView(item, lp);
        return item;
    }

    private void focusFirst() {
        scroll.scrollTo(0, 0);
        for (int i = 0; i < list.getChildCount(); i++)
            if (list.getChildAt(i).isFocusable()) { list.getChildAt(i).requestFocus(); return; }
    }

    /** How full a drive is. */
    private static final class Meter extends View {
        private final float used;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Meter(Context c, float used) { super(c); this.used = Math.max(0, Math.min(1, used)); setPadding(0, Ui.dp(c, 8), 0, 0); }
        @Override protected void onDraw(Canvas canvas) {
            float top = getPaddingTop(), h = getHeight() - top, r = h / 2;
            p.setColor(0x26FFFFFF);
            canvas.drawRoundRect(new RectF(0, top, getWidth(), top + h), r, r, p);
            p.setColor(used > 0.9f ? Ui.POOR : used > 0.75f ? Ui.FAIR : Ui.ACCENT);
            canvas.drawRoundRect(new RectF(0, top, Math.max(h, getWidth() * used), top + h), r, r, p);
        }
    }
}
