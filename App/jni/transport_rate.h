// SPDX-License-Identifier: GPL-2.0-only
#ifndef X1_TRANSPORT_RATE_H
#define X1_TRANSPORT_RATE_H
#include <stdint.h>

// Count every TS packet (including nulls) between PCRs on the same PID.
// Packet positions and 27 MHz ticks are independent of USB and UI scheduling.
typedef struct {
    uint64_t packets, first, base;
    int64_t last_ns;
    int pid;
    double bps;
} X1Rate;

static inline void x1_rate_pcr(X1Rate *r, int pid, const uint8_t *p, int64_t now) {
    if ((p[1] & 0x80) || p[4] < 1 || p[4] > 183) return;
    if (r->last_ns && r->pid != pid && now - r->last_ns < 1000000000LL) return;
    if (p[5] & 0x80) { r->last_ns = 0; r->bps = 0; }
    if (p[4] < 7 || !(p[5] & 0x10) || pid == 0x1fff) return;
    unsigned ext = (p[10] & 1) * 256u + p[11];
    if (ext >= 300) return;
    uint64_t base = (uint64_t)p[6] << 25 | (uint64_t)p[7] << 17 | (uint64_t)p[8] << 9
                  | (uint64_t)p[9] << 1 | (p[10] >> 7);
    uint64_t ticks = base * 300 + ext, wrap = (1ULL << 33) * 300;
    uint64_t elapsed = ticks >= r->base ? ticks - r->base : wrap - r->base + ticks;
    if (!r->last_ns || now - r->last_ns >= 1000000000LL || elapsed > 54000000) {
        r->bps = 0;
    } else if (elapsed >= 27000000) {
        r->bps = (r->packets - r->first) * (188.0 * 8 * 27000000) / elapsed;
    } else {
        r->last_ns = now;
        return;
    }
    r->pid = pid;
    r->base = ticks;
    r->first = r->packets;
    r->last_ns = now;
}

static inline double x1_rate_bps(const X1Rate *r, int64_t now) {
    return now - r->last_ns < 1000000000LL ? r->bps : 0;
}
#endif
