// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.View;
import android.view.accessibility.CaptioningManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

/**
 * Closed captions for X1 TV: CEA-608 (line 21, CC1-CC4) and CEA-708 (DTVCC services) decoded from
 * the cc_data the player hands over (Player.Listener.onCaptions), drawn over the picture.
 *
 * Looks: the broadcaster's own colors, fonts, windows and positions, except where the viewer set
 * a caption style in the device's Captions settings (CaptioningManager), which always wins.
 * All on the UI thread.
 */
final class Captions extends View {
    /** What to show: nothing, a 608 channel (1-4) or a 708 service (1-63). */
    static final class Choice {
        final boolean digital, imsc;     // imsc: an ATSC 3.0 IMSC1 caption route (number: its TSI)
        final int number;
        Choice(boolean digital, int number) { this(digital, false, number); }
        private Choice(boolean digital, boolean imsc, int number) { this.digital = digital; this.imsc = imsc; this.number = number; }
        static Choice imsc(int tsi) { return new Choice(false, true, tsi); }
        String key() { return (imsc ? "imsc:" : digital ? "708:" : "608:") + number; }
        static Choice parse(String key) {
            if (key == null) return null;
            try {
                if (key.startsWith("708:")) return new Choice(true, Integer.parseInt(key.substring(4)));
                if (key.startsWith("608:")) return new Choice(false, Integer.parseInt(key.substring(4)));
                if (key.startsWith("imsc:")) return imsc(Integer.parseInt(key.substring(5)));
            } catch (NumberFormatException ignored) { }
            return null;
        }
        boolean same(Choice o) { return o != null && o.digital == digital && o.imsc == imsc && o.number == number; }
    }

    interface SeenListener { void onCaptionServicesSeen(); }

    private Choice choice;
    private final Dtvcc dtvcc = new Dtvcc();
    private final Line21 line21 = new Line21();
    private final TreeSet<Integer> seen608 = line21.seen, seen708 = dtvcc.seen;
    private SeenListener seenListener;
    private long lastData;

    private final CaptioningManager captioning;
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG), fill = new Paint();

    Captions(Context c) {
        super(c);
        captioning = (CaptioningManager) c.getSystemService(Context.CAPTIONING_SERVICE);
        setWillNotDraw(false);
    }

    void setSeenListener(SeenListener l) { seenListener = l; }

    /** 608 channels (1-4) and 708 services with data on this channel so far. */
    List<Choice> seen() {
        List<Choice> out = new ArrayList<>();
        for (int s : seen708) out.add(new Choice(true, s));
        for (int c : seen608) out.add(new Choice(false, c));
        return out;
    }

    Choice choice() { return choice; }

    void select(Choice c) {
        if (c == null ? choice == null : c.same(choice)) return;
        choice = c;
        dtvcc.wanted = c != null && c.digital ? c.number : 0;
        imscDocs.clear();
        imscActive = new ArrayList<>();
        clearScreen();
    }

    /** A new channel: nothing carries over. */
    void reset() {
        imscDocs.clear();
        imscActive = new ArrayList<>();
        imscTime = Long.MIN_VALUE;
        line21.reset();
        dtvcc.reset();
        seen608.clear();
        seen708.clear();
        invalidate();
    }

    private void clearScreen() {
        for (Cea608 d : line21.channels) d.reset();
        dtvcc.reset();
        invalidate();
    }

    /** cc_data triples (type, byte 1, byte 2) in presentation order. */
    void feed(byte[] triples) {
        boolean changed = false;
        int seenBefore = seen608.size() + seen708.size();
        for (int i = 0; i + 3 <= triples.length; i += 3) {
            int type = triples[i] & 3, b1 = triples[i + 1] & 0xff, b2 = triples[i + 2] & 0xff;
            if (type <= 1) changed |= line21.feed(type, b1, b2, choice != null && !choice.digital && !choice.imsc ? choice.number : 0);
            else changed |= dtvcc.data(type == 3, b1, b2);
        }
        if (seen608.size() + seen708.size() != seenBefore && seenListener != null) seenListener.onCaptionServicesSeen();
        long now = android.os.SystemClock.uptimeMillis();
        if (changed) { lastData = now; invalidate(); }
        else if (choice != null && !choice.digital && !choice.imsc && now - lastData > 16000 && line21.channels[choice.number - 1].hasText()) {
            line21.channels[choice.number - 1].eraseDisplayed();   // CEA-608: captions don't linger past ~16 s
            invalidate();
        }
    }

    // ------------------------------------------------------------ CEA-608

    /** Line 21 data of both fields, routed to its channel (CC1/CC2 field 1, CC3/CC4 field 2). */
    static final class Line21 {
        final Cea608[] channels = {new Cea608(), new Cea608(), new Cea608(), new Cea608()};
        final TreeSet<Integer> seen = new TreeSet<>();
        private final int[] fieldChannel = {0, 2};          // the channel each field's data is for
        private final boolean[] xds = new boolean[2];
        private final int[][] lastControl = {{-1, -1}, {-1, -1}};

        void reset() {
            for (Cea608 d : channels) d.reset();
            fieldChannel[0] = 0; fieldChannel[1] = 2;
            xds[0] = xds[1] = false;
            lastControl[0][0] = lastControl[1][0] = -1;
            seen.clear();
        }

        /** True when the wanted channel (1-4) changed. */
        boolean feed(int field, int b1, int b2, int wanted) {
            int c1 = b1 & 0x7f, c2 = b2 & 0x7f;
            if (c1 == 0 && c2 == 0) return false;
            if (field == 1 && c1 >= 0x01 && c1 <= 0x0f) {        // XDS: program data, not captions
                xds[1] = c1 != 0x0f;
                return false;
            }
            if (c1 >= 0x10 && c1 <= 0x1f) {
                xds[field] = false;
                // Control codes come twice for robustness: act on the first only.
                if (lastControl[field][0] == c1 && lastControl[field][1] == c2) { lastControl[field][0] = -1; return false; }
                lastControl[field][0] = c1; lastControl[field][1] = c2;
                int channel = field * 2 + ((c1 & 0x08) != 0 ? 1 : 0);
                fieldChannel[field] = channel;
                if (channels[channel].control(c1 & ~0x08, c2)) seen.add(channel + 1);
                return wanted == channel + 1;
            }
            lastControl[field][0] = -1;
            if (xds[field] || c1 < 0x20) return false;
            int channel = fieldChannel[field];
            Cea608 d = channels[channel];
            boolean wrote = d.put(Cea608.basic(c1));
            if (c2 >= 0x20) wrote |= d.put(Cea608.basic(c2));
            if (wrote) seen.add(channel + 1);
            return wrote && wanted == channel + 1;
        }
    }

    /** One 608 data channel: 15 rows x 32 columns, displayed and non-displayed memories. */
    static final class Cea608 {
        static final int ROWS = 15, COLS = 32;
        static final int POP_ON = 0, ROLL_UP = 1, PAINT_ON = 2, TEXT = 3;
        static final int[] COLORS = {Color.WHITE, Color.GREEN, Color.BLUE, Color.CYAN, Color.RED, Color.YELLOW, Color.MAGENTA, Color.WHITE};

        char[][] shown = new char[ROWS][COLS], hidden = new char[ROWS][COLS];
        int[][] shownStyle = new int[ROWS][COLS], hiddenStyle = new int[ROWS][COLS];   // color | italic 8 | underline 16
        int mode = POP_ON, rollRows = 2, row = 14, col = 0, style = 0;

        void reset() {
            clear(shown, shownStyle);
            clear(hidden, hiddenStyle);
            mode = POP_ON; rollRows = 2; row = 14; col = 0; style = 0;
        }

        static void clear(char[][] m, int[][] s) {
            for (int r = 0; r < ROWS; r++) { java.util.Arrays.fill(m[r], (char) 0); java.util.Arrays.fill(s[r], 0); }
        }

        boolean hasText() {
            for (char[] r : shown) for (char c : r) if (c != 0) return true;
            return false;
        }

        void eraseDisplayed() { clear(shown, shownStyle); }

        private char[][] target() { return mode == POP_ON ? hidden : shown; }
        private int[][] targetStyle() { return mode == POP_ON ? hiddenStyle : shownStyle; }

        boolean put(char ch) {
            if (mode == TEXT || ch == 0) return false;
            if (col >= COLS) col = COLS - 1;
            target()[row][col] = ch;
            targetStyle()[row][col] = style;
            col++;
            return true;
        }

        /** c1 with the channel bit cleared (0x10-0x17). Returns true when it is caption activity. */
        boolean control(int c1, int c2) {
            if ((c1 == 0x14 || c1 == 0x15) && c2 >= 0x20 && c2 <= 0x2f) return misc(c2);
            if (c1 == 0x17 && c2 >= 0x21 && c2 <= 0x23) { col = Math.min(COLS - 1, col + (c2 - 0x20)); return true; }
            if (c1 == 0x11 && c2 >= 0x20 && c2 <= 0x2f) {              // mid-row: style, shown as a space
                int color = (c2 - 0x20) >> 1;
                style = (color == 7 ? 8 | (style & 7) : color) | ((c2 & 1) != 0 ? 16 : 0);
                put(' ');
                return true;
            }
            if (c1 == 0x11 && c2 >= 0x30 && c2 <= 0x3f) return put(SPECIAL.charAt(c2 - 0x30));
            if ((c1 == 0x12 || c1 == 0x13) && c2 >= 0x20 && c2 <= 0x3f) {   // extended: replaces the stand-in
                if (col > 0) col--;
                return put((c1 == 0x12 ? EXTENDED_1 : EXTENDED_2).charAt(c2 - 0x20));
            }
            if (c1 >= 0x10 && c1 <= 0x17 && c2 >= 0x40 && c2 <= 0x7f) { pac(c1, c2); return true; }
            return false;
        }

        private static final int[][] PAC_ROWS = {{11, 11}, {1, 2}, {3, 4}, {12, 13}, {14, 15}, {5, 6}, {7, 8}, {9, 10}};

        private void pac(int c1, int c2) {
            int r = PAC_ROWS[c1 & 7][(c2 & 0x20) != 0 ? 1 : 0] - 1;
            if (mode == ROLL_UP && r != row) {                          // the roll-up window moves
                int top = Math.max(0, r - rollRows + 1), from = row - (r - top);
                char[][] m = new char[ROWS][COLS];
                int[][] s = new int[ROWS][COLS];
                for (int k = top; k <= r; k++) {
                    int src = from + (k - top);
                    if (src >= 0 && src < ROWS) { m[k] = shown[src]; s[k] = shownStyle[src]; }
                }
                shown = m; shownStyle = s;
            }
            row = r;
            int low = c2 & 0x1f;
            if ((low & 0x10) != 0) { col = ((low & 0x0e) >> 1) * 4; style = (low & 1) != 0 ? 16 : 0; }
            else { int color = (low & 0x0e) >> 1; col = 0; style = (color == 7 ? 8 : color) | ((low & 1) != 0 ? 16 : 0); }
        }

        private boolean misc(int c2) {
            switch (c2) {
                case 0x20: mode = POP_ON; return true;                                 // RCL
                case 0x21: if (col > 0) { col--; target()[row][col] = 0; } return true;   // BS
                case 0x24: for (int k = col; k < COLS; k++) target()[row][k] = 0; return true;   // DER
                case 0x25: case 0x26: case 0x27: {                                     // RU2-RU4
                    if (mode != ROLL_UP) { clear(shown, shownStyle); clear(hidden, hiddenStyle); row = 14; }
                    mode = ROLL_UP;
                    rollRows = c2 - 0x23;
                    col = 0;
                    return true;
                }
                case 0x29: mode = PAINT_ON; return true;                               // RDC
                case 0x2a: case 0x2b: mode = TEXT; return false;                       // TR, RTD: text service
                case 0x2c: clear(shown, shownStyle); return true;                      // EDM
                case 0x2d:                                                             // CR
                    if (mode == ROLL_UP) {
                        int top = Math.max(0, row - rollRows + 1);
                        for (int k = 0; k < top; k++) { java.util.Arrays.fill(shown[k], (char) 0); }
                        for (int k = top; k < row; k++) { shown[k] = shown[k + 1]; shownStyle[k] = shownStyle[k + 1]; }
                        shown[row] = new char[COLS];
                        shownStyle[row] = new int[COLS];
                    } else if (row < ROWS - 1) row++;
                    col = 0;
                    style = 0;
                    return true;
                case 0x2e: clear(hidden, hiddenStyle); return true;                    // ENM
                case 0x2f: {                                                           // EOC: flip memories
                    char[][] m = shown; shown = hidden; hidden = m;
                    int[][] s = shownStyle; shownStyle = hiddenStyle; hiddenStyle = s;
                    mode = POP_ON;
                    return true;
                }
                default: return false;
            }
        }

        static final String SPECIAL = "®°½¿™¢£♪à\u00a0èâêîôû";
        static final String EXTENDED_1 = "ÁÉÓÚÜü‘¡*’—©℠•“”ÀÂÇÈÊËëÎÏïÔÙùÛ«»";
        static final String EXTENDED_2 = "ÃãÍÌìÒòÕõ{}\\^_|~ÄäÖöß¥¤│ÅåØø┌┐└┘";

        static char basic(int c) {
            switch (c) {
                case 0x27: return '’';
                case 0x2a: return 'á';
                case 0x5c: return 'é';
                case 0x5e: return 'í';
                case 0x5f: return 'ó';
                case 0x60: return 'ú';
                case 0x7b: return 'ç';
                case 0x7c: return '÷';
                case 0x7d: return 'Ñ';
                case 0x7e: return 'ñ';
                case 0x7f: return '█';
                default: return (char) c;
            }
        }
    }

    // ------------------------------------------------------------ CEA-708

    /** DTVCC transport: packets of service blocks; one service decoded (wanted, 0 = none). */
    static final class Dtvcc {
        private final byte[] packet = new byte[128];
        private int have, need;
        final Service service = new Service();
        final TreeSet<Integer> seen = new TreeSet<>();
        int wanted;

        void reset() { have = need = 0; service.reset(); }

        boolean data(boolean start, int b1, int b2) {
            boolean changed = false;
            if (start) {
                if (need > 0 && have > 0) changed = packet();
                int size = b1 & 0x3f;
                need = size == 0 ? 128 : size * 2;
                have = 0;
                packet[have++] = (byte) b1;
                packet[have++] = (byte) b2;
            } else if (need > 0 && have + 2 <= need) {
                packet[have++] = (byte) b1;
                packet[have++] = (byte) b2;
            }
            if (need > 0 && have >= need) { changed |= packet(); need = 0; have = 0; }
            return changed;
        }

        private boolean packet() {
            boolean changed = false;
            int i = 1, end = Math.min(have, need);
            while (i < end) {
                int h = packet[i] & 0xff, number = h >> 5, size = h & 0x1f;
                i++;
                if (number == 7 && size != 0) { if (i >= end) break; number = packet[i++] & 0x3f; }
                if (number == 0 || size == 0) break;
                if (i + size > end) break;
                seen.add(number);
                if (wanted == number) changed |= service.decode(packet, i, size);
                i += size;
            }
            return changed;
        }
    }

    /** One 708 service's eight windows and the pen. */
    static final class Window {
        boolean defined, visible;
        int priority, anchorV, anchorH, anchorPoint, rows, cols;
        boolean relative, rowLock, colLock;
        int fillColor = Color.BLACK, justify, printDir, wordWrap;
        int penRow, penCol;
        // pen: colors and attributes for new characters
        int fg = Color.WHITE, bg = Color.BLACK, edgeColor = Color.BLACK, edge, font, size = 1;
        boolean italic, underline;
        final List<StringBuilder> lines = new ArrayList<>();
        final List<List<int[]>> styles = new ArrayList<>();   // per line: {start, end, fg, bg, flags, font, edge, edgeColor, size}

        void clear() { lines.clear(); styles.clear(); penRow = penCol = 0; }

        void put(char ch) {
            while (lines.size() <= penRow) { lines.add(new StringBuilder()); styles.add(new ArrayList<>()); }
            StringBuilder line = lines.get(penRow);
            while (line.length() < penCol) line.append(' ');
            if (penCol < line.length()) line.setCharAt(penCol, ch); else line.append(ch);
            List<int[]> st = styles.get(penRow);
            int flags = (italic ? 1 : 0) | (underline ? 2 : 0);
            int[] last = st.isEmpty() ? null : st.get(st.size() - 1);
            if (last != null && last[1] == penCol && last[2] == fg && last[3] == bg && last[4] == flags && last[5] == font
                    && last[6] == edge && last[7] == edgeColor && last[8] == size) last[1] = penCol + 1;
            else st.add(new int[]{penCol, penCol + 1, fg, bg, flags, font, edge, edgeColor, size});
            penCol++;
            if (cols > 0 && penCol >= Math.max(cols, 32) + 10) newline();   // runaway text without CRs
        }

        void newline() {
            penCol = 0;
            penRow++;
            int max = Math.max(1, rows);
            while (penRow >= max && !lines.isEmpty()) {        // scroll up
                lines.remove(0);
                styles.remove(0);
                penRow--;
            }
        }

        void backspace() {
            if (penCol == 0 || penRow >= lines.size()) return;
            penCol--;
            StringBuilder line = lines.get(penRow);
            if (penCol < line.length()) line.setCharAt(penCol, ' ');
        }

        boolean hasText() {
            for (StringBuilder l : lines) if (l.toString().trim().length() > 0) return true;
            return false;
        }
    }

    static int color708(int v, int opacity) {
        int r = ((v >> 4) & 3) * 85, g = ((v >> 2) & 3) * 85, b = (v & 3) * 85;
        int a = opacity == 3 ? 0 : opacity == 2 ? 0x80 : 0xff;    // solid, flash (as solid), translucent, transparent
        return a << 24 | r << 16 | g << 8 | b;
    }

    static final class Service {
        final Window[] windows = new Window[8];
        int current = -1;

        Service() { for (int i = 0; i < 8; i++) windows[i] = new Window(); }

        void reset() { for (int i = 0; i < 8; i++) windows[i] = new Window(); current = -1; }

        Window cur() { return current >= 0 && windows[current].defined ? windows[current] : null; }

        boolean decode(byte[] b, int at, int size) {
            boolean changed = false;
            int end = at + size;
            int i = at;
            while (i < end) {
                int c = b[i++] & 0xff;
                if (c == 0x10) {                                            // EXT1
                    if (i >= end) break;
                    int x = b[i++] & 0xff;
                    if (x < 0x08) continue;
                    if (x < 0x10) { i += 1; continue; }
                    if (x < 0x18) { i += 2; continue; }
                    if (x < 0x20) { i += 3; continue; }
                    if (x < 0x80) { changed |= ch(g2(x)); continue; }
                    if (x < 0x88) { i += 4; continue; }
                    if (x < 0x90) { i += 5; continue; }
                    if (x < 0xa0) { if (i < end) i += 1 + (b[i] & 0x3f); continue; }
                    changed |= ch(x == 0xa0 ? '㏄' : '_');                   // G3: the CC icon
                    continue;
                }
                if (c < 0x20) {                                             // C0
                    Window w = cur();
                    if (c == 0x08 && w != null) { w.backspace(); changed = true; }
                    else if (c == 0x0c && w != null) { w.clear(); changed = true; }
                    else if (c == 0x0d && w != null) { w.newline(); changed = true; }
                    else if (c == 0x0e && w != null) {
                        if (w.penRow < w.lines.size()) { w.lines.get(w.penRow).setLength(0); w.styles.get(w.penRow).clear(); }
                        w.penCol = 0;
                        changed = true;
                    } else if (c >= 0x11 && c <= 0x17) i += 1;
                    else if (c >= 0x18) i += 2;
                    continue;
                }
                if (c < 0x80) { changed |= ch(c == 0x7f ? '♪' : (char) c); continue; }   // G0
                if (c >= 0xa0) { changed |= ch((char) c); continue; }                   // G1 (Latin-1)
                // C1: window and pen commands
                if (c <= 0x87) { current = c - 0x80; continue; }
                int params = c == 0x88 || c == 0x89 || c == 0x8a || c == 0x8b || c == 0x8c || c == 0x8d ? 1
                        : c == 0x90 || c == 0x92 ? 2 : c == 0x91 ? 3 : c == 0x97 ? 4 : c >= 0x98 ? 6 : 0;
                if (i + params > end) break;
                int p0 = params > 0 ? b[i] & 0xff : 0;
                switch (c) {
                    case 0x88: for (int k = 0; k < 8; k++) if ((p0 & (1 << k)) != 0) windows[k].clear(); changed = true; break;   // CLW
                    case 0x89: for (int k = 0; k < 8; k++) if ((p0 & (1 << k)) != 0) windows[k].visible = true; changed = true; break;   // DSW
                    case 0x8a: for (int k = 0; k < 8; k++) if ((p0 & (1 << k)) != 0) windows[k].visible = false; changed = true; break;  // HDW
                    case 0x8b: for (int k = 0; k < 8; k++) if ((p0 & (1 << k)) != 0) windows[k].visible = !windows[k].visible; changed = true; break;   // TGW
                    case 0x8c:                                                                                   // DLW
                        for (int k = 0; k < 8; k++) if ((p0 & (1 << k)) != 0) { windows[k] = new Window(); if (current == k) current = -1; }
                        changed = true;
                        break;
                    case 0x8f: reset(); changed = true; break;                                                  // RST
                    case 0x90: { Window w = cur(); if (w != null) {                                            // SPA
                        int p1 = b[i + 1] & 0xff;
                        w.size = p0 & 3; w.italic = (p1 & 0x80) != 0; w.underline = (p1 & 0x40) != 0;
                        w.edge = (p1 >> 3) & 7; w.font = p1 & 7; } break; }
                    case 0x91: { Window w = cur(); if (w != null) {                                            // SPC
                        int p1 = b[i + 1] & 0xff, p2 = b[i + 2] & 0xff;
                        w.fg = color708(p0 & 0x3f, p0 >> 6); w.bg = color708(p1 & 0x3f, p1 >> 6); w.edgeColor = color708(p2 & 0x3f, 0); } break; }
                    case 0x92: { Window w = cur(); if (w != null) {                                            // SPL
                        int r = p0 & 15, col = b[i + 1] & 0x3f;
                        w.penRow = Math.min(r, Math.max(1, w.rows) - 1);
                        w.penCol = col; changed = true; } break; }
                    case 0x97: { Window w = cur(); if (w != null) {                                            // SWA
                        int p2 = b[i + 2] & 0xff;
                        w.fillColor = color708(p0 & 0x3f, p0 >> 6);
                        w.wordWrap = (p2 >> 6) & 1; w.printDir = (p2 >> 4) & 3; w.justify = p2 & 3; changed = true; } break; }
                    default:
                        if (c >= 0x98) { define(c - 0x98, b, i); changed = true; }                              // DF0-DF7
                        break;                                                                                  // DLY, DLC: shown at once
                }
                i += params;
            }
            return changed;
        }

        private void define(int id, byte[] b, int i) {
            Window w = windows[id];
            boolean fresh = !w.defined;
            int p0 = b[i] & 0xff, p1 = b[i + 1] & 0xff, p2 = b[i + 2] & 0xff, p3 = b[i + 3] & 0xff, p4 = b[i + 4] & 0xff, p5 = b[i + 5] & 0xff;
            w.defined = true;
            w.visible = (p0 & 0x20) != 0;
            w.rowLock = (p0 & 0x10) != 0;
            w.colLock = (p0 & 0x08) != 0;
            w.priority = p0 & 7;
            w.relative = (p1 & 0x80) != 0;
            w.anchorV = p1 & 0x7f;
            w.anchorH = p2;
            w.anchorPoint = p3 >> 4;
            w.rows = (p3 & 15) + 1;
            w.cols = (p4 & 0x3f) + 1;
            int windowStyle = (p5 >> 3) & 7, penStyle = p5 & 7;
            if (fresh || windowStyle != 0) {
                int ws = windowStyle == 0 ? 1 : windowStyle;
                w.fillColor = ws == 2 || ws == 5 ? Color.TRANSPARENT : Color.BLACK;
                w.justify = ws == 3 || ws == 6 ? 2 : 0;
                w.wordWrap = ws >= 4 ? 1 : 0;
            }
            if (fresh || penStyle != 0) {
                int ps = penStyle == 0 ? 1 : penStyle;
                w.fg = Color.WHITE;
                w.bg = ps >= 6 ? Color.TRANSPARENT : Color.BLACK;
                w.edge = ps == 7 ? 3 : 0;
                w.edgeColor = Color.BLACK;
                w.font = ps == 2 ? 1 : ps == 3 ? 2 : ps == 4 || ps == 6 ? 3 : ps == 5 || ps == 7 ? 4 : 0;
                w.size = 1; w.italic = false; w.underline = false;
            }
            if (fresh) w.clear();
            current = id;
        }

        private boolean ch(char c) {
            Window w = cur();
            if (w == null) return false;
            w.put(c);
            return true;
        }

        private char g2(int x) {
            switch (x) {
                case 0x20: case 0x21: return ' ';
                case 0x25: return '…';
                case 0x2a: return 'Š';
                case 0x2c: return 'Œ';
                case 0x30: return '█';
                case 0x31: return '‘';
                case 0x32: return '’';
                case 0x33: return '“';
                case 0x34: return '”';
                case 0x35: return '•';
                case 0x39: return '™';
                case 0x3a: return 'š';
                case 0x3c: return 'œ';
                case 0x3d: return '℠';
                case 0x3f: return 'Ÿ';
                case 0x76: return '⅛';
                case 0x77: return '⅜';
                case 0x78: return '⅝';
                case 0x79: return '⅞';
                case 0x7a: return '│';
                case 0x7b: return '┐';
                case 0x7c: return '└';
                case 0x7d: return '─';
                case 0x7e: return '┘';
                case 0x7f: return '┌';
                default: return '_';
            }
        }
    }

    // ------------------------------------------------------------ IMSC1 (TTML), ATSC 3.0 (A/343)

    /**
     * IMSC1 Text Profile documents (W3C TTML profile, ATSC A/343). A document is parsed off the UI
     * thread into paragraphs timed on the media timeline (us) and positioned in fractions of the picture.
     */
    static final class Imsc {
        static final class Region {
            float x, y = 0, w = 1, h = 1;
            final float[] pad = new float[4];      // top, right, bottom, left: fractions of the picture
            int displayAlign;                      // 0 before (top), 1 center, 2 after (bottom)
            int bg;                                // ARGB, 0 = none
            boolean always = true;                 // showBackground: always, or only with content
        }
        static final class Run {
            String text;
            long begin, end;
            int color = 0xffffffff, bg, outline;   // outline: ARGB of tts:textOutline, 0 = none
            float size;                            // font size: fraction of the picture's height
            boolean italic, bold, underline, preserve;
            int family;                            // 0 sans serif, 1 monospace, 2 serif
        }
        static final class Para {
            long begin, end;
            Region region;
            int align;                             // 0 left/start, 1 center, 2 right/end
            int bg;
            float lineHeight = -1;                 // fraction of the picture's height; < 0: normal (125%)
            float linePadding;                     // ebutts:linePadding: fraction of the picture's width
            final List<List<Run>> lines = new ArrayList<>();
        }
        static final class Doc {
            long pts;
            final List<Para> paras = new ArrayList<>();
        }

        private static final String TT = "http://www.w3.org/ns/ttml", XML = "http://www.w3.org/XML/1998/namespace";
        private static final java.util.Set<String> INHERITED = new java.util.HashSet<>(java.util.Arrays.asList(
                "color", "fontFamily", "fontSize", "fontStyle", "fontWeight", "lineHeight", "textAlign", "textDecoration",
                "textOutline", "visibility", "wrapOption", "linePadding", "multiRowAlign", "fontKerning", "textShadow"));

        // Per-document state.
        private int rows = 15, cols = 32;
        private float rootW = 1920, rootH = 1080;
        private double frameRate = 30, tickRate = 1;
        private final java.util.Map<String, org.w3c.dom.Element> styles = new java.util.HashMap<>();
        private final java.util.Map<String, Region> regions = new java.util.HashMap<>();
        private final java.util.Map<String, java.util.Map<String, String>> regionSpec = new java.util.HashMap<>();
        private Region defaultRegion;
        private final Doc doc = new Doc();

        /** A computed style: inheritable values and own values, and the font size (fraction of height). */
        private static final class Cs {
            final java.util.HashMap<String, String> v = new java.util.HashMap<>();
            float size;
        }

        /** Parses one document; ptsUs: its sample's start on the media timeline. null if not IMSC1 text. */
        static Doc parse(byte[] data, long ptsUs) {
            try {
                return new Imsc().read(data, ptsUs);
            } catch (Exception | StackOverflowError e) {
                return null;
            }
        }

        private Doc read(byte[] data, long ptsUs) throws Exception {
            int n = data.length;
            String head = new String(data, 0, n, java.nio.charset.StandardCharsets.UTF_8);
            int endTag = head.lastIndexOf("tt>");
            if (endTag > 0 && endTag + 3 < head.length()) n = head.substring(0, endTag + 3).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            javax.xml.parsers.DocumentBuilderFactory f = javax.xml.parsers.DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setExpandEntityReferences(false);
            // No DTDs or external entities: a broadcast document never needs them.
            String[][] features = {{"http://apache.org/xml/features/disallow-doctype-decl", "true"},
                    {"http://xml.org/sax/features/external-general-entities", "false"},
                    {"http://xml.org/sax/features/external-parameter-entities", "false"}};
            for (String[] ft : features) {
                try { f.setFeature(ft[0], Boolean.parseBoolean(ft[1])); } catch (Exception ignored) { }
            }
            if (head.contains("<!DOCTYPE") || head.contains("<!ENTITY")) return null;   // never parsed
            org.w3c.dom.Document d = f.newDocumentBuilder().parse(new java.io.ByteArrayInputStream(data, 0, n));
            org.w3c.dom.Element tt = d.getDocumentElement();
            if (!"tt".equals(tt.getLocalName())) return null;
            doc.pts = ptsUs;
            String cr = param(tt, "cellResolution");
            if (cr != null) {
                String[] p = cr.trim().split("\\s+");
                try { if (p.length == 2) { cols = Math.max(1, Integer.parseInt(p[0])); rows = Math.max(1, Integer.parseInt(p[1])); } }
                catch (NumberFormatException ignored) { }
            }
            String fr = param(tt, "frameRate"), frm = param(tt, "frameRateMultiplier"), tr = param(tt, "tickRate");
            try {
                if (fr != null) frameRate = Double.parseDouble(fr.trim());
                if (frm != null) { String[] m = frm.trim().split("\\s+"); if (m.length == 2) frameRate *= Double.parseDouble(m[0]) / Double.parseDouble(m[1]); }
                tickRate = tr != null ? Double.parseDouble(tr.trim()) : fr != null ? frameRate : 1;
            } catch (NumberFormatException ignored) { }
            String ext = styling(tt, "extent");
            if (ext != null && ext.contains("px")) {
                String[] p = ext.trim().split("\\s+");
                if (p.length == 2) { rootW = Math.max(1, number(p[0])); rootH = Math.max(1, number(p[1])); }
            }
            org.w3c.dom.Element head0 = child(tt, "head"), body = child(tt, "body");
            if (head0 != null) {
                org.w3c.dom.Element styling = child(head0, "styling"), layout = child(head0, "layout");
                if (styling != null) for (org.w3c.dom.Element s : children(styling, "style")) { String id = id(s); if (id != null) styles.put(id, s); }
                if (layout != null) for (org.w3c.dom.Element r : children(layout, "region")) readRegion(r);
            }
            if (regions.isEmpty()) { defaultRegion = new Region(); regionSpec.put("", new java.util.HashMap<>()); }
            if (body == null) return doc;
            Cs initial = new Cs();
            initial.size = 1f / rows;
            block(body, new ArrayList<>(), 0, Long.MAX_VALUE, attr(body, "region"), preserve(body, false), initial);
            // Times are on the media timeline (A/343). A document timed from its own sample instead: move it.
            long last = Long.MIN_VALUE;
            for (Para p : doc.paras) last = Math.max(last, p.begin);
            if (last != Long.MIN_VALUE && last + 3_600_000_000L < ptsUs) {
                for (Para p : doc.paras) {
                    p.begin = add(p.begin, ptsUs); p.end = add(p.end, ptsUs);
                    for (List<Run> line : p.lines) for (Run r : line) { r.begin = add(r.begin, ptsUs); r.end = add(r.end, ptsUs); }
                }
            }
            return doc;
        }

        private static long add(long t, long d) { return t == Long.MAX_VALUE ? t : t + d; }

        private void readRegion(org.w3c.dom.Element el) {
            String id = id(el);
            if (id == null) return;
            java.util.Map<String, String> spec = spec(el);
            for (org.w3c.dom.Element s : children(el, "style")) spec.putAll(spec(s));   // inline styles
            Region r = new Region();
            String o = spec.get("origin"), e = spec.get("extent");
            if (o != null) { String[] p = o.trim().split("\\s+"); if (p.length == 2) { r.x = length(p[0], true); r.y = length(p[1], false); } }
            if (e != null) { String[] p = e.trim().split("\\s+"); if (p.length == 2) { r.w = length(p[0], true); r.h = length(p[1], false); } }
            String da = spec.get("displayAlign");
            r.displayAlign = "center".equals(da) ? 1 : "after".equals(da) ? 2 : 0;
            r.bg = color(spec.get("backgroundColor"), 0);
            r.always = !"whenActive".equals(spec.get("showBackground"));
            String pad = spec.get("padding");
            if (pad != null) {
                String[] p = pad.trim().split("\\s+");
                float[] v = new float[p.length];
                for (int i = 0; i < p.length; i++) v[i] = length(p[i], i % 2 == 1);   // before/after vertical
                if (p.length == 1) { r.pad[0] = r.pad[2] = v[0]; r.pad[1] = r.pad[3] = length(p[0], true); }
                else if (p.length == 2) { r.pad[0] = r.pad[2] = v[0]; r.pad[1] = r.pad[3] = v[1]; }
                else if (p.length == 3) { r.pad[0] = v[0]; r.pad[1] = r.pad[3] = v[1]; r.pad[2] = length(p[2], false); }
                else if (p.length >= 4) { r.pad[0] = v[0]; r.pad[1] = v[1]; r.pad[2] = length(p[2], false); r.pad[3] = length(p[3], true); }
            }
            regions.put(id, r);
            regionSpec.put(id, spec);
        }

        // body and div: timing, region and the styles their paragraphs inherit.
        private void block(org.w3c.dom.Element el, List<java.util.Map<String, String>> ancestors, long pb, long pe,
                           String region, boolean preserve, Cs initial) {
            java.util.Map<String, String> spec = spec(el);
            if ("none".equals(spec.get("display"))) return;
            long[] t = times(el, pb, pe);
            if (t[0] >= t[1]) return;
            List<java.util.Map<String, String>> chain = new ArrayList<>(ancestors);
            chain.add(spec);
            for (org.w3c.dom.Element c : children(el, null)) {
                String name = c.getLocalName(), r = attr(c, "region");
                String reg = r != null ? r : region;
                boolean pre = preserve(c, preserve);
                if ("div".equals(name)) block(c, chain, t[0], t[1], reg, pre, initial);
                else if ("p".equals(name)) para(c, chain, t[0], t[1], reg, pre, initial);
            }
        }

        private void para(org.w3c.dom.Element el, List<java.util.Map<String, String>> chain, long pb, long pe,
                          String regionId, boolean preserve, Cs initial) {
            Region region = regionId != null ? regions.get(regionId) : defaultRegion;
            if (region == null) return;                                  // not flowed into any region: not shown
            java.util.Map<String, String> spec = spec(el);
            if ("none".equals(spec.get("display"))) return;
            long[] t = times(el, pb, pe);
            if (t[0] >= t[1]) return;
            Cs cs = derive(initial, regionSpec.get(regionId != null ? regionId : ""));
            for (java.util.Map<String, String> s : chain) cs = derive(cs, s);
            cs = derive(cs, spec);
            Para p = new Para();
            p.begin = t[0]; p.end = t[1]; p.region = region;
            String ta = cs.v.get("textAlign");
            p.align = "center".equals(ta) ? 1 : "right".equals(ta) || "end".equals(ta) ? 2 : 0;
            p.bg = opacity(color(spec.get("backgroundColor"), 0), spec);
            String lh = cs.v.get("lineHeight");
            if (lh != null && !"normal".equals(lh.trim())) p.lineHeight = fontSize(lh, cs.size);
            String lp = cs.v.get("linePadding");
            if (lp != null) p.linePadding = length(lp.trim(), true);
            p.lines.add(new ArrayList<>());
            inline(el, cs, p, t[0], t[1], preserve, false);
            tidy(p);
            boolean any = false;
            for (List<Run> line : p.lines) for (Run r : line) any |= !r.text.trim().isEmpty();
            if (any) doc.paras.add(p);
        }

        private void inline(org.w3c.dom.Node parent, Cs cs, Para p, long b, long e, boolean preserve, boolean inSpan) {
            for (org.w3c.dom.Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (n.getNodeType() == org.w3c.dom.Node.TEXT_NODE || n.getNodeType() == org.w3c.dom.Node.CDATA_SECTION_NODE) {
                    text(n.getNodeValue(), cs, p, b, e, preserve, inSpan);
                } else if (n.getNodeType() == org.w3c.dom.Node.ELEMENT_NODE && TT.equals(n.getNamespaceURI())) {
                    org.w3c.dom.Element c = (org.w3c.dom.Element) n;
                    if ("br".equals(c.getLocalName())) { p.lines.add(new ArrayList<>()); continue; }
                    if (!"span".equals(c.getLocalName())) continue;
                    java.util.Map<String, String> spec = spec(c);
                    if ("none".equals(spec.get("display"))) continue;
                    long[] t = times(c, b, e);
                    if (t[0] >= t[1]) continue;
                    Cs child = derive(cs, spec);
                    inline(c, child, p, t[0], t[1], preserve(c, preserve), true);
                }
            }
        }

        private void text(String s, Cs cs, Para p, long b, long e, boolean preserve, boolean inSpan) {
            if (s == null || s.isEmpty() || "hidden".equals(cs.v.get("visibility"))) return;
            String[] parts = preserve ? s.replace("\r\n", "\n").split("\n", -1) : new String[]{s.replaceAll("\\s+", " ")};
            for (int i = 0; i < parts.length; i++) {
                if (i > 0) p.lines.add(new ArrayList<>());
                if (parts[i].isEmpty()) continue;
                Run r = new Run();
                r.text = parts[i].replace('\t', ' ');
                r.begin = b; r.end = e; r.preserve = preserve;
                r.size = cs.size;
                r.color = opacity(color(cs.v.get("color"), 0xffffffff), cs.v);
                r.bg = inSpan ? opacity(color(cs.v.get("backgroundColor"), 0), cs.v) : 0;
                r.italic = "italic".equals(cs.v.get("fontStyle")) || "oblique".equals(cs.v.get("fontStyle"));
                r.bold = "bold".equals(cs.v.get("fontWeight"));
                String dec = cs.v.get("textDecoration");
                r.underline = dec != null && dec.contains("underline") && !dec.contains("noUnderline");
                String fam = cs.v.get("fontFamily");
                fam = fam == null ? "" : fam.toLowerCase(Locale.US);
                r.family = fam.startsWith("monospace") ? 1 : fam.startsWith("serif") || fam.startsWith("proportionalserif") ? 2 : 0;
                String ol = cs.v.get("textOutline");
                if (ol != null && !"none".equals(ol.trim())) {
                    String[] o = ol.trim().split("\\s+");
                    r.outline = o.length >= 2 || (o.length == 1 && !Character.isDigit(o[0].charAt(0))) ? color(o[0], r.color) : 0xff000000;
                }
                p.lines.get(p.lines.size() - 1).add(r);
            }
        }

        /** Default white space: one space between words, none at the start or end of a line. */
        private static void tidy(Para p) {
            for (List<Run> line : p.lines) {
                boolean space = true;                          // the line start counts as a space
                for (Run r : line) {
                    if (r.preserve) { space = r.text.endsWith(" "); continue; }
                    if (space && r.text.startsWith(" ")) r.text = r.text.substring(1);
                    if (!r.text.isEmpty()) space = r.text.endsWith(" ");
                }
                for (int i = line.size() - 1; i >= 0; i--) {
                    Run r = line.get(i);
                    if (r.preserve) break;
                    int e = r.text.length();
                    while (e > 0 && r.text.charAt(e - 1) == ' ') e--;
                    r.text = r.text.substring(0, e);
                    if (!r.text.isEmpty()) break;
                }
                line.removeIf(r -> r.text.isEmpty());
            }
        }

        private Cs derive(Cs parent, java.util.Map<String, String> spec) {
            Cs out = new Cs();
            for (java.util.Map.Entry<String, String> e : parent.v.entrySet()) if (INHERITED.contains(e.getKey())) out.v.put(e.getKey(), e.getValue());
            out.size = parent.size;
            if (spec == null) return out;
            out.v.putAll(spec);
            String fs = spec.get("fontSize");
            if (fs != null) out.size = fontSize(fs, parent.size);
            return out;
        }

        /** Specified style: referenced styles (each with its own chain), then the element's own attributes. */
        private java.util.Map<String, String> spec(org.w3c.dom.Element el) {
            java.util.Map<String, String> out = new java.util.HashMap<>();
            refs(el, out, 0);
            out.putAll(own(el));
            return out;
        }

        private void refs(org.w3c.dom.Element el, java.util.Map<String, String> out, int depth) {
            String refs = attr(el, "style");
            if (refs == null || depth > 8) return;
            for (String id : refs.trim().split("\\s+")) {
                org.w3c.dom.Element s = styles.get(id);
                if (s == null) continue;
                refs(s, out, depth + 1);
                out.putAll(own(s));
            }
        }

        private static java.util.Map<String, String> own(org.w3c.dom.Element el) {
            java.util.Map<String, String> out = new java.util.HashMap<>();
            org.w3c.dom.NamedNodeMap a = el.getAttributes();
            for (int i = 0; i < a.getLength(); i++) {
                org.w3c.dom.Node n = a.item(i);
                String ns = n.getNamespaceURI(), name = n.getLocalName();
                if (ns == null || name == null) continue;
                if (ns.endsWith("#styling") || ns.startsWith("urn:ebu:tt:style")) out.put(name, n.getNodeValue().trim());
            }
            return out;
        }

        private long[] times(org.w3c.dom.Element el, long pb, long pe) {
            String b = attr(el, "begin"), e = attr(el, "end"), d = attr(el, "dur");
            long begin = b != null ? add(time(b), pb) : pb;
            long end = e != null ? add(time(e), pb) : d != null ? add(time(d), begin) : pe;
            return new long[]{Math.max(begin, pb), Math.min(end, pe)};
        }

        private long time(String s) {
            s = s.trim();
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+):(\\d{2}):(\\d{2})(?:\\.(\\d+)|:(\\d+)(?:\\.(\\d+))?)?").matcher(s);
            if (m.matches()) {
                double sec = Long.parseLong(m.group(1)) * 3600.0 + Integer.parseInt(m.group(2)) * 60 + Integer.parseInt(m.group(3));
                if (m.group(4) != null) sec += Double.parseDouble("0." + m.group(4));
                if (m.group(5) != null) sec += (Integer.parseInt(m.group(5)) + (m.group(6) != null ? Double.parseDouble("0." + m.group(6)) : 0)) / frameRate;
                return Math.round(sec * 1e6);
            }
            m = java.util.regex.Pattern.compile("([0-9]+(?:\\.[0-9]+)?)(h|ms|m|s|f|t)").matcher(s);
            if (m.matches()) {
                double v = Double.parseDouble(m.group(1));
                switch (m.group(2)) {
                    case "h": return Math.round(v * 3600e6);
                    case "m": return Math.round(v * 60e6);
                    case "s": return Math.round(v * 1e6);
                    case "ms": return Math.round(v * 1e3);
                    case "f": return Math.round(v / frameRate * 1e6);
                    default: return Math.round(v / tickRate * 1e6);
                }
            }
            return 0;
        }

        /** A length as a fraction of the picture's width (horizontal) or height. */
        private float length(String s, boolean horizontal) {
            float v = number(s);
            if (s.endsWith("%")) return v / 100f;
            if (s.endsWith("px")) return v / (horizontal ? rootW : rootH);
            if (s.endsWith("rw")) return horizontal ? v / 100f : v / 100f * rootW / rootH;
            if (s.endsWith("rh")) return horizontal ? v / 100f * rootH / rootW : v / 100f;
            if (s.endsWith("c")) return v / (horizontal ? cols : rows);
            return 0;
        }

        /** A font size (or line height) as a fraction of the picture's height. */
        private float fontSize(String s, float parent) {
            String[] p = s.trim().split("\\s+");
            String last = p[p.length - 1];
            float v = number(last);
            if (last.endsWith("%")) return parent * v / 100f;
            if (last.endsWith("em")) return parent * v;
            if (last.endsWith("px")) return v / rootH;
            if (last.endsWith("rh")) return v / 100f;
            if (last.endsWith("rw")) return v / 100f * rootW / rootH;
            if (last.endsWith("c")) return v / rows;
            return parent;
        }

        private static float number(String s) {
            int e = 0;
            while (e < s.length() && (Character.isDigit(s.charAt(e)) || s.charAt(e) == '.' || s.charAt(e) == '-' || s.charAt(e) == '+')) e++;
            try { return e == 0 ? 0 : Float.parseFloat(s.substring(0, e)); } catch (NumberFormatException x) { return 0; }
        }

        private static int opacity(int argb, java.util.Map<String, String> spec) {
            String o = spec.get("opacity");
            if (o == null || argb == 0) return argb;
            float a = Math.max(0, Math.min(1, number(o.trim())));
            return Math.round(((argb >>> 24) & 0xff) * a) << 24 | (argb & 0xffffff);
        }

        private static final String[][] NAMED = {{"transparent", "00000000"}, {"black", "000000ff"}, {"silver", "c0c0c0ff"},
                {"gray", "808080ff"}, {"grey", "808080ff"}, {"white", "ffffffff"}, {"maroon", "800000ff"}, {"red", "ff0000ff"},
                {"purple", "800080ff"}, {"fuchsia", "ff00ffff"}, {"magenta", "ff00ffff"}, {"green", "008000ff"},
                {"lime", "00ff00ff"}, {"olive", "808000ff"}, {"yellow", "ffff00ff"}, {"navy", "000080ff"},
                {"blue", "0000ffff"}, {"teal", "008080ff"}, {"aqua", "00ffffff"}, {"cyan", "00ffffff"}};

        /** TTML colour (#rrggbb, #rrggbbaa, rgb(), rgba(), a name) as ARGB. */
        static int color(String s, int fallback) {
            if (s == null) return fallback;
            s = s.trim().toLowerCase(Locale.US);
            String hex = null;
            if (s.startsWith("#")) hex = s.substring(1);
            for (String[] n : NAMED) if (n[0].equals(s)) hex = n[1];
            try {
                if (hex != null && (hex.length() == 6 || hex.length() == 8)) {
                    long v = Long.parseLong(hex, 16);
                    if (hex.length() == 6) return (int) (0xff000000L | v);
                    return (int) ((v & 0xff) << 24 | v >>> 8);
                }
                if (s.startsWith("rgb")) {
                    String[] p = s.substring(s.indexOf('(') + 1, s.indexOf(')')).split(",");
                    int r = Integer.parseInt(p[0].trim()), g = Integer.parseInt(p[1].trim()), b = Integer.parseInt(p[2].trim());
                    int a = p.length > 3 ? Integer.parseInt(p[3].trim()) : 255;
                    return (a & 0xff) << 24 | (r & 0xff) << 16 | (g & 0xff) << 8 | (b & 0xff);
                }
            } catch (RuntimeException ignored) { }
            return fallback;
        }

        private static String param(org.w3c.dom.Element el, String name) {
            org.w3c.dom.NamedNodeMap a = el.getAttributes();
            for (int i = 0; i < a.getLength(); i++) {
                org.w3c.dom.Node n = a.item(i);
                if (name.equals(n.getLocalName()) && n.getNamespaceURI() != null && n.getNamespaceURI().endsWith("#parameter")) return n.getNodeValue();
            }
            return null;
        }

        private static String styling(org.w3c.dom.Element el, String name) {
            org.w3c.dom.NamedNodeMap a = el.getAttributes();
            for (int i = 0; i < a.getLength(); i++) {
                org.w3c.dom.Node n = a.item(i);
                if (name.equals(n.getLocalName()) && n.getNamespaceURI() != null && n.getNamespaceURI().endsWith("#styling")) return n.getNodeValue();
            }
            return null;
        }

        /** An attribute without a namespace (begin, end, region, style). */
        private static String attr(org.w3c.dom.Element el, String name) {
            return el.hasAttributeNS(null, name) ? el.getAttributeNS(null, name) : el.hasAttribute(name) ? el.getAttribute(name) : null;
        }

        private static String id(org.w3c.dom.Element el) {
            return el.hasAttributeNS(XML, "id") ? el.getAttributeNS(XML, "id") : null;
        }

        private static boolean preserve(org.w3c.dom.Element el, boolean inherited) {
            if (!el.hasAttributeNS(XML, "space")) return inherited;
            return "preserve".equals(el.getAttributeNS(XML, "space"));
        }

        private static org.w3c.dom.Element child(org.w3c.dom.Element el, String name) {
            List<org.w3c.dom.Element> c = children(el, name);
            return c.isEmpty() ? null : c.get(0);
        }

        private static List<org.w3c.dom.Element> children(org.w3c.dom.Element el, String name) {
            List<org.w3c.dom.Element> out = new ArrayList<>();
            for (org.w3c.dom.Node n = el.getFirstChild(); n != null; n = n.getNextSibling())
                if (n.getNodeType() == org.w3c.dom.Node.ELEMENT_NODE && TT.equals(n.getNamespaceURI())
                        && (name == null || name.equals(n.getLocalName()))) out.add((org.w3c.dom.Element) n);
            return out;
        }
    }

    // IMSC1 documents of the chosen route, by start; the newest one begun is shown.
    private final List<Imsc.Doc> imscDocs = new ArrayList<>();
    private long imscTime = Long.MIN_VALUE;
    private List<Object> imscActive = new ArrayList<>();

    /** A parsed IMSC1 document of the chosen route (UI thread). */
    void feedImsc(Imsc.Doc d) {
        if (d == null || choice == null || !choice.imsc) return;
        int at = imscDocs.size();
        while (at > 0 && imscDocs.get(at - 1).pts > d.pts) at--;
        if (at > 0 && imscDocs.get(at - 1).pts == d.pts) imscDocs.set(at - 1, d);   // a repeat: the newer copy
        else imscDocs.add(at, d);
        while (imscDocs.size() > 24) imscDocs.remove(0);
        imscTime(imscTime);
    }

    /** The shown picture's time (us on the media timeline); redraws when what is due changes. */
    void imscTime(long t) {
        imscTime = t;
        while (imscDocs.size() >= 2 && imscDocs.get(1).pts <= t) imscDocs.remove(0);
        List<Object> active = new ArrayList<>();
        Imsc.Doc d = imscDoc();
        if (d != null) for (Imsc.Para p : d.paras) {
            if (p.begin > t || t >= p.end) continue;
            active.add(p);
            for (List<Imsc.Run> line : p.lines) for (Imsc.Run r : line) if (r.begin <= t && t < r.end) active.add(r);
        }
        if (!active.equals(imscActive)) { imscActive = active; invalidate(); }
    }

    private Imsc.Doc imscDoc() {
        if (imscTime == Long.MIN_VALUE || imscDocs.isEmpty() || imscDocs.get(0).pts > imscTime) return null;
        return imscDocs.get(0);
    }

    private static final class Seg {
        final Imsc.Run run;
        String text;
        float width;
        Seg(Imsc.Run run, String text) { this.run = run; this.text = text; }
    }

    private Typeface imscFace(Imsc.Run r, CaptioningManager.CaptionStyle user) {
        Typeface base = user != null && user.getTypeface() != null ? user.getTypeface()
                : r.family == 1 ? Typeface.MONOSPACE : r.family == 2 ? Typeface.SERIF : Typeface.SANS_SERIF;
        int style = (r.bold ? Typeface.BOLD : 0) | (r.italic ? Typeface.ITALIC : 0);
        return style == 0 ? base : Typeface.create(base, style);
    }

    private void imscFont(Imsc.Run r, int h, float scale, CaptioningManager.CaptionStyle user) {
        text.setTypeface(imscFace(r, user));
        text.setTextSize(Math.max(8f, r.size * h * scale));
        text.setUnderlineText(r.underline);
    }

    /** A paragraph's lines broken to fit maxW (tts:wrapOption wrap), active runs only. */
    private List<List<Seg>> imscWrap(Imsc.Para p, float maxW, int h, float scale, CaptioningManager.CaptionStyle user) {
        List<List<Seg>> out = new ArrayList<>();
        for (List<Imsc.Run> line : p.lines) {
            List<Seg> cur = new ArrayList<>();
            float curW = 0;
            for (Imsc.Run r : line) {
                if (r.begin > imscTime || imscTime >= r.end) continue;
                imscFont(r, h, scale, user);
                for (String word : r.text.split("(?<= )(?=[^ ])")) {
                    float ww = text.measureText(word), core = text.measureText(word.replaceAll(" +$", ""));
                    if (curW > 0 && curW + core > maxW && !r.preserve) {
                        Seg lastSeg = cur.get(cur.size() - 1);
                        lastSeg.text = lastSeg.text.replaceAll(" +$", "");
                        out.add(cur);
                        cur = new ArrayList<>();
                        curW = 0;
                    }
                    Seg lastSeg = cur.isEmpty() ? null : cur.get(cur.size() - 1);
                    if (lastSeg != null && lastSeg.run == r) lastSeg.text += word;
                    else cur.add(new Seg(r, word));
                    curW += ww;
                }
            }
            for (Seg s : cur) { imscFont(s.run, h, scale, user); s.width = text.measureText(s.text); }
            if (!cur.isEmpty()) out.add(cur);
        }
        return out;
    }

    private void drawImsc(Canvas canvas, int w, int h, float scale, CaptioningManager.CaptionStyle user) {
        Imsc.Doc d = imscDoc();
        if (d == null) return;
        java.util.LinkedHashMap<Imsc.Region, List<Imsc.Para>> byRegion = new java.util.LinkedHashMap<>();
        for (Imsc.Para p : d.paras) {
            if (p.begin > imscTime || imscTime >= p.end) continue;
            List<Imsc.Para> list = byRegion.get(p.region);
            if (list == null) byRegion.put(p.region, list = new ArrayList<>());
            list.add(p);
        }
        for (java.util.Map.Entry<Imsc.Region, List<Imsc.Para>> e : byRegion.entrySet()) {
            Imsc.Region r = e.getKey();
            float rx = r.x * w, ry = r.y * h, rw = r.w * w, rh = r.h * h;
            float cx = rx + r.pad[3] * w, cy = ry + r.pad[0] * h;
            float cw = rw - (r.pad[1] + r.pad[3]) * w, ch = rh - (r.pad[0] + r.pad[2]) * h;
            List<List<List<Seg>>> laid = new ArrayList<>();
            List<float[]> heights = new ArrayList<>();
            float total = 0;
            for (Imsc.Para p : e.getValue()) {
                float lp = p.linePadding * w;
                List<List<Seg>> lines = imscWrap(p, Math.max(1, cw - 2 * lp), h, scale, user);
                float[] hs = new float[lines.size()];
                for (int i = 0; i < lines.size(); i++) {
                    float size = 0;
                    for (Seg s : lines.get(i)) size = Math.max(size, s.run.size * h * scale);
                    hs[i] = p.lineHeight > 0 ? p.lineHeight * h * scale : size * 1.25f;
                    total += hs[i];
                }
                laid.add(lines);
                heights.add(hs);
            }
            if (total == 0) continue;
            int regionFill = user != null && user.hasWindowColor() ? user.windowColor : r.bg;
            if (Color.alpha(regionFill) != 0) { fill.setColor(regionFill); canvas.drawRect(rx, ry, rx + rw, ry + rh, fill); }
            float y = r.displayAlign == 1 ? cy + (ch - total) / 2 : r.displayAlign == 2 ? cy + ch - total : cy;
            y = Math.max(0, Math.min(y, h - total));                       // a larger user font stays on screen
            int pi = 0;
            for (Imsc.Para p : e.getValue()) {
                List<List<Seg>> lines = laid.get(pi);
                float[] hs = heights.get(pi++);
                float lp = p.linePadding * w, block = 0;
                for (float v : hs) block += v;
                if (Color.alpha(p.bg) != 0 && block > 0) { fill.setColor(p.bg); canvas.drawRect(cx, y, cx + cw, y + block, fill); }
                for (int i = 0; i < lines.size(); i++) {
                    List<Seg> line = lines.get(i);
                    float lw = 0;
                    for (Seg s : line) lw += s.width;
                    float x = p.align == 1 ? cx + (cw - lw) / 2 : p.align == 2 ? cx + cw - lp - lw : cx + lp;
                    float size = 0;
                    for (Seg s : line) size = Math.max(size, s.run.size);
                    for (int k = 0; k < line.size(); k++) {
                        Seg s = line.get(k);
                        imscFont(s.run, h, scale, user);
                        Paint.FontMetrics fm = text.getFontMetrics();
                        float baseline = y + (hs[i] - (fm.descent - fm.ascent)) / 2f - fm.ascent;
                        int bg = background(s.run.bg, user);
                        if (Color.alpha(bg) != 0 && !s.text.trim().isEmpty()) {
                            fill.setColor(bg);
                            canvas.drawRect(x - (k == 0 ? lp : 0), y, x + s.width + (k == line.size() - 1 ? lp : 0), y + hs[i], fill);
                        }
                        styleText(s.run.color, s.run.outline != 0 ? 3 : 0, s.run.outline, user);
                        drawRun(canvas, s.text, x, baseline, fm.ascent, fm.descent);
                        x += s.width;
                    }
                    y += hs[i];
                }
            }
        }
        text.setUnderlineText(false);
    }

    // ------------------------------------------------------------ drawing

    private Typeface face(int font708, CaptioningManager.CaptionStyle user) {
        if (user != null && user.getTypeface() != null) return user.getTypeface();
        switch (font708) {
            case 1: case 3: return Typeface.MONOSPACE;
            case 2: return Typeface.SERIF;
            case 4: return Typeface.SANS_SERIF;
            default: return Typeface.SANS_SERIF;
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        if (choice == null) return;
        int w = getWidth(), h = getHeight();
        if (w == 0 || h == 0) return;
        CaptioningManager.CaptionStyle user = captioning != null ? captioning.getUserStyle() : null;
        float scale = captioning != null ? captioning.getFontScale() : 1f;
        // The title-safe area: captions keep 10% in from each edge of the picture.
        float safeW = w * 0.8f, safeH = h * 0.8f, left = w * 0.1f, top = h * 0.1f;
        float lineH = safeH / 15f;
        if (choice.imsc) drawImsc(canvas, w, h, scale, user);
        else if (!choice.digital) draw608(canvas, w, h, lineH, scale, user);
        else draw708(canvas, left, top, safeW, safeH, lineH, scale, user);
    }

    private void styleText(int fg, int edge, int edgeColor, CaptioningManager.CaptionStyle user) {
        int color = user != null && user.hasForegroundColor() ? user.foregroundColor : fg;
        text.setColor(color);
        int edgeType = user != null && user.hasEdgeType() ? user.edgeType : edge708ToAndroid(edge);
        int edgeC = user != null && user.hasEdgeColor() ? user.edgeColor : edgeColor;
        text.clearShadowLayer();
        if (edgeType == CaptioningManager.CaptionStyle.EDGE_TYPE_DROP_SHADOW) text.setShadowLayer(4, 3, 3, edgeC);
        else if (edgeType == CaptioningManager.CaptionStyle.EDGE_TYPE_RAISED) text.setShadowLayer(2, -2, -2, edgeC);
        else if (edgeType == CaptioningManager.CaptionStyle.EDGE_TYPE_DEPRESSED) text.setShadowLayer(2, 2, 2, edgeC);
        pendingOutline = edgeType == CaptioningManager.CaptionStyle.EDGE_TYPE_OUTLINE ? edgeC : 0;
    }

    private int pendingOutline;

    private static int edge708ToAndroid(int edge) {
        switch (edge) {
            case 1: return CaptioningManager.CaptionStyle.EDGE_TYPE_RAISED;
            case 2: return CaptioningManager.CaptionStyle.EDGE_TYPE_DEPRESSED;
            case 3: return CaptioningManager.CaptionStyle.EDGE_TYPE_OUTLINE;
            case 4: case 5: return CaptioningManager.CaptionStyle.EDGE_TYPE_DROP_SHADOW;
            default: return CaptioningManager.CaptionStyle.EDGE_TYPE_NONE;
        }
    }

    private int background(int bg, CaptioningManager.CaptionStyle user) {
        return user != null && user.hasBackgroundColor() ? user.backgroundColor : bg;
    }

    private void drawRun(Canvas canvas, String s, float x, float baseline, float ascent, float descent) {
        if (pendingOutline != 0) {
            int color = text.getColor();
            Paint.Style st = text.getStyle();
            text.setStyle(Paint.Style.STROKE);
            text.setStrokeWidth(text.getTextSize() / 10f);
            text.setColor(pendingOutline);
            canvas.drawText(s, x, baseline, text);
            text.setStyle(st);
            text.setColor(color);
        }
        canvas.drawText(s, x, baseline, text);
    }

    private void draw608(Canvas canvas, int w, int h, float lineH, float scale, CaptioningManager.CaptionStyle user) {
        Cea608 d = line21.channels[choice.number - 1];
        // 608 lays out on a 4:3 picture: its grid is the 4:3 middle of a wider screen.
        float gridW = Math.min(w, h * 4f / 3f) * 0.8f, gridLeft = (w - gridW) / 2f, gridTop = h * 0.1f;
        float cellW = gridW / Cea608.COLS;
        text.setTypeface(user != null && user.getTypeface() != null ? user.getTypeface() : Typeface.MONOSPACE);
        text.setTextSize(lineH * 0.78f * scale);
        Paint.FontMetrics fm = text.getFontMetrics();
        for (int r = 0; r < Cea608.ROWS; r++) {
            char[] row = d.shown[r];
            int first = -1, last = -1;
            for (int k = 0; k < Cea608.COLS; k++) if (row[k] != 0) { if (first < 0) first = k; last = k; }
            if (first < 0) continue;
            float y = gridTop + r * lineH;
            float baseline = y + (lineH - (fm.descent - fm.ascent)) / 2f - fm.ascent;
            // Text in runs of one style; each run on the broadcast's black box (608 always has one).
            int k = first;
            while (k <= last) {
                int st = d.shownStyle[r][k], j = k;
                StringBuilder run = new StringBuilder();
                while (j <= last && d.shownStyle[r][j] == st) { run.append(row[j] == 0 ? ' ' : row[j]); j++; }
                float x = gridLeft + k * cellW;
                float runW = Math.max(text.measureText(run.toString()), cellW * run.length());
                fill.setColor(background(Color.BLACK, user));
                canvas.drawRect(x - cellW * 0.25f, y, x + runW + cellW * 0.25f, y + lineH, fill);
                text.setTextSkewX((st & 8) != 0 ? -0.25f : 0f);
                text.setUnderlineText((st & 16) != 0);
                styleText(Cea608.COLORS[st & 7], 0, Color.BLACK, user);
                drawRun(canvas, run.toString(), x, baseline, fm.ascent, fm.descent);
                k = j;
            }
        }
        text.setTextSkewX(0);
        text.setUnderlineText(false);
    }

    private void draw708(Canvas canvas, float left, float top, float safeW, float safeH, float lineH, float scale,
                         CaptioningManager.CaptionStyle user) {
        Window[] ws = dtvcc.service.windows.clone();
        java.util.Arrays.sort(ws, (a, b) -> b.priority - a.priority);      // 0 is the highest priority: drawn last
        for (Window win : ws) {
            if (!win.defined || !win.visible || !win.hasText()) continue;
            float size = lineH * 0.78f * scale * (win.size == 0 ? 0.8f : win.size == 2 ? 1.25f : 1f);
            text.setTextSize(size);
            Paint.FontMetrics fm = text.getFontMetrics();
            float rowH = Math.max(lineH, fm.descent - fm.ascent);
            float pad = size * 0.35f;
            float boxW = 0;
            int n = win.lines.size();
            float[] widths = new float[n];
            for (int r = 0; r < n; r++) {
                String line = trimEnd(win.lines.get(r).toString());
                float lw = 0;
                for (int[] st : win.styles.get(r)) {
                    if (st[0] >= line.length()) continue;
                    text.setTypeface(face(st[5], user));
                    lw = Math.max(lw, measureTo(line, st, win));
                }
                widths[r] = lw;
                boxW = Math.max(boxW, lw);
            }
            float boxH = rowH * n;
            // Anchor: a 210 x 75 grid (16:9), or percentages.
            float ax = win.relative ? win.anchorH / 100f * safeW : win.anchorH / 209f * safeW;
            float ay = win.relative ? win.anchorV / 100f * safeH : win.anchorV / 74f * safeH;
            int hp = win.anchorPoint % 3, vp = Math.min(2, win.anchorPoint / 3);
            float bx = left + ax - (hp == 1 ? boxW / 2 : hp == 2 ? boxW : 0);
            float by = top + ay - (vp == 1 ? boxH / 2 : vp == 2 ? boxH : 0);
            bx = Math.max(left - pad, Math.min(bx, left + safeW - boxW + pad));
            by = Math.max(top, Math.min(by, top + safeH - boxH));
            int windowFill = user != null && user.hasWindowColor() ? user.windowColor : win.fillColor;
            if (Color.alpha(windowFill) != 0) {
                fill.setColor(windowFill);
                canvas.drawRect(bx - pad, by, bx + boxW + pad, by + boxH, fill);
            }
            for (int r = 0; r < n; r++) {
                String line = trimEnd(win.lines.get(r).toString());
                if (line.trim().isEmpty()) continue;
                float shift = win.justify == 1 ? boxW - widths[r] : win.justify == 2 ? (boxW - widths[r]) / 2 : 0;
                float y = by + r * rowH, baseline = y + (rowH - (fm.descent - fm.ascent)) / 2f - fm.ascent;
                for (int[] st : win.styles.get(r)) {
                    int a = st[0], e = Math.min(st[1], line.length());
                    if (a >= e) continue;
                    String run = line.substring(a, e);
                    text.setTypeface(face(st[5], user));
                    text.setTextSkewX((st[4] & 1) != 0 ? -0.25f : 0f);
                    text.setUnderlineText((st[4] & 2) != 0);
                    float x = bx + shift + text.measureText(line, 0, a);
                    int bg = background(st[3], user);
                    if (Color.alpha(bg) != 0 && !run.trim().isEmpty()) {
                        fill.setColor(bg);
                        canvas.drawRect(x, y, x + text.measureText(run), y + rowH, fill);
                    }
                    styleText(st[2], st[6], st[7], user);
                    drawRun(canvas, run, x, baseline, fm.ascent, fm.descent);
                }
            }
        }
        text.setTextSkewX(0);
        text.setUnderlineText(false);
    }

    private float measureTo(String line, int[] st, Window win) {
        int e = Math.min(st[1], line.length());
        return text.measureText(line, 0, e);
    }

    private static String trimEnd(String s) {
        int e = s.length();
        while (e > 0 && s.charAt(e - 1) == ' ') e--;
        return s.substring(0, e);
    }
}
