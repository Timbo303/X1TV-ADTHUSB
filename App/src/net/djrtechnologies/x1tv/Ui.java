// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Colors, type and drawables shared by every screen. */
final class Ui {
    // The Offline App X1 / Apple TV look: neutral cards, white focus, system blue for progress only.
    static final int ACCENT = 0xFF0A84FF;
    static final int PANEL = 0xF2242426;
    static final int PANEL_SOLID = 0xFF242426;
    static final int STROKE = 0x14FFFFFF;
    static final int REST = 0x24FFFFFF;             // A button or row at rest
    static final int TEXT = 0xFFFFFFFF;
    static final int TEXT_2 = 0xB3FFFFFF;
    static final int TEXT_3 = 0x73FFFFFF;
    static final int GOOD = 0xFF35D07F, FAIR = 0xFFF2B33D, POOR = 0xFFFF5D5D;

    static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    static final Typeface REGULAR = Typeface.create("sans-serif", Typeface.NORMAL);
    static final Typeface LIGHT = Typeface.create("sans-serif-light", Typeface.NORMAL);
    static final Typeface BOLD = Typeface.create("sans-serif", Typeface.BOLD);
    static final Typeface MONO = Typeface.create("monospace", Typeface.NORMAL);

    private Ui() {}

    static java.text.DateFormat clockFormat() {
        return new java.text.SimpleDateFormat("h:mm a", java.util.Locale.US);
    }

    static int dp(Context c, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }

    static GradientDrawable rounded(Context c, int fill, float radiusDp, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(c, radiusDp));
        if (stroke != 0) d.setStroke(Math.max(1, dp(c, 1)), stroke);
        return d;
    }

    static GradientDrawable panel(Context c) { return rounded(c, PANEL, 20, STROKE); }

    /** Background for focusable rows: white when focused (its text turns black), faint at rest. */
    static StateListDrawable focusable(Context c, float radiusDp) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, rounded(c, Color.WHITE, radiusDp, 0));
        s.addState(new int[]{android.R.attr.state_pressed}, rounded(c, Color.WHITE, radiusDp, 0));
        s.addState(new int[]{android.R.attr.state_selected}, rounded(c, Color.WHITE, radiusDp, 0));
        s.addState(new int[]{}, rounded(c, 0x0FFFFFFF, radiusDp, 0));
        return s;
    }

    /** Text on a focusable: black on the white focus, the given color otherwise. */
    static android.content.res.ColorStateList onFocus(int color) {
        return new android.content.res.ColorStateList(new int[][]{
                {android.R.attr.state_focused}, {android.R.attr.state_selected}, {android.R.attr.state_pressed}, {}},
                new int[]{Color.BLACK, Color.BLACK, Color.BLACK, color});
    }

    /**
     * Lifts a focusable slightly when it takes focus, as tvOS does. Only for pictures (poster
     * cards): text redrawn at a changing scale shimmers, so buttons and rows only switch highlight.
     */
    static final int LIFT_MS = 150;
    private static final android.view.animation.Interpolator EASE = new android.view.animation.DecelerateInterpolator(1.6f);

    // The highlight itself switches at once, background and text together (a fading background
    // under text that has already switched shows white on white). Only the size eases.
    static void lift(View v, float scale) {
        View.OnFocusChangeListener before = v.getOnFocusChangeListener();
        // The lifted view draws above its neighbours (a later sibling would cover its grown
        // edge), without a shadow.
        v.setOutlineAmbientShadowColor(Color.TRANSPARENT);
        v.setOutlineSpotShadowColor(Color.TRANSPARENT);
        v.setOnFocusChangeListener((view, has) -> {
            view.animate().cancel();
            if (has) view.setTranslationZ(dp(view.getContext(), 4));
            android.view.ViewPropertyAnimator a = view.animate().scaleX(has ? scale : 1f).scaleY(has ? scale : 1f)
                    .setInterpolator(EASE).setDuration(LIFT_MS);
            if (!has) a.withEndAction(() -> { if (!view.hasFocus()) view.setTranslationZ(0); });
            a.start();
            if (before != null) before.onFocusChange(view, has);
        });
    }

    /** Rounded action button: frosted at rest, accent when focused. */
    static StateListDrawable pill(Context c) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, rounded(c, Color.WHITE, 12, 0));
        s.addState(new int[]{android.R.attr.state_pressed}, rounded(c, Color.WHITE, 12, 0));
        s.addState(new int[]{}, rounded(c, REST, 12, 0));
        return s;
    }

    static TextView text(Context c, float sp, int color, Typeface face) {
        TextView t = new TextView(c);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(face);
        t.setIncludeFontPadding(false);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        return t;
    }

    /** Small outlined label, e.g. "HD" or "AC-3". */
    static TextView chip(Context c, String label) {
        TextView t = text(c, 13, TEXT_2, MEDIUM);
        t.setText(label);
        t.setLetterSpacing(0.04f);
        t.setPadding(dp(c, 8), dp(c, 3), dp(c, 8), dp(c, 3));
        t.setBackground(rounded(c, 0x24FFFFFF, 7, 0));
        return t;
    }

    static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    static LinearLayout.LayoutParams margins(Context c, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = wrap();
        p.setMargins(dp(c, l), dp(c, t), dp(c, r), dp(c, b));
        return p;
    }

    /** SNR in dB to a 0..5 bar count (ATSC 1.0 needs ~15 dB, ATSC 3.0 varies by PLP). */
    static int bars(double snr) {
        if (snr <= 0) return 0;
        if (snr < 15) return 1;
        if (snr < 18) return 2;
        if (snr < 21) return 3;
        if (snr < 25) return 4;
        return 5;
    }

    static int barColor(int bars) { return bars >= 4 ? GOOD : bars >= 2 ? FAIR : POOR; }

    /** Five rising bars. */
    static final class SignalBars extends View {
        private final Paint on = new Paint(Paint.ANTI_ALIAS_FLAG), off = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private int level = -1;

        SignalBars(Context c) {
            super(c);
            off.setColor(0x33FFFFFF);
        }

        void setLevel(int bars) {
            if (bars == level) return;
            level = bars;
            on.setColor(barColor(bars));
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight(), gap = w * 0.08f, bw = (w - gap * 4) / 5, radius = bw * 0.3f;
            for (int i = 0; i < 5; i++) {
                float top = h - h * (0.3f + 0.175f * i);
                r.set(i * (bw + gap), top, i * (bw + gap) + bw, h);
                canvas.drawRoundRect(r, radius, radius, i < level ? on : off);
            }
        }
    }
}
