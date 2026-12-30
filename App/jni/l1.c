// SPDX-License-Identifier: GPL-2.0-only
// PLP list from Sony's L1-Basic monitor registers and raw L1-Detail.
// Follows ATSC3L1.swift (A/322 Tables 9.2 and 9.8/9.9) and Signaling.java.
#include "l1.h"
#include <string.h>

typedef struct { const uint8_t *b; int bits, at, bad; } Bits;

static int rd(Bits *r, int n) {
    uint32_t v = 0;
    for (int i = 0; i < n; i++) {
        if (r->at >= r->bits) { r->bad = 1; return 0; }
        v = (v << 1) | ((r->b[r->at >> 3] >> (7 - (r->at & 7))) & 1);
        r->at++;
    }
    return v;
}

static void put(uint8_t *out, int *bit, int value, int width) {
    for (int s = width - 1; s >= 0; s--, (*bit)++)
        out[*bit / 8] |= ((value >> s) & 1) << (7 - *bit % 8);
}

int l1_plps(const uint8_t reg[29], const uint8_t *detail, int detail_size, int *ids, int *lls, int max, int *bsid) {
    uint8_t basic[25] = {0};
    int bit = 0, start = (reg[1] & 1) == 0 ? 2 : 5;
    put(basic, &bit, reg[0], 8);
    put(basic, &bit, reg[1], 3);
    put(basic, &bit, reg[start], 8);
    put(basic, &bit, reg[start + 1], 8);
    put(basic, &bit, reg[start + 2], 7);
    for (int i = 8; i < 29; i++) put(basic, &bit, reg[i], i == 18 ? 6 : 8);

    Bits b = {basic, 200, 0, 0};
    int version = rd(&b, 3);
    rd(&b, 2);
    int time_info = rd(&b, 2);
    rd(&b, 3);
    rd(&b, (rd(&b, 1) == 0) ? 23 : 23);   // frame length/time offset + additional samples
    int subframes = rd(&b, 8);
    rd(&b, 8);                            // preamble symbols, reduced carriers, content tag
    int size = rd(&b, 13);
    rd(&b, 24);                           // detail FEC, parity, total cells
    int first_mimo = rd(&b, 1);
    rd(&b, 2 + 2 + 3 + 4 + 11 + 5 + 3);
    int sbs_first = rd(&b, 1), sbs_last = rd(&b, 1);
    if (b.bad || size != detail_size || version > 1 || subframes > 3) return -1;

    Bits r = {detail, detail_size * 8, 0, 0};
    int dversion = rd(&r, 4), rfs = rd(&r, 3);
    for (int i = 0; i < rfs; i++) rd(&r, 19);
    if (time_info) rd(&r, 42 + (time_info >= 2 ? 10 : 0) + (time_info >= 3 ? 10 : 0));
    int n = 0;
    for (int sf = 0; sf <= subframes; sf++) {
        int mimo = first_mimo, sf_first = sbs_first, sf_last = sbs_last;
        if (sf > 0) {
            mimo = rd(&r, 1);
            rd(&r, 2 + 2 + 3 + 4 + 11 + 5 + 3);
            sf_first = rd(&r, 1);
            sf_last = rd(&r, 1);
        }
        if (subframes > 0) rd(&r, 1);
        rd(&r, 1);
        if (sf_first || sf_last) rd(&r, 13);
        int plps = rd(&r, 6) + 1;
        for (int p = 0; p < plps; p++) {
            int id = rd(&r, 6), flag = rd(&r, 1), layer = rd(&r, 2);
            rd(&r, 24 + 24 + 2);
            int fec = rd(&r, 4), modulation = -1;
            if (fec <= 5) { modulation = rd(&r, 4); rd(&r, 4); }
            int ti = rd(&r, 2);
            if (ti == 0) rd(&r, 15); else if (ti == 1) rd(&r, 22);
            if (rfs > 0) {
                int bonded = rd(&r, 3);
                if (bonded > 0) { rd(&r, 2); for (int k = 0; k <= bonded; k++) rd(&r, 3); }
            }
            if (mimo) rd(&r, 3);
            if (layer == 0) {
                if (rd(&r, 1) == 1) rd(&r, 14 + 24);
                if ((ti == 1 || ti == 2) && modulation == 0) rd(&r, 1);
                if (ti == 1) rd(&r, 14);
                else if (ti == 2) {
                    int inter = rd(&r, 1), blocks = rd(&r, 4);
                    rd(&r, 24);
                    if (inter && blocks) rd(&r, 12 * blocks);
                    rd(&r, 1);
                }
            } else rd(&r, 5);
            if (r.bad) return -1;
            if (sf == 0 && n < max) {       // Sony selects PLPs within the first subframe.
                int dup = 0;
                for (int k = 0; k < n; k++) dup |= ids[k] == id;
                if (!dup) { ids[n] = id; lls[n] = flag; n++; }
            }
        }
    }
    *bsid = dversion >= 1 ? rd(&r, 16) : -1;
    return r.bad ? -1 : n;
}
