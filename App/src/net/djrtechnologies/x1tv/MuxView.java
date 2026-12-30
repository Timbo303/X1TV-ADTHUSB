// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.View;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The ATSC 1.0 multiplex page of Signal Info: every PID of the tuned transport stream, as the
 * engine counts its packets (Engine.pids), largest share first. One colour-coded bar shows how the
 * multiplex is spent, a legend totals it by kind, and each row names what the PID carries (from
 * the PAT, PMTs and PSIP's MGT), the channel it belongs to, its rate and share. Rates are measured
 * over the last update interval and scaled to the multiplex rate the engine times by PCR.
 */
final class MuxView extends View {
    static final class Row {
        int pid, errors, kind, program, type, table, flags, category;
        long packets;
        double share, bps;
        String label = "", detail = "", channel = "";
        int color;
    }

    private static final int NULL_PID = 0x1fff;
    // 0 video, 1 audio, 2 signaling, 3 data, 4 null, 5 unknown
    private static final String[] CATEGORY = {"Video", "Audio", "PSI / PSIP", "Data", "Null", "Unknown"};
    // One colour per kind of PID; segments of the same kind are told apart by a hairline.
    private static final int[] CATEGORY_COLOR = {0xFF0A84FF, 0xFFFF9F0A, 0xFFBF5AF2, 0xFF30D158, 0xFF636366, 0xFFFF6482};

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint measure = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final Path clip = new Path();
    private final Map<Integer, Long> lastPackets = new HashMap<>();
    private final Map<Integer, Double> smoothed = new HashMap<>();
    private final Map<Integer, Float> drawn = new HashMap<>();     // shares as drawn, easing to the new ones
    private long lastAt;
    private List<Row> rows = new ArrayList<>();
    private final double[] byCategory = new double[6];
    private int tsid = -1, programs, offset;
    private long ccErrors;
    private double total, payload, window;
    private boolean pcrTimed, measuring = true;

    MuxView(Context c) {
        super(c);
        paint.setFontFeatureSettings("tnum");   // figures that line up in columns
    }

    private float dp(float v) { return Ui.dp(getContext(), v); }

    /** A new tune: rates start over. */
    void reset() {
        lastPackets.clear();
        smoothed.clear();
        drawn.clear();
        lastAt = 0;
        rows = new ArrayList<>();
        Arrays.fill(byCategory, 0);
        measuring = true;
        offset = 0;
        tsid = -1;
        programs = 0;
        ccErrors = 0;
        total = payload = 0;
        invalidate();
    }

    // Layout, top to bottom (dp).
    private static final float BAR_TOP = 74, BAR_H = 22, LEGEND_TOP = 110, COLUMNS_Y = 180, ROWS_TOP = 190, ROW_H = 38;

    /** Rows that fit, for scrolling. */
    int visibleRows() { return Math.max(1, (int) ((getHeight() - dp(ROWS_TOP)) / dp(ROW_H))); }
    int rowCount() { return rows.size(); }
    void setOffset(int offset) { this.offset = Math.max(0, Math.min(offset, Math.max(0, rows.size() - visibleRows()))); invalidate(); }
    int offset() { return offset; }

    /** Takes a new Engine.pids() snapshot. channels: to name each program by its virtual channel. */
    void update(String text, Engine.Status s, List<Channel> channels, Channel current) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (lastAt != 0 && now - lastAt < 700) { invalidate(); return; }   // a key press, not a new sample
        List<Row> list = new ArrayList<>();
        long allDelta = 0;
        Map<Integer, Long> deltas = new HashMap<>();
        for (String line : (text == null ? "" : text).split("\n")) {
            String[] f = line.trim().split(" ");
            try {
                if (f[0].equals("T") && f.length >= 5) {
                    tsid = Integer.parseInt(f[1]);
                    ccErrors = Long.parseLong(f[3]);
                    programs = Integer.parseInt(f[4]);
                } else if (f[0].equals("P") && f.length >= 9) {
                    Row row = new Row();
                    row.pid = Integer.parseInt(f[1]);
                    row.packets = Long.parseLong(f[2]);
                    row.errors = Integer.parseInt(f[3]);
                    row.kind = Integer.parseInt(f[4]);
                    row.program = Integer.parseInt(f[5]);
                    row.type = Integer.parseInt(f[6]);
                    row.table = Integer.parseInt(f[7]);
                    row.flags = Integer.parseInt(f[8]);
                    Long before = lastPackets.get(row.pid);
                    long d = before == null || lastAt == 0 ? 0 : Math.max(0, row.packets - before);
                    deltas.put(row.pid, d);
                    allDelta += d;
                    lastPackets.put(row.pid, row.packets);
                    list.add(row);
                }
            } catch (RuntimeException ignored) { }
        }
        boolean first = lastAt == 0;
        double seconds = first ? 0 : (now - lastAt) / 1000.0;
        lastAt = now;
        if (first || allDelta == 0) {   // nothing to measure against yet: list what is there
            if (measuring) {
                for (Row row : list) describe(row, channels, current);
                Collections.sort(list, (a, b) -> Integer.compare(a.pid, b.pid));
                colour(list);
                rows = list;
            }
            invalidate();
            return;
        }
        measuring = false;
        pcrTimed = s != null && s.rateClock == 1;
        window = s != null ? s.rateSeconds : 0;
        total = s != null && s.rateClock != 0 && s.rateAll > 0 ? s.rateAll : allDelta * 1504.0 / seconds;
        double sum = 0;
        for (Row row : list) {
            double share = deltas.get(row.pid) / (double) allDelta;
            Double was = smoothed.get(row.pid);
            share = was == null ? share : was * 0.5 + share * 0.5;   // steadier, still live
            smoothed.put(row.pid, share);
            row.share = share;
            sum += share;
            describe(row, channels, current);
        }
        for (Row row : list) { row.share = sum > 0 ? row.share / sum : 0; row.bps = row.share * total; }
        Collections.sort(list, (a, b) -> a.share != b.share ? Double.compare(b.share, a.share) : Integer.compare(a.pid, b.pid));
        colour(list);
        Arrays.fill(byCategory, 0);
        for (Row row : list) byCategory[row.category] += row.bps;
        payload = total - byCategory[4];
        rows = list;
        setOffset(offset);
        invalidate();
    }

    private static int category(Row row) {
        if (row.pid == NULL_PID) return 4;
        if (row.pid == 0 || row.pid == 1 || row.pid == 0x1ffb || row.kind == 2 || row.kind == 3 || row.table != 0) return 2;
        if (row.kind == 4 || isVideo(row.type)) return 0;
        if (row.kind == 5 || isAudio(row.type)) return 1;
        if (row.type != 0 || (row.flags & 1) != 0) return 3;
        return 5;
    }

    private static boolean isVideo(int t) { return t == 0x01 || t == 0x02 || t == 0x10 || t == 0x1b || t == 0x24 || t == 0x80 || t == 0xea || t == 0x42 || t == 0xd2; }
    private static boolean isAudio(int t) { return t == 0x03 || t == 0x04 || t == 0x0f || t == 0x11 || t == 0x81 || t == 0x87 || t == 0x82 || t == 0x85 || t == 0x8a || t == 0x2d; }

    private static String streamName(int t) {
        switch (t) {
            case 0x01: return "MPEG-1 Video";
            case 0x02: case 0x80: return "MPEG-2 Video";
            case 0x10: return "MPEG-4 Video";
            case 0x1b: return "H.264 Video";
            case 0x24: return "HEVC Video";
            case 0x42: case 0xd2: return "AVS Video";
            case 0xea: return "VC-1 Video";
            case 0x03: return "MPEG-1 Audio";
            case 0x04: return "MPEG-2 Audio";
            case 0x0f: return "AAC Audio";
            case 0x11: return "AAC LATM Audio";
            case 0x81: return "AC-3 Audio";
            case 0x87: return "E-AC-3 Audio";
            case 0x82: case 0x85: case 0x8a: return "DTS Audio";
            case 0x2d: return "MPEG-H Audio";
            case 0x05: return "Private Sections";
            case 0x06: return "Private Data";
            case 0x0b: case 0x0c: case 0x0d: return "DSM-CC Data";
            case 0x86: return "SCTE-35 Cues";
            case 0x95: return "Data Service Table";
            case 0xc2: return "Synchronous Data";
            default: return t == 0 ? "" : String.format(Locale.US, "Stream Type 0x%02X", t);
        }
    }

    private static void describe(Row row, List<Channel> channels, Channel current) {
        String channel = "";
        if (row.program > 0 && current != null)
            for (Channel c : channels)
                if (c.standard == 1 && c.rf == current.rf && c.number == row.program) { channel = c.numberLabel() + " " + c.name; break; }
        if (channel.isEmpty() && row.program > 0) channel = "Program " + row.program;
        row.channel = channel;
        List<String> notes = new ArrayList<>();
        if ((row.flags & 1) != 0) notes.add("Carries PCR");
        if ((row.flags & 2) != 0) notes.add("Scrambled");
        if (row.pid == NULL_PID) { row.label = "Null Packets"; row.detail = "Stuffing · unused capacity"; }
        else if (row.pid == 0) { row.label = "PAT"; row.detail = "Program association table"; }
        else if (row.pid == 1) { row.label = "CAT"; row.detail = "Conditional access table"; }
        else if (row.pid == 0x1ffb) { row.label = "PSIP Base"; row.detail = "MGT · VCT · STT · RRT"; }
        else if (row.kind == 2) { row.label = "PMT"; row.detail = "Program map table"; }
        else if (row.table >= 0x100 && row.table <= 0x17f) {
            int k = row.table - 0x100;
            row.label = "EIT-" + k; row.detail = "Guide, hours " + k * 3 + "–" + (k * 3 + 3);
        }
        else if (row.table >= 0x200 && row.table <= 0x27f) { row.label = "ETT-" + (row.table - 0x200); row.detail = "Guide descriptions"; }
        else if (row.table == 4) { row.label = "Channel ETT"; row.detail = "Channel descriptions"; }
        else if (row.table != 0) { row.label = "PSIP"; row.detail = String.format(Locale.US, "MGT table 0x%04X", row.table); }
        else if (row.type != 0) { row.label = streamName(row.type); row.detail = ""; }
        else if ((row.flags & 1) != 0) { row.label = "PCR"; row.detail = "Program clock reference"; notes.remove("Carries PCR"); }
        else if (row.kind == 3) { row.label = "PSIP"; row.detail = "Tables"; }
        else { row.label = "Unreferenced"; row.detail = "Not in the PAT, PMTs or MGT"; }
        if (!notes.isEmpty()) row.detail = (row.detail.isEmpty() ? "" : row.detail + " · ") + TextUtils.join(" · ", notes);
    }

    private static void colour(List<Row> list) {
        for (Row row : list) row.color = CATEGORY_COLOR[row.category = category(row)];
    }

    private static String rate(double bps) {
        return bps >= 1e6 ? String.format(Locale.US, "%.2f Mbps", bps / 1e6)
                : bps >= 1e3 ? String.format(Locale.US, "%.0f kbps", bps / 1e3) : String.format(Locale.US, "%.0f bps", bps);
    }

    private static String percent(double share) {
        return String.format(Locale.US, share >= 0.995 ? "100%%" : share >= 0.1 ? "%.0f%%" : "%.1f%%", share * 100);
    }

    // Drawing helpers.

    private void font(float sp, int color, Typeface face) {
        paint.setStyle(Paint.Style.FILL);
        paint.setTypeface(face);
        paint.setTextSize(dp(sp));
        paint.setColor(color);
    }

    /** Draws text with the font set by font(); returns its width. max > 0 ellipsizes. */
    private float text(Canvas c, String s, float x, float y, Paint.Align align, float max) {
        paint.setTextAlign(align);
        if (max > 0 && paint.measureText(s) > max) {
            measure.set(paint);
            s = TextUtils.ellipsize(s, measure, max, TextUtils.TruncateAt.END).toString();
        }
        c.drawText(s, x, y, paint);
        return paint.measureText(s);
    }

    private void fill(Canvas c, float l, float t, float rr, float b, float radius, int color) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        r.set(l, t, rr, b);
        c.drawRoundRect(r, radius, radius, paint);
    }

    /** A pill with text, right edge at x; returns its left edge. */
    private float pill(Canvas c, String s, float right, float top, int fg, int bg) {
        font(13, fg, Ui.MEDIUM);
        float w = paint.measureText(s) + dp(22), h = dp(26);
        fill(c, right - w, top, right, top + h, h / 2, bg);
        paint.setColor(fg);
        text(c, s, right - w / 2, top + h / 2 + dp(4.5f), Paint.Align.CENTER, 0);
        return right - w;
    }

    private float eased(Row row) {
        Float was = drawn.get(row.pid);
        float target = (float) row.share, now = was == null ? target : was + (target - was) * 0.22f;
        if (Math.abs(now - target) < 0.0005f) now = target;
        drawn.put(row.pid, now);
        return now;
    }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), cw = w - dp(16);   // the right 16 dp: the scroll bar
        boolean moving = false;

        // Header: the multiplex rate, and what part of it is payload.
        font(34, Ui.TEXT, Ui.BOLD);
        text(c, total > 0 ? rate(total) : "—", 0, dp(34), Paint.Align.LEFT, 0);
        font(14, Ui.TEXT_2, Ui.MEDIUM);
        String sub = total > 0 ? "Payload " + rate(payload) + "  ·  " + percent(payload / total) : "Measuring the multiplex…";
        if (total > 0 && pcrTimed) sub += String.format(Locale.US, "  ·  PCR-timed over %.1f s", window);
        text(c, sub, 0, dp(58), Paint.Align.LEFT, cw * 0.62f);
        float at = pill(c, ccErrors == 0 ? "No CC errors" : ccErrors + (ccErrors == 1 ? " CC error" : " CC errors"), cw, dp(6),
                ccErrors == 0 ? Ui.GOOD : Ui.POOR, ccErrors == 0 ? 0x2635D07F : 0x33FF5D5D);
        at = pill(c, programs + (programs == 1 ? " program" : " programs"), at - dp(8), dp(6), Ui.TEXT, Ui.REST);
        if (tsid >= 0) pill(c, "TSID " + tsid, at - dp(8), dp(6), Ui.TEXT, Ui.REST);
        font(13, Ui.TEXT_3, Ui.MEDIUM);
        if (!rows.isEmpty()) text(c, rows.size() + " PIDs", cw, dp(58), Paint.Align.RIGHT, 0);

        // The multiplex as one bar, largest share first.
        float barTop = dp(BAR_TOP), barBottom = barTop + dp(BAR_H), radius = dp(BAR_H) / 2;
        fill(c, 0, barTop, cw, barBottom, radius, Ui.REST);
        if (!measuring && !rows.isEmpty()) {
            c.save();
            clip.reset();
            r.set(0, barTop, cw, barBottom);
            clip.addRoundRect(r, radius, radius, Path.Direction.CW);
            c.clipPath(clip);
            float x = 0;
            for (Row row : rows) {
                float share = eased(row);
                if (share != (float) row.share) moving = true;
                float seg = share * cw;
                if (seg <= 0) continue;
                paint.setColor(row.color);
                c.drawRect(x, barTop, Math.min(cw, x + seg), barBottom, paint);
                x += seg;
                if (seg > dp(3) && x < cw - dp(1)) {   // a hairline between segments
                    paint.setColor(0xFF242426);
                    c.drawRect(x - dp(2), barTop, x, barBottom, paint);
                }
            }
            c.restore();
        }

        // Legend: the bar totalled by kind, biggest first.
        Integer[] order = {0, 1, 2, 3, 4, 5};
        Arrays.sort(order, (a, b) -> Double.compare(byCategory[b], byCategory[a]));
        int shown = 0;
        for (Integer k : order) if (byCategory[k] > 0 && shown < 5) shown++;
        if (shown == 0) { order = new Integer[]{0, 1, 2, 4}; shown = 4; }
        float cellW = cw / Math.max(4, shown), top = dp(LEGEND_TOP);
        for (int i = 0; i < shown; i++) {
            int k = order[i];
            float x = i * cellW;
            fill(c, x, top + dp(2), x + dp(10), top + dp(12), dp(3), CATEGORY_COLOR[k]);
            font(13, Ui.TEXT_2, Ui.MEDIUM);
            text(c, CATEGORY[k], x + dp(18), top + dp(12), Paint.Align.LEFT, cellW - dp(24));
            font(17, Ui.TEXT, Ui.MEDIUM);
            float vw = text(c, total > 0 ? rate(byCategory[k]) : "—", x + dp(18), top + dp(36), Paint.Align.LEFT, 0);
            if (total > 0) {
                font(13, Ui.TEXT_3, Ui.REGULAR);
                text(c, percent(byCategory[k] / total), x + dp(18) + vw + dp(8), top + dp(36), Paint.Align.LEFT, 0);
            }
        }

        // Column headings.
        float pidX = dp(16), nameX = dp(104), barW = dp(170), shareX = cw - dp(8), rateX = cw - dp(72), barX = rateX - dp(96) - barW;
        font(12, Ui.TEXT_3, Ui.MEDIUM);
        float hy = dp(COLUMNS_Y);
        text(c, "PID", pidX, hy, Paint.Align.LEFT, 0);
        text(c, "STREAM", nameX, hy, Paint.Align.LEFT, 0);
        text(c, "SHARE OF MUX", barX, hy, Paint.Align.LEFT, 0);
        text(c, "RATE", rateX, hy, Paint.Align.RIGHT, 0);
        text(c, "%", shareX, hy, Paint.Align.RIGHT, 0);
        paint.setColor(Ui.STROKE);
        c.drawRect(0, hy + dp(6), cw, hy + dp(7), paint);

        // One row per PID.
        float y = dp(ROWS_TOP), rowH = dp(ROW_H);
        int visible = visibleRows();
        double most = rows.isEmpty() ? 0 : rows.get(0).share;
        if (rows.isEmpty()) {
            font(15, Ui.TEXT_3, Ui.MEDIUM);
            text(c, "Waiting for packets…", cw / 2, y + rowH * 2, Paint.Align.CENTER, 0);
        }
        for (int i = offset; i < rows.size() && i < offset + visible; i++, y += rowH) {
            Row row = rows.get(i);
            float mid = y + rowH / 2;
            if ((i - offset) % 2 == 0) fill(c, 0, y + dp(2), cw, y + rowH - dp(2), dp(8), 0x0AFFFFFF);
            fill(c, dp(4), mid - dp(11), dp(8), mid + dp(11), dp(2), row.color);   // the row's colour, as in the bar
            font(15, Ui.TEXT, Ui.MONO);
            text(c, String.format(Locale.US, "0x%04X", row.pid), pidX, mid - dp(1), Paint.Align.LEFT, 0);
            font(11, Ui.TEXT_3, Ui.MONO);
            text(c, String.valueOf(row.pid), pidX, mid + dp(13), Paint.Align.LEFT, 0);

            float nameMax = barX - nameX - dp(16);
            font(15, Ui.TEXT, Ui.MEDIUM);
            float lw = text(c, row.label, nameX, mid - dp(1), Paint.Align.LEFT, nameMax);
            if (!row.channel.isEmpty() && lw + dp(60) < nameMax) {   // the channel, as a tag
                font(12, Ui.TEXT_2, Ui.MEDIUM);
                float room = nameMax - lw - dp(10) - dp(14);
                String ch = row.channel;
                if (paint.measureText(ch) > room) { measure.set(paint); ch = TextUtils.ellipsize(ch, measure, room, TextUtils.TruncateAt.END).toString(); }
                float tw = paint.measureText(ch) + dp(14), tx = nameX + lw + dp(10);
                fill(c, tx, mid - dp(16), tx + tw, mid + dp(2), dp(5), Ui.REST);
                paint.setColor(Ui.TEXT_2);
                text(c, ch, tx + dp(7), mid - dp(3), Paint.Align.LEFT, 0);
            }
            String detail = row.detail;
            boolean bad = row.errors > 0;
            if (bad) detail = row.errors + (row.errors == 1 ? " CC error" : " CC errors") + (detail.isEmpty() ? "" : " · " + detail);
            font(12, bad ? Ui.POOR : Ui.TEXT_3, Ui.REGULAR);
            text(c, detail, nameX, mid + dp(14), Paint.Align.LEFT, nameMax);

            // Its share, against the largest.
            fill(c, barX, mid - dp(3), barX + barW, mid + dp(3), dp(3), Ui.REST);
            if (most > 0 && !measuring) {
                Float d = drawn.get(row.pid);
                float share = d != null ? d : (float) row.share;
                fill(c, barX, mid - dp(3), barX + Math.max(dp(3), (float) (barW * Math.min(1, share / most))), mid + dp(3), dp(3), row.color);
            }
            font(15, Ui.TEXT, Ui.REGULAR);
            text(c, measuring ? "—" : rate(row.bps), rateX, mid + dp(5), Paint.Align.RIGHT, 0);
            font(15, Ui.TEXT_2, Ui.MEDIUM);
            text(c, measuring ? "" : percent(row.share), shareX, mid + dp(5), Paint.Align.RIGHT, 0);
        }

        // Scroll bar.
        if (rows.size() > visible) {
            float trackTop = dp(ROWS_TOP) + dp(4), trackBottom = dp(ROWS_TOP) + visible * rowH - dp(4), h = trackBottom - trackTop;
            float thumb = Math.max(dp(24), h * visible / rows.size());
            float t = trackTop + (h - thumb) * offset / Math.max(1, rows.size() - visible);
            fill(c, w - dp(5), trackTop, w - dp(1), trackBottom, dp(2), Ui.STROKE);
            fill(c, w - dp(5), t, w - dp(1), t + thumb, dp(2), Ui.TEXT_3);
        }
        if (moving) postInvalidateOnAnimation();
    }
}
