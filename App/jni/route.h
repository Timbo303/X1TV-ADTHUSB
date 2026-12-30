// SPDX-License-Identifier: GPL-2.0-only
// ATSC 3.0 ROUTE (A/331): LCT object reassembly, FDT/EFDT file tables, SLS
// bundles (USBD, S-TSID, MPD, HELD, ...) and DASH media from S-TSID LCT
// channels. Protected services are skipped: their media is never parsed.
#ifndef X1_ROUTE_H
#define X1_ROUTE_H
#include <stdint.h>

typedef struct {
    void *ctx;
    // One access unit of a clear service (Annex B video, AC-4 sync frames).
    void (*sample)(void *ctx, int service, int kind, int codec, int64_t pts_us, const uint8_t *data, int size, int key);
    // A media track's init segment was understood.
    void (*track)(void *ctx, int service, int kind, int codec, int width, int height);
    // A complete delivered file whose content changed: SLS fragments
    // ("sls/<service>/<location>"), ESG and other ROUTE files ("file/<service>/<name>").
    void (*object)(void *ctx, int service, const char *name, const char *type, const uint8_t *data, int size);
    // Recording: the record service's media LCT packets exactly as received (init = the
    // packet belongs to the track's init segment; length = the object's size, -1 unknown).
    void (*raw)(void *ctx, int service, int kind, int init, uint32_t toi, uint32_t offset, int64_t length,
                int close, const uint8_t *data, int size);
    // One caption document (an IMSC1 sample) of the route a3_text chose. Optional.
    void (*text)(void *ctx, int service, int64_t pts_us, const uint8_t *data, int size);
} A3Callbacks;

typedef struct A3 A3;

A3 *a3_new(const A3Callbacks *);
void a3_free(A3 *);
// Leaves the current multiplex (remembering its service mappings and init segments)
// and starts on the one at hz, restoring what was learned there before.
void a3_reset(A3 *, int hz);
// The SLT XML (decompressed). Call again whenever it changes.
void a3_slt(A3 *, const char *slt);
// One IPv4/UDP datagram that is not LLS.
void a3_udp(A3 *, const uint8_t *ip, int size);
// Inside a sample callback: that sample's size as carried, before framing added for decoders.
int64_t a3_sample_size(const A3 *);
// Restricts media parsing to one service (0 = every clear service).
// The service's media headers as last carried (its init segment): kind 0 video parameter sets
// (Annex B), 1 audio decoder configuration. Clear data, read for labels. Returns the length, 0 if
// none yet; *codec is the track's codec (its original format when protected).
int a3_headers(A3 *, int service, int kind, int *codec, uint8_t *out, int cap);
void a3_focus(A3 *, int service);
// Sends one service's media packets to the raw callback (0 = none). Kept across a3_reset.
void a3_record_service(A3 *, int service);
// Several services at once (replaces the set; a3_record_service's one is kept beside it).
void a3_record_services(A3 *, const int *ids, int n);

enum { A3_SLS_SEEN = 1, A3_BROADCAST_MEDIA = 2, A3_INTERNET_MEDIA = 4, A3_APP = 8, A3_PROTECTED = 16 };
// What the service's signaling says so far (A3_* flags), and its SLT category.
int a3_service(A3 *, int service, int *category);
// Service-specific video, audio and signaling destinations in that order.
void a3_endpoints(A3 *, int service, uint32_t ips[3], int ports[3]);

// The service's audio and caption routes (S-TSID), described by its MPD where it says.
// kind: as engine.c Track kinds (3 = described video); text: a caption route.
typedef struct { int tsi, codec, kind, text, playing; char rep[48], lang[4]; } A3Route;
int a3_routes(A3 *, int service, A3Route *out, int max);
// Plays another audio route (its TSI; 0 = the first). Returns 1 if the service has it.
int a3_select_audio(A3 *, int service, int tsi);
// Delivers one caption route's documents to the text callback (0 = none).
void a3_text(A3 *, int service, int tsi);
#endif
