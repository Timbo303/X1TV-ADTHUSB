// SPDX-License-Identifier: GPL-2.0-only
#ifndef X1_BITRATE_H
#define X1_BITRATE_H
#include <stdint.h>
#include <string.h>

// Live bitrates measured in back-to-back 1 s windows of real time, from the packets as they arrive
// (never from media segment sizes, which come in chunks).
//   ATSC 1.0: the window is timed by the stream's own 27 MHz PCR: it closes on the first PCR at or
//             after 1 s of PCR time, and covers exactly the packets after the opening PCR packet up
//             to the closing one. Independent of USB and thread scheduling.
//   ATSC 3.0: there is no PCR; the window closes on a USB transfer boundary at or after 1 s, so it
//             covers exactly the bytes the tuner delivered in that measured interval.
// Media bitrates (what the encoder spends): each coded frame's size as carried in the broadcast
// (PES payload or ISO BMFF sample, before anything X1 TV adds for its decoders), spread evenly
// over the frame's own duration and summed per 1 s of the stream's presentation time. A frame
// that straddles a window edge is split, so constant-rate audio reads its exact rate every second
// (AC-3 384 kb/s is 1536 bytes per 32 ms: 31.25 frames a second, never a whole number).
// Windows close two windows late, so reordered video pictures (B-frames) land in theirs.
typedef struct {
    int started, warm;
    int64_t base, win, last_pts, period;      // us
    double acc[3];
    double bps;
    int64_t closed_ns;
} X1MediaRate;

static inline void x1_media_restart(X1MediaRate *m, int64_t pts) {
    memset(m, 0, sizeof *m);
    m->started = 1;
    m->base = m->last_pts = pts;
}

static inline void x1_media_add(X1MediaRate *m, int64_t pts, double bytes, int64_t now) {
    if (!m->started) { x1_media_restart(m, pts); return; }   // its duration is not known yet
    int64_t d = pts - m->last_pts;
    // The frame period: the smallest step between consecutive frames (audio steps are all equal;
    // reordered video steps are multiples or negative). Steps under 8 ms are not frames.
    if (d >= 8000 && (!m->period || d < m->period)) m->period = d;
    if (d > 0) m->last_pts = pts;
    if (!m->period) return;
    int64_t t0 = pts - m->base, t1 = t0 + m->period;
    if (t0 < (m->win - 1) * 1000000LL || t0 > (m->win + 4) * 1000000LL) {   // a jump in time
        x1_media_restart(m, pts);
        return;
    }
    // Close windows this frame proves complete (it starts two windows past them).
    while (t0 >= (m->win + 2) * 1000000LL) {
        if (m->warm) { m->bps = m->acc[0] * 8; m->closed_ns = now; }
        m->warm = 1;                  // the first window may lack pictures sent before it began
        m->acc[0] = m->acc[1]; m->acc[1] = m->acc[2]; m->acc[2] = 0;
        m->win++;
    }
    for (int k = 0; k < 3; k++) {
        int64_t w0 = (m->win + k) * 1000000LL, w1 = w0 + 1000000LL;
        int64_t a = t0 > w0 ? t0 : w0, b = t1 < w1 ? t1 : w1;
        if (k == 0 && t0 < w0) a = t0;   // late (reordered) into the oldest open window
        if (b > a) m->acc[k] += bytes * (double)(b - a) / (double)m->period;
    }
}

enum { X1_BR_ALL, X1_BR_PAYLOAD, X1_BR_VIDEO, X1_BR_AUDIO, X1_BR_SIGNALING, X1_BR_COUNT };

typedef struct {
    uint64_t acc[X1_BR_COUNT];      // bytes in the open window
    double bps[X1_BR_COUNT];        // the last closed window
    double seconds;                 // its length
    int64_t closed_ns;              // when it closed (CLOCK_MONOTONIC)
    int clock;                      // 1: PCR, 2: arrival
    // window state
    int open, pcr_pid;
    uint64_t pcr_base;
    int64_t start_ns;
    uint32_t generation;            // the selection the window belongs to
    X1MediaRate media[2];           // X1_VIDEO, X1_AUDIO
} X1Bitrate;

static inline void x1_br_restart(X1Bitrate *b, uint32_t generation) {
    memset(b, 0, sizeof *b);
    b->generation = generation;
}

static inline void x1_br_add(X1Bitrate *b, int which, uint64_t bytes) { b->acc[which] += bytes; }

static inline void x1_br_close(X1Bitrate *b, double seconds, int64_t now, int clock) {
    for (int i = 0; i < X1_BR_COUNT; i++) { b->bps[i] = b->acc[i] * 8.0 / seconds; b->acc[i] = 0; }
    b->seconds = seconds;
    b->closed_ns = now;
    b->clock = clock;
}

// ATSC 1.0: called for a packet carrying a PCR, after that packet was counted.
static inline void x1_br_pcr(X1Bitrate *b, int pid, const uint8_t *p, int64_t now) {
    if ((p[1] & 0x80) || p[4] < 7 || !(p[5] & 0x10) || pid == 0x1fff) return;
    if (b->open && pid != b->pcr_pid) return;                 // one PCR PID times the window
    unsigned ext = (p[10] & 1) * 256u + p[11];
    if (ext >= 300) return;
    uint64_t base = (uint64_t)p[6] << 25 | (uint64_t)p[7] << 17 | (uint64_t)p[8] << 9
                  | (uint64_t)p[9] << 1 | (p[10] >> 7);
    uint64_t ticks = base * 300 + ext, wrap = (1ULL << 33) * 300;
    if (b->open && !(p[5] & 0x80)) {
        uint64_t elapsed = ticks >= b->pcr_base ? ticks - b->pcr_base : wrap - b->pcr_base + ticks;
        if (elapsed < 27000000ULL) return;                     // window still open
        if (elapsed <= 2 * 27000000ULL) x1_br_close(b, elapsed / 27000000.0, now, 1);
        else for (int i = 0; i < X1_BR_COUNT; i++) b->acc[i] = 0;   // a gap: start over
    } else {
        for (int i = 0; i < X1_BR_COUNT; i++) b->acc[i] = 0;   // first PCR or a discontinuity
    }
    b->open = 1;
    b->pcr_pid = pid;
    b->pcr_base = ticks;
}

// ATSC 3.0: called after each USB transfer has been fed.
static inline void x1_br_transfer(X1Bitrate *b, int64_t now) {
    if (!b->open) { for (int i = 0; i < X1_BR_COUNT; i++) b->acc[i] = 0; b->open = 1; b->start_ns = now; return; }
    int64_t elapsed = now - b->start_ns;
    if (elapsed < 1000000000LL) return;
    if (elapsed <= 2000000000LL) x1_br_close(b, elapsed / 1e9, now, 2);
    else for (int i = 0; i < X1_BR_COUNT; i++) b->acc[i] = 0;
    b->start_ns = now;
}

// The last window, if it closed within the past 2.5 s (else the stream stopped).
static inline int x1_br_fresh(const X1Bitrate *b, int64_t now) {
    return b->closed_ns && now - b->closed_ns < 2500000000LL;
}
#endif
