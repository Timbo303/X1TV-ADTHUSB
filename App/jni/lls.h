// SPDX-License-Identifier: GPL-2.0-only
// ATSC 3.0 low-level signaling from Sony ALP-div-TS: ALP -> IPv4/UDP -> LLS
// (SLT, also inside SignedMultiTable; signatures are not verified).
#ifndef X1_LLS_H
#define X1_LLS_H
#include <stdint.h>
#include "engine.h"

typedef struct {
    // Optional hooks: every non-LLS UDP datagram, and every LLS table (id, decompressed body).
    void (*udp)(void *ctx, const uint8_t *ip, int size);
    void (*table)(void *ctx, int id, int version, const char *body, int size);
    void *ctx;
    int slt_version;               // Increments when the SLT text changes.
    uint8_t pending[376];
    int pending_len, synced;
    uint8_t alp[65536 + 64];
    int alp_len, active;
    int slt_found, slt_len;
    char slt[65536];
} LlsScan;

void lls_reset(LlsScan *);
void lls_feed(LlsScan *, const uint8_t *data, int size);
void lls_alp_feed(LlsScan *s, const uint8_t *d, int n);
// Services from the latest SLT. *bsid receives the broadcast stream id or -1.
int lls_programs(LlsScan *, X1Program *out, int max, int *bsid);
#endif
