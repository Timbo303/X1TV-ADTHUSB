// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Locale;

/** The bar over a playing recording: title, where it is, and the remote's controls. */
final class PlaybackBar extends LinearLayout {
    private final TextView title, detail, time, hint;
    private final Progress progress;

    PlaybackBar(Context c) {
        super(c);
        setOrientation(VERTICAL);
        setBackground(Ui.panel(c));
        setPadding(Ui.dp(c, 30), Ui.dp(c, 22), Ui.dp(c, 30), Ui.dp(c, 20));
        title = Ui.text(c, 26, Ui.TEXT, Ui.BOLD);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        addView(title);
        detail = Ui.text(c, 15, Ui.TEXT_2, Ui.REGULAR);
        detail.setSingleLine(true);
        addView(detail, Ui.margins(c, 0, 4, 0, 14));
        LinearLayout row = Ui.row(c);
        progress = new Progress(c);
        row.addView(progress, new LayoutParams(0, Ui.dp(c, 10), 1));
        time = Ui.text(c, 16, Ui.TEXT, Ui.MEDIUM);
        time.setPadding(Ui.dp(c, 18), 0, 0, 0);
        row.addView(time);
        addView(row, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        hint = Ui.text(c, 14, Ui.TEXT_3, Ui.REGULAR);
        addView(hint, Ui.margins(c, 0, 14, 0, 0));
        setVisibility(GONE);
    }

    void show(RecordingPlayer p) {
        Dvr.Recording r = p.recording;
        title.setText((p.paused() ? "❚❚  " : "▶  ") + r.title());
        detail.setText(r.info.optString("channel") + " " + r.info.optString("name")
                + (r.fromProtected() ? "  ·  Protected" : ""));
        long pos = p.positionUs(), dur = p.durationUs;
        time.setText(clock(pos) + (dur > 0 ? "  /  " + clock(dur) : ""));
        progress.set(dur > 0 ? pos / (float) dur : 0);
        hint.setText("OK  " + (p.paused() ? "Play" : "Pause") + "    ·    ◀  Back 10 s    ·    ▶  Ahead 30 s    ·    Back  Recordings");
    }

    private static String clock(long us) {
        long s = Math.max(0, us / 1_000_000);
        return s >= 3600 ? String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
                : String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    private static final class Progress extends View {
        private float done;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Progress(Context c) { super(c); }
        void set(float f) { done = Math.max(0, Math.min(1, f)); invalidate(); }
        @Override protected void onDraw(Canvas canvas) {
            float h = getHeight(), r = h / 2;
            p.setColor(0x33FFFFFF);
            canvas.drawRoundRect(new RectF(0, 0, getWidth(), h), r, r, p);
            p.setColor(Ui.ACCENT);
            canvas.drawRoundRect(new RectF(0, 0, Math.max(h, getWidth() * done), h), r, r, p);
        }
    }
}
