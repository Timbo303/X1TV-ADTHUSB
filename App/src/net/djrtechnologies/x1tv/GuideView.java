// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.View;
import java.io.File;
import java.net.URI;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Full-screen program guide in The Offline App X1's layout, drawn on one canvas; live TV shows through its corner. */
final class GuideView extends View {
    interface Host {
        boolean canWatch(Channel c);
        void onGuideTune(Channel c);
        void onBroadcasterApp(Channel c);
        void onGuideClose();
        /** OK on a show that hasn't started: schedule (or cancel) its recording. Returns whether it's scheduled. */
        boolean onGuideRecord(Channel c, Guide.Program p);
        /** 0 nothing, 1 scheduled, 2 recording now. */
        int recordState(Channel c, Guide.Program p);
        /** False while a recording holds the tuner on another RF: drawn dimmed. */
        boolean reachable(Channel c);
        /** A broadcaster app X1 TV can run now (internet apps only while Internet services are on). */
        boolean hasApp(Channel c);
    }

    private static final long SLOT = 30 * 60;          // seconds per column

    private final Guide guide;
    private final Host host;
    private final List<Channel> rows = new ArrayList<>();
    private Channel playing;
    private int row, top;
    private long windowStart, focusTime;
    private Guide.Program focused;
    private final Artwork artwork;
    private final Map<String, Bitmap> logos = new HashMap<>();

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF rect = new RectF();
    private final java.text.DateFormat timeFormat, dayFormat;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            invalidate();
            postDelayed(this, 30_000);
        }
    };

    GuideView(Context c, Guide guide, Host host) {
        super(c);
        this.guide = guide;
        this.host = host;
        artwork = new Artwork(this);
        setFocusable(true);
        timeFormat = Ui.clockFormat();
        dayFormat = new java.text.SimpleDateFormat("EEE, MMM d", Locale.getDefault());
    }

    private float dp(float v) { return v * getResources().getDisplayMetrics().density; }

    private float sp(float v) { return v * getResources().getDisplayMetrics().scaledDensity; }

    private static long now() { return System.currentTimeMillis() / 1000; }

    void open(List<Channel> channels, Channel current) {
        rows.clear();
        rows.addAll(channels);
        playing = current;
        row = Math.max(0, current == null ? 0 : rows.indexOf(current));
        top = Math.max(0, row - 1);
        windowStart = now() / SLOT * SLOT;
        focusTime = now();
        refocus();
        logos.clear();
        removeCallbacks(tick);
        post(tick);
        invalidate();
    }

    void closed() { removeCallbacks(tick); artwork.close(); }
    /** Internet services changed: internet art hides or comes back (it stays cached). */
    void internetChanged() { artwork.refresh(); invalidate(); }
    void shutdown() { closed(); artwork.shutdown(); }

    /** New guide data arrived. */
    void refresh() {
        logos.clear();
        refocus();
        invalidate();
    }

    private String key(Channel c) { return c.numberLabel(); }

    private List<Guide.Program> programs(Channel c) {
        return cells(c, windowStart, windowStart + window());
    }

    private void refocus() {
        focused = null;
        if (rows.isEmpty()) return;
        long at = Math.max(focusTime, windowStart);
        for (Guide.Program p : programs(rows.get(row))) {
            if (p.start <= at && p.end > at) { focused = p; break; }
            if (focused == null && p.start > at) focused = p;
        }
        artwork.request(focused == null || isPlaceholder(focused) ? "" : focused.image);
        artFade = -1;
    }

    // ------------------------------------------------------------------ keys

    boolean key(int code, KeyEvent event) {
        if (code == KeyEvent.KEYCODE_PROG_RED && !rows.isEmpty()) {
            host.onBroadcasterApp(rows.get(row));
            return true;
        }
        if (rows.isEmpty()) return false;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP: moveRow(-1); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: moveRow(1); return true;
            case KeyEvent.KEYCODE_CHANNEL_UP: case KeyEvent.KEYCODE_PAGE_UP: moveRow(-visibleRows()); return true;
            case KeyEvent.KEYCODE_CHANNEL_DOWN: case KeyEvent.KEYCODE_PAGE_DOWN: moveRow(visibleRows()); return true;
            case KeyEvent.KEYCODE_DPAD_LEFT: moveTime(-1); return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT: moveTime(1); return true;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD: shiftWindow((int) (window() / SLOT)); return true;
            case KeyEvent.KEYCODE_MEDIA_REWIND: shiftWindow((int) (-window() / SLOT)); return true;
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_NUMPAD_ENTER:
                // A show that's on now: watch it. One later on: record it (OK again cancels).
                if (focused != null && !isPlaceholder(focused) && focused.start > now() && event.getRepeatCount() == 0) {
                    host.onGuideRecord(rows.get(row), focused);
                    invalidate();
                } else host.onGuideTune(rows.get(row));
                return true;
            case KeyEvent.KEYCODE_GUIDE:
                host.onGuideClose();
                return true;
            default:
                return false;
        }
    }

    private void moveRow(int delta) {
        row = Math.max(0, Math.min(rows.size() - 1, row + delta));
        int visible = visibleRows();
        if (row < top) top = row;
        if (row >= top + visible) top = row - visible + 1;
        expand = 0;   // each listing opens as it's reached
        expandFrame = 0;
        refocus();
        invalidate();
    }

    private void moveTime(int direction) {
        long from = now() / SLOT * SLOT;
        List<Guide.Program> list = cells(rows.get(row), from, from + 36 * 3600);
        Guide.Program target = null;
        if (focused != null) {
            int at = -1;
            for (int i = 0; i < list.size(); i++) if (list.get(i).start == focused.start) at = i;
            int next = at + direction;
            if (at >= 0 && next >= 0 && next < list.size()) target = list.get(next);
        }
        if (target == null || target.end <= now()) {    // Nothing listed there: step the clock instead.
            if (direction < 0 && windowStart <= now() / SLOT * SLOT) return;
            shiftWindow(direction);
            return;
        }
        focusTime = Math.max(target.start, now());
        long end = windowStart + window();
        while (target.start >= end - SLOT / 2 && target.start > windowStart) { windowStart += SLOT; end += SLOT; }
        while (target.end <= windowStart + SLOT / 2 && windowStart > now() / SLOT * SLOT) windowStart -= SLOT;
        focused = target;
        artwork.request(isPlaceholder(target) ? "" : target.image);
        artFade = -1;
        invalidate();
    }

    private void shiftWindow(int slots) {
        long earliest = now() / SLOT * SLOT;
        windowStart = Math.max(earliest, windowStart + slots * SLOT);
        focusTime = Math.max(windowStart, Math.min(focusTime + slots * SLOT, windowStart + window() - 1));
        if (slots < 0 && windowStart == earliest) focusTime = now();
        refocus();
        invalidate();
    }

    // ---------------------------------------------------------------- layout
    // The Offline App X1's guide (tvOS points × 2/3 = dp on the X1's 1280 dp-wide screen): live TV
    // in the upper-left corner, what's focused beside it, and the channel × time grid below. A focused
    // listing that has artwork grows taller and shows it, portrait, at its left.

    private float pad() { return dp(22); }
    private float heroTop() { return dp(18); }
    private float heroHeight() { return dp(169); }
    private float heroWidth() { return dp(300); }          // 16:9, as the live picture
    private float gridTop() { return heroTop() + heroHeight() + dp(14); }
    private float headerHeight() { return dp(39); }
    private float rowHeight() { return dp(63); }
    private float expandedExtra() { return dp(72); }       // the focused row with artwork: 135 dp tall
    private float channelWidth() { return dp(178); }
    private float hourWidth() { return dp(280); }

    /** Where the live picture goes while the guide is open, in this view's (and the root's) pixels. */
    RectF videoInset() {
        return new RectF(pad(), heroTop(), pad() + heroWidth(), heroTop() + heroHeight());
    }

    // Scrolling keeps room for one expanded row, so the list doesn't jump when artwork arrives.
    private int visibleRows() {
        float h = getHeight() - gridTop() - headerHeight() - dp(10) - expandedExtra();
        return Math.max(1, (int) (h / rowHeight()));
    }

    // 0 → 1 as the focused row opens for its artwork.
    private float expand;
    private long expandFrame;

    private float stepExpand() {
        Channel c = rows.isEmpty() ? null : rows.get(row);
        // Opens as soon as the listing is reached when it has art, not when the image arrives.
        float target = c != null && c.standard == 3 && focused != null && !isPlaceholder(focused) && artwork.expected() ? 1 : 0;
        long t = android.os.SystemClock.uptimeMillis();
        float dt = expandFrame == 0 ? 0 : Math.min(50, t - expandFrame) / 180f;   // ~180 ms open or close
        expandFrame = target == expand ? 0 : t;
        expand = target > expand ? Math.min(target, expand + dt) : Math.max(target, expand - dt);
        if (expand != target) postInvalidateOnAnimation();
        return expand;
    }

    private float gridLeft() { return pad() + channelWidth(); }
    private float gridRight() { return getWidth() - pad(); }

    /** Seconds across the grid: whole half hours at the Offline App's scale. */
    private long window() {
        int slots = Math.max(2, (int) ((getWidth() - 2 * pad() - channelWidth()) / (hourWidth() / 2)));
        return slots * SLOT;
    }

    // The time axis. Normally linear; while a listing is open, its span [axisA, axisB) widens to
    // axisW and the rest of the window shares what's left, so every row and the times along the top
    // stay in step with the opened card (a half hour is otherwise 140 dp, too narrow for its art).
    private long axisA, axisB;
    private float axisW = -1;

    private float timeX(long t) {
        float g = gridRight() - gridLeft();
        long span = window();
        if (axisW < 0 || axisB <= axisA || axisB - axisA >= span) return gridLeft() + g * (t - windowStart) / (float) span;
        float k = (g - axisW) / (float) (span - (axisB - axisA));   // px per second outside the open listing
        if (t <= axisA) return gridLeft() + (t - windowStart) * k;
        float x = gridLeft() + (axisA - windowStart) * k;
        if (t <= axisB) return x + axisW * (t - axisA) / (float) (axisB - axisA);
        return x + axisW + (t - axisB) * k;
    }

    /** Sets the axis for this frame from how far the focused listing has opened. */
    private void layoutAxis(float open) {
        axisW = -1;
        if (open <= 0 || focused == null) return;
        long end = windowStart + window();
        axisA = Math.max(windowStart, focused.start);
        axisB = Math.min(end, focused.end);
        if (axisB <= axisA) return;
        float g = gridRight() - gridLeft();
        float natural = g * (axisB - axisA) / (float) window();
        float wanted = Math.min(g * 0.6f, Math.max(natural, cardWidth()));
        axisW = natural + (wanted - natural) * open;
    }

    // ---------------------------------------------------------------- drawing

    private static final int GRID_BG = 0xFF0E0E0E, HEADER = 0xFF1A1A1A, CELL = 0xFF292929, CELL_FOCUS = 0xFF474747;
    private final android.graphics.Path hole = new android.graphics.Path();

    @Override protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        // Opaque, but with a rounded hole where the live picture shows through.
        RectF inset = videoInset();
        hole.reset();
        hole.addRoundRect(inset, dp(11), dp(11), android.graphics.Path.Direction.CW);
        canvas.save();
        canvas.clipOutPath(hole);
        fill.setColor(GRID_BG);
        canvas.drawRect(0, 0, w, h, fill);
        canvas.restore();
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(dp(1));
        ringPaint.setColor(0x24FFFFFF);
        canvas.drawRoundRect(inset, dp(11), dp(11), ringPaint);
        if (rows.isEmpty()) {
            drawText(canvas, "No channels yet. Choose Scan for channels in Settings.", gridLeft(), gridTop() + dp(80), 19,
                    Ui.TEXT_2, Ui.REGULAR, w);
            return;
        }
        drawDetails(canvas);
        drawGrid(canvas);
    }

    private void drawDetails(Canvas canvas) {
        Channel c = rows.get(row);
        Guide.Station st = guide.station(key(c), c.standard == 3);
        Guide.Program p = focused;
        float top = heroTop(), right = getWidth() - pad();
        float x = pad() + heroWidth() + dp(24), tw = right - x;
        // Top line: channel, and the clock at the right.
        text.setTextAlign(Paint.Align.RIGHT);
        drawText(canvas, timeFormat.format(new Date()), right, top + sp(19), 20, Ui.TEXT, Ui.BOLD, 0);
        text.setTextSize(sp(20));
        float clockW = text.measureText(timeFormat.format(new Date())) + dp(20);
        text.setTextAlign(Paint.Align.LEFT);
        String channelLine = c.numberLabel() + "  ·  " + (c.name.isEmpty() ? "Channel " + c.numberLabel() : c.name);
        if (st != null && !st.name.isEmpty() && !st.name.equalsIgnoreCase(c.name)) channelLine += "  ·  " + st.name;
        drawText(canvas, channelLine, x, top + sp(17), 15, 0xB3FFFFFF, Ui.MEDIUM, tw - clockW);
        String title = p != null ? p.title : c.internetOnly() ? "Internet channel" : c.isProtected ? "Protected channel"
                : placeholderTitle(c);
        drawText(canvas, title, x, top + sp(17) + dp(36), 22, Ui.TEXT, Ui.BOLD, tw);
        float ly = top + sp(17) + dp(50);
        List<String> chips = new ArrayList<>();
        boolean real = p != null && !isPlaceholder(p);
        if (real) {
            chips.add(timeFormat.format(new Date(p.start * 1000)) + " – " + timeFormat.format(new Date(p.end * 1000)));
            if (p.start <= now() && p.end > now()) chips.add(remaining(p.end - now()));
            else chips.add(duration(p.end - p.start));
            if (!p.genre.isEmpty()) chips.add(p.genre);
            if (!p.rating.isEmpty()) chips.add(p.rating);
            if (p.cc) chips.add("CC");
        }
        int rec = real ? host.recordState(c, p) : 0;
        if (rec == 2) chips.add("●  Recording");
        else if (rec == 1) chips.add("●  Will record");
        chips.add(c.standard == 3 ? "ATSC 3.0" : "ATSC 1.0");
        if (c.internetOnly()) chips.add(c.category == 3 ? "Broadcast app" : "Internet");
        else if (c.isProtected) chips.add("Protected");
        if (!c.internetOnly() && host.hasApp(c)) chips.add("Broadcast App");
        float cx = x;
        for (String chip : chips) {
            text.setTextSize(sp(13));
            if (cx + text.measureText(chip) + dp(20) > right) break;
            cx = drawChip(canvas, chip, cx, ly) + dp(8);
        }
        String description = real ? p.description : "";
        if (description.isEmpty() && c.internetOnly() && st != null && !st.internet.isEmpty())
            description = "Internet service from " + host(st.internet.get(0)) + "  ·  Signaled by the broadcast";
        if (!description.isEmpty()) {
            text.setTextSize(sp(14));
            text.setTypeface(Ui.REGULAR);
            text.setColor(0xB8FFFFFF);
            StaticLayout layout = StaticLayout.Builder.obtain(description, 0, description.length(), text, (int) Math.max(dp(40), tw))
                    .setMaxLines(3).setEllipsize(TextUtils.TruncateAt.END).setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(dp(2), 1f).build();
            canvas.save();
            canvas.translate(x, ly + dp(40));
            layout.draw(canvas);
            canvas.restore();
        }
    }

    private void drawGrid(Canvas canvas) {
        float y = gridTop(), hh = headerHeight(), rh = rowHeight();
        float gl = gridLeft(), gr = gridRight();
        long now = now(), windowEnd = windowStart + window();
        float grow = expandedExtra() * smooth(stepExpand());
        layoutAxis(smooth(Math.min(1, grow / expandedExtra())));
        // Header: day and half-hour times on a darker band, with the now marker.
        rect.set(pad(), y, gr, y + hh);
        fill.setColor(HEADER);
        canvas.drawRect(rect, fill);
        String day = dayOf(windowStart) == dayOf(now) ? "Channels" : dayFormat.format(new Date(windowStart * 1000));
        drawText(canvas, day, pad() + dp(11), y + hh / 2 + sp(5), 13, 0xB8FFFFFF, Ui.MEDIUM, channelWidth());
        canvas.save();
        canvas.clipRect(gl, y, gr, y + hh);
        float lastLabel = -1e9f;
        for (long t = windowStart; t < windowEnd; t += SLOT) {
            float x = timeX(t);
            if (x - lastLabel < dp(74)) continue;   // squeezed beside an open listing: skip, don't overlap
            lastLabel = x;
            fill.setColor(0x26FFFFFF);
            canvas.drawRect(x, y + hh - dp(8), x + dp(1), y + hh, fill);   // a tick where each half hour starts
            drawText(canvas, timeFormat.format(new Date(t * 1000)), x + dp(9), y + hh / 2 + sp(5), 13, 0xB8FFFFFF, Ui.MEDIUM, 0);
        }
        if (now >= windowStart && now < windowEnd) {
            fill.setColor(Ui.ACCENT);
            canvas.drawRect(timeX(now) - dp(1), y, timeX(now) + dp(1), y + hh, fill);
        }
        canvas.restore();

        int visible = visibleRows();
        float y0 = y + hh, bottom = getHeight() - dp(10);
        float rowBottom = y0;
        canvas.save();
        canvas.clipRect(0, y0, getWidth(), bottom);
        for (int i = 0; top + i < rows.size() && rowBottom < bottom; i++) {
            Channel c = rows.get(top + i);
            boolean focusRow = top + i == row;
            float ry = rowBottom + dp(3), rowEnd = rowBottom + rh + (focusRow ? grow : 0);
            rowBottom = rowEnd;
            // While recording, rows on other RFs fade back: the tuner can't leave the recording's RF.
            float alpha = !host.reachable(c) ? 0.3f : c.playable() || host.canWatch(c) || c.internetOnly() ? 1f : 0.5f;
            // Station cell: logo, number and name.
            rect.set(pad(), ry, gl - dp(3), rowEnd);
            fill.setColor(CELL);
            canvas.drawRoundRect(rect, dp(7), dp(7), fill);
            if (c == playing) {
                ringPaint.setStyle(Paint.Style.STROKE);
                ringPaint.setStrokeWidth(dp(1.2f));
                ringPaint.setColor(Ui.TEXT);
                canvas.drawRoundRect(rect, dp(7), dp(7), ringPaint);
            }
            float lx = pad() + dp(10), cy = rect.centerY();
            Bitmap logo = logo(c);
            RectF box = new RectF(lx, cy - dp(14), lx + dp(46), cy + dp(14));
            if (logo != null) drawFit(canvas, logo, box, 0);
            else {   // ATSC 1.0 carries no logo: a monogram.
                fill.setColor(0x1FFFFFFF);
                canvas.drawRoundRect(box, dp(6), dp(6), fill);
                String mono = c.name.replaceAll("[^A-Za-z0-9]", "");
                mono = mono.length() > 4 ? mono.substring(0, 4) : mono;
                text.setTextAlign(Paint.Align.CENTER);
                drawText(canvas, mono.toUpperCase(Locale.US), box.centerX(), box.centerY() + sp(4), 10,
                        withAlpha(Ui.TEXT_2, alpha), Ui.MEDIUM, box.width() - dp(4));
                text.setTextAlign(Paint.Align.LEFT);
            }
            float nx = lx + dp(56), nw = rect.right - nx - dp(8);
            drawText(canvas, c.numberLabel(), nx, cy - dp(2), 15, withAlpha(Ui.TEXT, alpha), Ui.BOLD, nw);
            String sub = c.name + (c.isProtected ? "  🔒" : c.internetOnly() ? "  ·  Internet" : "");
            drawText(canvas, sub, nx, cy + dp(14), 11, withAlpha(0x99FFFFFF, alpha), Ui.REGULAR, nw);

            // Program cells, gaps filled with "{name} Programming" as in the Offline App.
            canvas.save();
            canvas.clipRect(gl, ry, gr, rowEnd);
            Guide.Program card = null;
            float cardL = 0, cardR = 0;
            for (Guide.Program p : cells(c, windowStart, windowEnd)) {
                float l = Math.max(gl, timeX(p.start)), r = Math.min(gr, timeX(Math.min(p.end, windowEnd)));
                if (r - l < dp(4)) continue;
                boolean isFocus = focusRow && focused != null && focused.start == p.start;
                if (isFocus && grow > 0) { card = p; cardL = l; cardR = r; continue; }   // drawn last, over its neighbours
                rect.set(l, ry, r - dp(3), rowEnd);
                boolean filler = isPlaceholder(p);
                fill.setColor(isFocus ? CELL_FOCUS : CELL);
                canvas.drawRoundRect(rect, dp(7), dp(7), fill);
                progress(canvas, p, now);
                float tx = Math.max(rect.left, gl) + dp(11), avail = rect.right - tx - dp(8);
                float cyText = focusRow ? ry + (rh - dp(3)) / 2 : rect.centerY();
                if (isFocus) ring(canvas);
                if (!filler && host.recordState(c, p) != 0) tx = recDot(canvas, tx, cyText - dp(7));
                avail = rect.right - tx - dp(8);
                if (avail < dp(12)) continue;
                drawText(canvas, (p.start < windowStart ? "‹ " : "") + p.title, tx, cyText - dp(2), 15,
                        withAlpha(filler ? 0x99FFFFFF : Ui.TEXT, alpha), Ui.MEDIUM, avail);
                if (!filler) drawText(canvas, timeFormat.format(new Date(p.start * 1000)) + " – " + timeFormat.format(new Date(p.end * 1000)),
                        tx, cyText + dp(15), 11, withAlpha(0x99FFFFFF, alpha), Ui.REGULAR, avail);
            }
            if (card != null) drawCard(canvas, c, card, cardL, cardR, ry, rowEnd, grow, alpha, now);
            canvas.restore();
        }
        canvas.restore();
        // A row cut off at the bottom fades out instead of ending mid-text.
        if (rowBottom > bottom) {
            Paint shade = new Paint();
            shade.setShader(new android.graphics.LinearGradient(0, bottom - dp(56), 0, bottom, 0x000E0E0E, GRID_BG,
                    android.graphics.Shader.TileMode.CLAMP));
            canvas.drawRect(0, bottom - dp(56), getWidth(), getHeight(), shade);
        }
        // Scroll position.
        if (rows.size() > visible) {
            float trackH = bottom - y0, thumb = Math.max(dp(24), trackH * visible / rows.size());
            float ty = y0 + (trackH - thumb) * top / Math.max(1, rows.size() - visible);
            fill.setColor(0x33FFFFFF);
            rect.set(gr + dp(7), ty, gr + dp(10), ty + thumb);
            canvas.drawRoundRect(rect, dp(2), dp(2), fill);
        }
    }

    /** How far into an airing show, along its cell's bottom edge (rect is the cell). */
    private void progress(Canvas canvas, Guide.Program p, long now) {
        if (isPlaceholder(p) || p.start > now || p.end <= now) return;
        float done = Math.max(0, Math.min(1, (now - p.start) / (float) Math.max(1, p.end - p.start)));
        float sx = timeX(p.start);
        canvas.save();
        canvas.clipRect(rect.left, rect.bottom - dp(3), Math.min(rect.right, sx + (timeX(p.end) - sx) * done), rect.bottom);
        fill.setColor(Ui.ACCENT);
        canvas.drawRoundRect(rect, dp(7), dp(7), fill);
        canvas.restore();
    }

    private float cardWidth() { return dp(430); }

    /**
     * The focused listing, opened: portrait artwork at its left with the title, time and description
     * beside it. A listing too short for that widens as it opens, by stretching its stretch of the time
     * axis (layoutAxis), so the times along the top still line up. Until the image arrives
     * the station's logo holds its place, so the row never waits on the download.
     */
    private void drawCard(Canvas canvas, Channel c, Guide.Program p, float l, float r, float ry, float rowEnd,
                          float grow, float alpha, long now) {
        float open = Math.min(1, grow / expandedExtra());
        rect.set(l, ry, r - dp(3), rowEnd);
        fill.setColor(CELL_FOCUS);
        canvas.drawRoundRect(rect, dp(7), dp(7), fill);
        progress(canvas, p, now);
        ring(canvas);
        float ah = rect.height() - dp(12), aw = ah * 2 / 3;
        RectF poster = new RectF(rect.left + dp(6), rect.top + dp(6), rect.left + dp(6) + aw, rect.top + dp(6) + ah);
        float tx = poster.right + dp(12), avail = rect.right - tx - dp(10);
        if (grow > dp(8)) {
            canvas.save();
            hole.reset();
            hole.addRoundRect(poster, dp(6), dp(6), android.graphics.Path.Direction.CW);
            canvas.clipPath(hole);
            fill.setColor(0xFF333333);
            canvas.drawRect(poster, fill);
            Bitmap logo = logo(c);
            if (logo != null && artwork.poster == null) {   // holds the place while the art loads
                bitmapPaint.setAlpha(Math.round(110 * open));
                RectF mark = new RectF(poster.left + aw * 0.18f, poster.centerY() - aw * 0.32f, poster.right - aw * 0.18f, poster.centerY() + aw * 0.32f);
                drawFit(canvas, logo, mark, 0);
            }
            if (artwork.poster != null) {
                artFade = artFade < 0 ? android.os.SystemClock.uptimeMillis() : artFade;
                float shown = Math.min(1, (android.os.SystemClock.uptimeMillis() - artFade) / 160f);
                if (shown < 1) postInvalidateOnAnimation();
                bitmapPaint.setAlpha(Math.round(255 * open * shown));
                drawCover(canvas, artwork.poster, poster);
            }
            bitmapPaint.setAlpha(255);
            canvas.restore();
        } else {
            tx = Math.max(rect.left, gridLeft()) + dp(11);
            avail = rect.right - tx - dp(8);
        }
        float ty = grow > dp(8) ? rect.top + dp(6) + sp(15) : ry + (rowHeight() - dp(3)) / 2;
        if (host.recordState(c, p) != 0) { tx = recDot(canvas, tx, ty - dp(7)); avail = rect.right - tx - dp(10); }
        if (avail < dp(12)) return;
        drawText(canvas, (p.start < windowStart ? "‹ " : "") + p.title, tx, ty - dp(2), 15, withAlpha(Ui.TEXT, alpha), Ui.MEDIUM, avail);
        drawText(canvas, timeFormat.format(new Date(p.start * 1000)) + " – " + timeFormat.format(new Date(p.end * 1000)),
                tx, ty + dp(15), 11, withAlpha(0x99FFFFFF, alpha), Ui.REGULAR, avail);
        if (grow > dp(40) && !p.description.isEmpty()) {
            text.setTextSize(sp(12));
            text.setTypeface(Ui.REGULAR);
            text.setColor(withAlpha(0xB8FFFFFF, Math.min(1, (grow - dp(40)) / dp(32))));
            int lines = Math.max(1, (int) ((rect.bottom - dp(8) - (ty + dp(24))) / (sp(12) + dp(3))));
            StaticLayout layout = StaticLayout.Builder.obtain(p.description, 0, p.description.length(), text, (int) avail)
                    .setMaxLines(lines).setEllipsize(TextUtils.TruncateAt.END)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).setLineSpacing(dp(3), 1f).build();
            canvas.save();
            canvas.translate(tx, ty + dp(24));
            layout.draw(canvas);
            canvas.restore();
        }
    }

    /** The red recording dot before a title; returns where the title starts. */
    private float recDot(Canvas canvas, float x, float cy) {
        fill.setColor(Ui.POOR);
        canvas.drawCircle(x + dp(5), cy, dp(5), fill);
        return x + dp(16);
    }

    /** When the focused listing's image first drew, for its fade-in; -1 until then. */
    private long artFade = -1;

    private static final String FILLER = "placeholder";

    private static boolean isPlaceholder(Guide.Program p) { return FILLER.equals(p.source); }

    private static String placeholderTitle(Channel c) {
        return (c.name.isEmpty() ? "Channel " + c.numberLabel() : c.name) + " Programming";
    }

    /** Listings for [from, to), with hour-long "{name} Programming" fillers in any gap. */
    private List<Guide.Program> cells(Channel c, long from, long to) {
        List<Guide.Program> out = new ArrayList<>();
        long t = from;
        for (Guide.Program p : guide.programs(key(c), c.standard == 3, from, to)) {
            if (p.end <= t) continue;
            fillGap(out, c, t, p.start);
            out.add(p);
            t = p.end;
        }
        fillGap(out, c, t, to);
        return out;
    }

    private static void fillGap(List<Guide.Program> out, Channel c, long t, long until) {
        while (t < until) {
            long end = Math.min(until, (t / 3600 + 1) * 3600);
            Guide.Program f = new Guide.Program();
            f.channel = c.numberLabel();
            f.title = placeholderTitle(c);
            f.source = FILLER;
            f.start = t;
            f.end = end;
            out.add(f);
            t = end;
        }
    }

    private static float smooth(float t) { return t * t * (3 - 2 * t); }

    private void drawCover(Canvas canvas, Bitmap b, RectF box) {
        float scale = Math.max(box.width() / b.getWidth(), box.height() / b.getHeight());
        float w = b.getWidth() * scale, h = b.getHeight() * scale;
        RectF dst = new RectF(box.centerX() - w / 2, box.centerY() - h / 2, box.centerX() + w / 2, box.centerY() + h / 2);
        canvas.drawBitmap(b, null, dst, bitmapPaint);
    }

    // ---------------------------------------------------------------- helpers

    private Bitmap logo(Channel c) {
        String k = key(c) + "/" + c.standard;   // 2.1 on ATSC 1.0 and 2.1 on ATSC 3.0 are different services
        if (logos.containsKey(k)) return logos.get(k);
        Bitmap b = null;
        Guide.Station s = guide.station(key(c), c.standard == 3);
        File f = s == null ? null : guide.image(s.logo);
        if (f != null && f.exists()) b = BitmapFactory.decodeFile(f.getPath());
        logos.put(k, b);
        return b;
    }

    private void drawFit(Canvas canvas, Bitmap b, RectF box, float inset) {
        float bw = box.width() - 2 * inset, bh = box.height() - 2 * inset;
        float scale = Math.min(bw / b.getWidth(), bh / b.getHeight());
        float w = b.getWidth() * scale, h = b.getHeight() * scale;
        RectF dst = new RectF(box.centerX() - w / 2, box.centerY() - h / 2, box.centerX() + w / 2, box.centerY() + h / 2);
        canvas.drawBitmap(b, null, dst, bitmapPaint);
    }

    private void drawText(Canvas canvas, String s, float x, float y, float size, int color, Typeface face, float maxWidth) {
        text.setTextSize(sp(size));
        text.setTypeface(face);
        text.setColor(color);
        CharSequence t = maxWidth > 0 ? TextUtils.ellipsize(s, text, maxWidth, TextUtils.TruncateAt.END) : s;
        canvas.drawText(t, 0, t.length(), x, y, text);
    }

    private float drawChip(Canvas canvas, String s, float x, float y) {
        text.setTextSize(sp(13));
        text.setTypeface(Ui.MEDIUM);
        float w = text.measureText(s) + dp(20);
        rect.set(x, y, x + w, y + dp(28));
        fill.setColor(0x1FFFFFFF);
        canvas.drawRoundRect(rect, dp(8), dp(8), fill);
        text.setColor(Ui.TEXT_2);
        canvas.drawText(s, x + dp(10), y + dp(19), text);
        return x + w;
    }

    private static int withAlpha(int color, float alpha) {
        int a = Math.round(((color >>> 24) & 0xff) * alpha);
        return (a << 24) | (color & 0xffffff);
    }

    private static String duration(long seconds) {
        long m = seconds / 60;
        if (m < 60) return m + " min";
        return m % 60 == 0 ? (m / 60) + " hr" : String.format(Locale.US, "%d hr %d min", m / 60, m % 60);
    }

    private static String remaining(long seconds) {
        long m = Math.max(1, (seconds + 59) / 60);
        return m < 60 ? m + " min left" : String.format(Locale.US, "%d:%02d left", m / 60, m % 60);
    }

    private static String host(String url) {
        try {
            String h = new URI(url).getHost();
            return h == null ? url : h;
        } catch (Exception e) {
            return url;
        }
    }

    private static int dayOf(long t) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(t * 1000);
        return c.get(Calendar.YEAR) * 400 + c.get(Calendar.DAY_OF_YEAR);
    }

    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** The focused cell's white ring (the Offline App X1 guide). */
    private void ring(Canvas canvas) {
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setColor(Ui.TEXT);
        ringPaint.setStrokeWidth(dp(2.5f));
        canvas.drawRoundRect(rect, dp(10), dp(10), ringPaint);
    }
}
