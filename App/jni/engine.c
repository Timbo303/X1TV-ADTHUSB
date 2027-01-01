// SPDX-License-Identifier: GPL-2.0-only
// X1 TV engine. See engine.h.
#include "engine.h"
#include "lls.h"
#include "l1.h"
#include "route.h"
#include "transport_rate.h"
#include "bitrate.h"
#include "codecs.h"
#include "mp4.h"
#include <zlib.h>
#include "../../HDTVMate/hdtvmate.h"
#include <errno.h>
#include <poll.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <time.h>
#include <unistd.h>
#include <linux/usbdevice_fs.h>

#if defined(__ANDROID__) && !defined(X1_CLI)
#include <android/log.h>
#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "X1Engine", __VA_ARGS__)
#else
#define LOG(...) (fprintf(stderr, __VA_ARGS__), fputc('\n', stderr))
#endif

#define TS_ENDPOINT 0x84
#define URB_BYTES   (188 * 87)   // ~64 KB per URB: matches ADTH bulk transfer size
#define URB_COUNT   64            // ~4 MB ring buffer to absorb I2C status polls without drops
#define MAX_PROGRAMS 32
#define VIDEO_CACHE_LIMIT (10u << 20)
#define AUDIO_CACHE_FRAMES 400      // AC-4 frames are 33 ms; 400 covers two 2 s GOPs.
#define OBJECT_QUEUE_BYTES (24u << 20)
#define SEEN_TABLES 2048
#define QUEUE_LIMIT_BYTES (32u << 20)
#define VIEW_QUEUE_LIMIT_BYTES (8u << 20)

static int64_t now_ns(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000000000 + t.tv_nsec;
}

// ------------------------------------------------------------ AU lists ----

typedef struct Node { struct Node *next; X1Frame f; uint8_t *data; } Node;
typedef struct { Node *head, *tail; int count; size_t bytes; } List;

static Node *node_new(const X1Frame *f, const uint8_t *data) {
    Node *n = malloc(sizeof *n);
    if (!n) return NULL;
    n->data = malloc(f->size > 0 ? (size_t)f->size : 1);
    if (!n->data) { free(n); return NULL; }
    memcpy(n->data, data, (size_t)f->size);
    n->f = *f;
    n->next = NULL;
    return n;
}

static void list_push(List *l, Node *n) {
    if (!n) return;
    if (l->tail) l->tail->next = n; else l->head = n;
    l->tail = n;
    l->count++;
    l->bytes += (size_t)n->f.size;
}

static Node *list_pop(List *l) {
    Node *n = l->head;
    if (!n) return NULL;
    l->head = n->next;
    if (!l->head) l->tail = NULL;
    l->count--;
    l->bytes -= (size_t)n->f.size;
    return n;
}

static void list_clear(List *l) {
    Node *n;
    while ((n = list_pop(l))) { free(n->data); free(n); }
}

// ------------------------------------------------------------ Demux ----

typedef struct {
    uint8_t *buf;
    int len, cap, expected, active, bad;
    int64_t pts;          // 90 kHz, -1 if absent
} Pes;

typedef struct { uint8_t buf[4300]; int len, need; } Section;

typedef struct {
    // Audio framing state (AC-3 / E-AC-3 / ADTS)
    uint8_t carry[65536];          // ATSC PES can pack several 5.1 AC-3 frames.
    int carry_len, pending_offset;
    int bad_from, bad_to;          // carry bytes from a damaged PES (lost packets), or -1
    int64_t pending_pts, running_pts;
    X1Latm latm;                   // LATM/LOAS AAC: the stream's AudioSpecificConfig
} AudioFramer;

#define MAX_TRACKS 8
#define MAX_CAPTION_SERVICES 16
// Audio kinds (A/52 bsmod, ISO 639 audio_type): 0 main, 1 music & effects, 2 hearing impaired,
// 3 described video, 4 dialogue, 5 commentary, 6 emergency, 7 voice over, 8 clean effects.
// layout as signalled: 0 unknown, 1 mono, 2 stereo, 3 dual mono, 4 surround (more than 2).
typedef struct { int pid, type, codec, kind, layout, opus_cc; char lang[4]; } Track;
typedef struct { int number, digital, easy, wide; char lang[4]; } CaptionService;

typedef struct {
    int number, pmt_pid, pmt_seen;
    X1Program info;
    Track tracks[MAX_TRACKS];
    int track_count, audio_pick;   // audio_pick: the PID the viewer chose, 0 = the first
    CaptionService captions[MAX_CAPTION_SERVICES];
    int caption_count;
    int vcodec, acodec;
    int64_t last_audio_us;         // Newest cached audio PTS (us), or INT64_MIN.
    int64_t last_pts;              // 33-bit unwrap state, -1 = none. Per program: subchannels
                                   // of one multiplex can run unrelated encoder clocks.
    List vcache, acache;
    AudioFramer framer;
    int opus_cc;                   // Opus-in-TS channel_config_code, -1 = none given (stereo)
    uint8_t vcfg[1024];            // MPEG-4 Part 2: the last VOS..VOL headers, for I-VOPs without them
    int vcfg_len;
} Program;

enum { PID_NONE, PID_PAT, PID_PMT, PID_PSIP, PID_VIDEO, PID_AUDIO };

typedef struct {
    uint8_t kind[8192];
    int8_t prog[8192];
    int8_t cc[8192];
    Pes *pes[8192];
    Section *sect[8192];
    Program programs[MAX_PROGRAMS];
    int program_count, tsid, pat_seen, vct_seen;
    int gps_utc_offset;                  // From the STT (A/65), seconds.
    struct { int source, major, minor; } sources[MAX_PROGRAMS];
    int source_count;
    uint8_t carry[188];
    int carry_len;
    uint64_t continuity_errors;
    uint64_t ts_packets, tei_packets;    // For symbol quality (RS uncorrectable flag).
    uint64_t damaged_video, damaged_audio_kept, damaged_audio_dropped;
    int64_t damaged_ns;                  // Last damaged PES (lost or errored packets): frames near it carry X1_FLAG_DAMAGED.
    X1Rate rate;
    // The multiplex view (x1e_pids): packets per PID since the tune, continuity errors, and what
    // the PAT, PMTs and MGT say each PID carries.
    uint32_t pid_packets[8192];
    uint16_t pid_errors[8192];
    uint8_t pid_type[8192];              // PMT stream_type
    uint16_t pid_program[8192];          // PAT/PMT: the program it belongs to
    uint16_t pid_table[8192];            // MGT table_type: EIT-k 0x100+k, ETT-k 0x200+k, channel ETT 4
    uint8_t pid_flags[8192];             // 1 a PCR PID, 2 scrambled packets seen, 4 TEI packets seen
} Demux;

// A Multiview output: another program of the multiplex, started like a selection.
typedef struct {
    int number, audio, vstarted, astarted;
    uint32_t serial;
    int64_t start_pts;
    X1Program hint;               // PIDs from the caller's scan, reapplied after a retune.
} View;

// ----------------------------------------------------------- Recorder ----
// One recording at a time, of any program on the tuned multiplex. ATSC 1.0: the program's
// transport packets (its PMT's PIDs) behind a PAT that lists only it, in 64 KB batches.
// ATSC 3.0: the service's DASH init and media segments, reassembled from ROUTE exactly as
// sent. The app reads them with x1e_record_read; it never records protected services.
#define REC_QUEUE_LIMIT (64u << 20)
#define REC_TS_BATCH (188 * 348)

typedef struct {
    uint32_t toi, init_crc;
    int active, done, damaged, init_len, init_cap;
    int64_t length;
    uint8_t *buf, *init;
    int len, cap;
} RecSeg;

typedef struct {
    int active, standard, number;
    int es[24], nes;
    uint8_t pat_cc;
    uint8_t ts[REC_TS_BATCH];
    int ts_len;
    int64_t ts_ns;
    RecSeg seg[2];
    List q;
    uint64_t dropped;
    pthread_cond_t wake;
} Rec;

struct X1Engine {
    // ADTH SL3000 188-byte 0x57 0x19 0x68 0x24 TLV unpacker state
    uint8_t adth_hdr[188];
    int adth_hdr_len;
    int adth_rem;          // Remaining valid ALP payload bytes in current block
    int adth_pad;          // Trailing padding bytes to discard after adth_rem
    int adth_is_alp;       // 1 if type != 209
    int fd;
    BDCMate *mate;
    pthread_t reader, control;
    pthread_mutex_t ctl;               // Serializes I2C sequences (tune vs. status).
    pthread_mutex_t m;                 // Demux, queues and selection state.
    pthread_cond_t wake_control, wake_out[X1_OUTPUTS], wake_text;
    List text_out;                 // ATSC 3.0 caption documents of the selected service
    int text_route;                // its caption route (TSI), 0 = none
    volatile int stop;

    int request_pending;
    X1Tune request;
    int64_t request_ns;

    int cur_hz, cur_standard, tuned;
    int dropping, drop_urbs;
    uint32_t serial;
    // Live bitrates of the selection (bitrate.h): the PIDs or IP flows they count.
    X1Bitrate br;
    int br_vpid, br_apid, br_pmt;
    uint32_t br_ip[3];
    int br_port[3];
    X1Tune hint;
    int sel_number, sel_vstarted, sel_astarted, same_multiplex;
    int track_switch;              // The next audio START follows an audio track change
    int64_t sel_start_pts, select_ns;
    int ms_tuned, ms_video, ms_audio;
    // Signal loss: once the selection has carried media, no media for a while retunes the
    // same channel, again and again, until it comes back (a TV never gives up on a channel).
    int media_seen;
    int64_t media_ns, watchdog_ns;

    Demux dmx;
    LlsScan lls;
    A3 *a3;
    int a3_slt_version;
    List out[X1_OUTPUTS];         // Main video, main audio, then two per view.
    View views[X1_MAX_VIEWS + 1]; // views[0] unused: the main selection has its own state.
    uint32_t view_serial;
    // Guide and signaling files for the app (ESG, SLS, PSIP EIT/ETT, LLS).
    struct Obj *obj_head, *obj_tail;
    size_t obj_bytes;
    struct { uint32_t key, crc; } seen[SEEN_TABLES];
    int seen_count, seen_next;
    uint64_t bytes;

    int signal_locked, signal_snr_valid, signal_rssi_valid;
    double signal_snr, signal_rssi;
    X1ScanSignal scan_sig;             // ATSC 3.0 seen during the last scan
    double scan_snr_sum, scan_rssi_sum;
    int scan_snr_n, scan_rssi_n;
    int signal_sq_valid;
    double signal_sq;
    uint64_t sq_packets, sq_tei;         // Counts at the last ATSC 1.0 sample.
    Rec rec[X1_REC_TAPS];          // 0: the DVR; 1..: LAN streams
};

typedef struct Obj { struct Obj *next; int service, hz, size; char name[160], type[96]; uint8_t *data; } Obj;



static const uint32_t *crc_table(void) {
    static uint32_t table[256];
    static int ready;
    if (!ready) {
        for (uint32_t i = 0; i < 256; i++) {
            uint32_t c = i << 24;
            for (int j = 0; j < 8; j++) c = c & 0x80000000 ? (c << 1) ^ 0x04C11DB7 : c << 1;
            table[i] = c;
        }
        ready = 1;
    }
    return table;
}

static int crc_ok(const uint8_t *data, int size) {
    const uint32_t *t = crc_table();
    uint32_t crc = 0xffffffff;
    for (int i = 0; i < size; i++) crc = (crc << 8) ^ t[(crc >> 24) ^ data[i]];
    return crc == 0;
}

static int64_t unwrap(int64_t *last, int64_t pts) {
    if (*last >= 0) {
        int64_t base = *last & ~((1LL << 33) - 1);
        int64_t best = base + pts;
        for (int k = -1; k <= 1; k++) {
            int64_t c = base + k * (1LL << 33) + pts;
            if (llabs(c - *last) < llabs(best - *last)) best = c;
        }
        pts = best;
    }
    *last = pts;
    return pts;
}

static void demux_reset(Demux *d) {
    for (int i = 0; i < 8192; i++) {
        if (d->pes[i]) { free(d->pes[i]->buf); free(d->pes[i]); d->pes[i] = NULL; }
        if (d->sect[i]) { free(d->sect[i]); d->sect[i] = NULL; }
    }
    for (int i = 0; i < d->program_count; i++) {
        list_clear(&d->programs[i].vcache);
        list_clear(&d->programs[i].acache);
    }
    memset(d, 0, sizeof *d);
    memset(d->cc, -1, sizeof d->cc);
    d->tsid = -1;
    d->gps_utc_offset = 18;
    d->kind[0] = PID_PAT;
    d->kind[0x1ffb] = PID_PSIP;
}

static int codec_for(int stream_type, int video) { return x1c_codec_for(stream_type, video); }

static Program *program_for(Demux *d, int number, int create) {
    for (int i = 0; i < d->program_count; i++) if (d->programs[i].number == number) return &d->programs[i];
    if (!create || d->program_count == MAX_PROGRAMS) return NULL;
    Program *p = &d->programs[d->program_count++];
    memset(p, 0, sizeof *p);
    p->number = p->info.number = number;
    p->framer.pending_pts = p->framer.running_pts = -1;
    p->framer.bad_from = -1;
    p->last_audio_us = INT64_MIN;
    p->last_pts = -1;
    p->opus_cc = -1;
    return p;
}

static void route_pids(Demux *d, Program *p) {
    int index = (int)(p - d->programs);
    if (p->info.vpid > 0 && p->info.vpid < 0x1fff && (p->vcodec = codec_for(p->info.vtype, 1))) {
        d->kind[p->info.vpid] = PID_VIDEO;
        d->prog[p->info.vpid] = (int8_t)index;
    }
    if (p->info.apid > 0 && p->info.apid < 0x1fff && (p->acodec = codec_for(p->info.atype, 0))) {
        d->kind[p->info.apid] = PID_AUDIO;
        d->prog[p->info.apid] = (int8_t)index;
    }
}

// ------------------------------------------------------- Output logic ----

static int has_video(const Program *p) { return p->vcodec != 0; }

static Program *selected(X1Engine *e) {
    Demux *d = &e->dmx;
    if (e->sel_number) return program_for(d, e->sel_number, 0);
    for (int i = 0; i < d->program_count; i++)
        if (d->programs[i].vcodec && !d->programs[i].info.hidden) return &d->programs[i];
    return NULL;
}

// The selection's flows for the bitrate meter. Under e->m.
static void br_flows(X1Engine *e) {
    Program *p = e->cur_standard == X1_STD_ATSC1 ? selected(e) : NULL;
    e->br_vpid = p && p->info.vpid > 0 ? p->info.vpid : -1;
    e->br_apid = p && p->info.apid > 0 ? p->info.apid : -1;
    e->br_pmt = p && p->pmt_pid > 0 ? p->pmt_pid : -1;
    if (e->cur_standard == X1_STD_ATSC3 && e->a3) a3_endpoints(e->a3, e->sel_number, e->br_ip, e->br_port);
    else { memset(e->br_ip, 0, sizeof e->br_ip); memset(e->br_port, 0, sizeof e->br_port); }
}

static void br_check(X1Engine *e) {
    if (e->br.generation == e->serial && e->br.generation) return;
    x1_br_restart(&e->br, e->serial);
    br_flows(e);
}

static void out_push(X1Engine *e, int kind, const Node *src, int flags) {
    if (e->out[kind].bytes > QUEUE_LIMIT_BYTES) {   // Player stalled: drop the backlog.
        list_clear(&e->out[kind]);
        e->sel_vstarted = e->sel_astarted = 0;
        return;
    }
    X1Frame f = src->f;
    f.flags |= flags;
    f.serial = e->serial;
    list_push(&e->out[kind], node_new(&f, src->data));
    pthread_cond_signal(&e->wake_out[kind]);
}

static void start_audio_from_cache(X1Engine *e, Program *p) {
    for (Node *n = p->acache.head; n; n = n->next) {
        if (n->f.pts_us < e->sel_start_pts - 40000) continue;
        out_push(e, X1_AUDIO, n, e->sel_astarted ? 0 : X1_FLAG_START);
        e->sel_astarted = 1;
    }
}

// Begin output for the selected program from its caches. Called on selection.
// The newest cached keyframe whose PTS the cached audio already reaches, so
// picture and sound can start together. Falls back to the oldest keyframe.
static Node *start_keyframe(Program *p) {
    Node *best = NULL;
    for (Node *n = p->vcache.head; n; n = n->next) {
        if (!(n->f.flags & X1_FLAG_KEY)) continue;
        if (!best || !p->acodec || n->f.pts_us <= p->last_audio_us + 50000) best = n;
        if (p->acodec && n->f.pts_us > p->last_audio_us + 50000) break;
    }
    return best;
}

// Drop whole GOPs from the front while a later keyframe is already covered by
// audio (or, without audio, keep only the newest GOP). Bounded by size.
static void trim_video(Program *p) {
    for (;;) {
        Node *second = NULL;
        for (Node *n = p->vcache.head ? p->vcache.head->next : NULL; n; n = n->next)
            if (n->f.flags & X1_FLAG_KEY) { second = n; break; }
        if (!second) return;
        int covered = !p->acodec || second->f.pts_us <= p->last_audio_us + 50000;
        if (!covered && p->vcache.bytes <= VIDEO_CACHE_LIMIT) return;
        while (p->vcache.head != second) { Node *o = list_pop(&p->vcache); free(o->data); free(o); }
    }
}

static void start_selection(X1Engine *e) {
    Program *p = selected(e);
    if (!p) return;
    if (has_video(p)) {
        Node *n = start_keyframe(p);
        if (!n) return;
        e->sel_start_pts = n->f.pts_us;
        for (; n; n = n->next) {
            out_push(e, X1_VIDEO, n, e->sel_vstarted ? 0 : X1_FLAG_START);
            e->sel_vstarted = 1;
        }
        start_audio_from_cache(e, p);
    } else {
        for (Node *n = p->acache.head; n; n = n->next) {
            out_push(e, X1_AUDIO, n, e->sel_astarted ? 0 : X1_FLAG_START);
            e->sel_astarted = 1;
        }
    }
}

// ------------------------------------------------------------- Views ----

static void view_clear(X1Engine *e, int index) {
    View *v = &e->views[index];
    list_clear(&e->out[2 * index + X1_VIDEO]);
    list_clear(&e->out[2 * index + X1_AUDIO]);
    v->vstarted = v->astarted = 0;
}

static void view_push(X1Engine *e, int index, int kind, const Node *src, int flags) {
    View *v = &e->views[index];
    List *q = &e->out[2 * index + kind];
    if (q->bytes > VIEW_QUEUE_LIMIT_BYTES) {   // Its player stalled: restart at a keyframe.
        view_clear(e, index);
        return;
    }
    X1Frame f = src->f;
    f.flags |= flags;
    f.serial = v->serial;
    list_push(q, node_new(&f, src->data));
    pthread_cond_signal(&e->wake_out[2 * index + kind]);
}

static void view_audio_from_cache(X1Engine *e, int index, Program *p) {
    View *v = &e->views[index];
    if (!v->audio || (has_video(p) && !v->vstarted)) return;
    for (Node *n = p->acache.head; n; n = n->next) {
        if (has_video(p) && n->f.pts_us < v->start_pts - 40000) continue;
        view_push(e, index, X1_AUDIO, n, v->astarted ? 0 : X1_FLAG_START);
        v->astarted = 1;
    }
}

static void view_start(X1Engine *e, int index) {
    View *v = &e->views[index];
    Program *p = v->number > 0 ? program_for(&e->dmx, v->number, 0) : NULL;
    if (!p) return;
    if (has_video(p)) {
        Node *n = start_keyframe(p);
        if (!n) return;
        v->start_pts = n->f.pts_us;
        for (; n; n = n->next) {
            view_push(e, index, X1_VIDEO, n, v->vstarted ? 0 : X1_FLAG_START);
            v->vstarted = 1;
        }
    }
    view_audio_from_cache(e, index, p);
}

// A new access unit n of program p (already cached) for every view showing p.
static void view_emit(X1Engine *e, Program *p, int kind, const Node *n, int key) {
    for (int i = 1; i <= X1_MAX_VIEWS; i++) {
        View *v = &e->views[i];
        if (v->number <= 0 || v->number != p->number) continue;
        if (kind == X1_VIDEO) {
            if (!v->vstarted) {
                if (!key) continue;
                v->start_pts = n->f.pts_us;
                view_push(e, i, X1_VIDEO, n, X1_FLAG_START);
                v->vstarted = 1;
                view_audio_from_cache(e, i, p);
            } else view_push(e, i, X1_VIDEO, n, 0);
        } else if (v->audio && (!has_video(p) || v->vstarted)) {
            if (!v->astarted && has_video(p) && n->f.pts_us < v->start_pts - 40000) continue;
            view_push(e, i, X1_AUDIO, n, v->astarted ? 0 : X1_FLAG_START);
            v->astarted = 1;
        }
    }
}

// The selection's media bitrate: es is the frame's size as carried in the broadcast.
static void br_media(X1Engine *e, int kind, int64_t pts_us, int64_t es) {
    if (kind != X1_VIDEO && kind != X1_AUDIO) return;
    br_check(e);
    x1_media_add(&e->br.media[kind], pts_us, (double)es, now_ns());
}

static void emit_es(X1Engine *e, Program *p, int kind, int codec, int64_t pts_us, const uint8_t *data, int size, int key, int64_t es);

static void emit_us(X1Engine *e, Program *p, int kind, int codec, int64_t pts_us, const uint8_t *data, int size, int key) {
    emit_es(e, p, kind, codec, pts_us, data, size, key, size);
}

static void emit_es(X1Engine *e, Program *p, int kind, int codec, int64_t pts_us, const uint8_t *data, int size, int key, int64_t es) {
    if (size <= 0) return;
    e->media_ns = now_ns();
    if (e->sel_number != -1) e->media_seen = 1;
    int damaged = e->dmx.damaged_ns && e->media_ns - e->dmx.damaged_ns < 2000000000LL;
    X1Frame f = {pts_us, codec, (key ? X1_FLAG_KEY : 0) | (damaged ? X1_FLAG_DAMAGED : 0), size, 0};
    Node *n = node_new(&f, data);
    if (!n) return;
    if (kind == X1_VIDEO) {
        if (!p->vcache.count && !key) { free(n->data); free(n); return; }
        if (p->vcache.bytes > 2 * VIDEO_CACHE_LIMIT) list_clear(&p->vcache);   // No keyframes: reset.
        list_push(&p->vcache, n);
        if (key) trim_video(p);
    } else {
        list_push(&p->acache, n);
        if (n->f.pts_us > p->last_audio_us) p->last_audio_us = n->f.pts_us;
        while (p->acache.count > AUDIO_CACHE_FRAMES) { Node *o = list_pop(&p->acache); free(o->data); free(o); }
    }
    view_emit(e, p, kind, n, key);
    if (p != selected(e) || e->request.program.access_controlled) return;
    br_media(e, kind, n->f.pts_us, es);
    if (kind == X1_VIDEO) {
        if (!e->sel_vstarted) {
            if (!key) return;
            e->sel_start_pts = n->f.pts_us;
            out_push(e, X1_VIDEO, n, X1_FLAG_START);
            e->sel_vstarted = 1;
            start_audio_from_cache(e, p);
        } else out_push(e, X1_VIDEO, n, 0);
    } else if (!has_video(p) || e->sel_vstarted) {
        if (!e->sel_astarted && has_video(p) && n->f.pts_us < e->sel_start_pts - 40000) return;
        out_push(e, X1_AUDIO, n, e->sel_astarted ? 0 : X1_FLAG_START | (e->track_switch ? X1_FLAG_TRACK : 0));
        e->sel_astarted = 1;
        e->track_switch = 0;
    }
}

static void emit(X1Engine *e, Program *p, int kind, int codec, int64_t pts90, const uint8_t *data, int size, int key) {
    if (pts90 < 0) return;
    emit_us(e, p, kind, codec, unwrap(&p->last_pts, pts90) * 100 / 9, data, size, key);
}

// ------------------------------------------------------------ Objects ----

static uint32_t name_hash(const char *s) {
    uint32_t h = 2166136261u;
    for (; *s; s++) h = (h ^ (uint8_t)*s) * 16777619u;
    return h;
}

// 1 if this (name, crc) pair is new or changed since last seen.
static int changed(X1Engine *e, const char *name, uint32_t crc) {
    uint32_t key = name_hash(name);
    for (int i = 0; i < e->seen_count; i++)
        if (e->seen[i].key == key) {
            if (e->seen[i].crc == crc) return 0;
            e->seen[i].crc = crc;
            return 1;
        }
    int i = e->seen_count < SEEN_TABLES ? e->seen_count++ : e->seen_next++ % SEEN_TABLES;
    e->seen[i].key = key;
    e->seen[i].crc = crc;
    return 1;
}

static void object_push(X1Engine *e, int service, const char *name, const char *type, const uint8_t *data, int size) {
    if (size <= 0) return;
    Obj *o = calloc(1, sizeof *o);
    if (!o || !(o->data = malloc((size_t)size))) { free(o); return; }
    memcpy(o->data, data, (size_t)size);
    o->size = size;
    o->service = service;
    o->hz = e->cur_hz;
    snprintf(o->name, sizeof o->name, "%s", name);
    snprintf(o->type, sizeof o->type, "%s", type ? type : "");
    if (e->obj_tail) e->obj_tail->next = o; else e->obj_head = o;
    e->obj_tail = o;
    e->obj_bytes += (size_t)size;
    while (e->obj_bytes > OBJECT_QUEUE_BYTES && e->obj_head != o) {   // Nobody draining: drop the oldest.
        Obj *old = e->obj_head;
        e->obj_head = old->next;
        e->obj_bytes -= (size_t)old->size;
        free(old->data);
        free(old);
    }
}

static void objects_clear(X1Engine *e) {
    while (e->obj_head) { Obj *o = e->obj_head; e->obj_head = o->next; free(o->data); free(o); }
    e->obj_tail = NULL;
    e->obj_bytes = 0;
}

// ------------------------------------------------------------ Recorder ----

static void rec_push(Rec *r, int type, uint32_t toi, const uint8_t *data, int n) {
    if (n <= 0) return;
    if (r->q.bytes + (size_t)n > REC_QUEUE_LIMIT) { r->dropped++; return; }   // The app fell behind.
    X1Frame f = {(int64_t)toi, type, 0, n, 0, 0};
    Node *node = node_new(&f, data);
    if (!node) { r->dropped++; return; }
    list_push(&r->q, node);
    pthread_cond_signal(&r->wake);
}

static void rec_ts_flush(Rec *r) {
    if (r->ts_len) rec_push(r, 8, 0, r->ts, r->ts_len);
    r->ts_len = 0;
    r->ts_ns = now_ns();
}

static void rec_ts_put(Rec *r, const uint8_t *p) {
    memcpy(r->ts + r->ts_len, p, 188);
    r->ts_len += 188;
    if (r->ts_len == REC_TS_BATCH || now_ns() - r->ts_ns > 250000000LL) rec_ts_flush(r);
}

// A PAT naming only the recorded program, so players open it and not another subchannel.
static void rec_pat(X1Engine *e, Rec *r, int pmt_pid) {
    uint8_t p[188];
    memset(p, 0xff, sizeof p);
    p[0] = 0x47; p[1] = 0x40; p[2] = 0x00; p[3] = 0x10 | (r->pat_cc++ & 15);
    p[4] = 0;                                   // pointer field
    uint8_t *t = p + 5;
    int tsid = e->dmx.tsid > 0 ? e->dmx.tsid : 1;
    t[0] = 0x00; t[1] = 0xB0; t[2] = 13;        // section_length: 5 + 4 (program) + 4 (CRC)
    t[3] = (uint8_t)(tsid >> 8); t[4] = (uint8_t)tsid; t[5] = 0xC1; t[6] = 0; t[7] = 0;
    t[8] = (uint8_t)(r->number >> 8); t[9] = (uint8_t)r->number;
    t[10] = (uint8_t)(0xE0 | (pmt_pid >> 8)); t[11] = (uint8_t)pmt_pid;
    const uint32_t *tab = crc_table();
    uint32_t crc = 0xffffffff;
    for (int i = 0; i < 12; i++) crc = (crc << 8) ^ tab[(crc >> 24) ^ t[i]];
    t[12] = (uint8_t)(crc >> 24); t[13] = (uint8_t)(crc >> 16); t[14] = (uint8_t)(crc >> 8); t[15] = (uint8_t)crc;
    rec_ts_put(r, p);
}

// Learns the program's PIDs from a PMT that fits in one packet (as ATSC's do).
static void rec_pmt(Rec *r, const uint8_t *p) {
    if (!(p[1] & 0x40)) return;
    int at = 4;
    if (p[3] & 0x20) at += 1 + p[4];
    if (at >= 187) return;
    at += 1 + p[at];
    if (at + 12 > 188 || p[at] != 0x02) return;
    const uint8_t *t = p + at;
    int len = ((t[1] & 15) << 8) | t[2];
    if (at + 3 + len > 188 || len < 13) return;
    int n = 0, es[24];
    int pcr = ((t[8] & 31) << 8) | t[9];
    if (pcr != 0x1fff) es[n++] = pcr;
    int i = 12 + (((t[10] & 15) << 8) | t[11]), end = 3 + len - 4;
    while (i + 5 <= end && n < 24) {
        int pid = ((t[i + 1] & 31) << 8) | t[i + 2], info = ((t[i + 3] & 15) << 8) | t[i + 4];
        int dup = 0;
        for (int k = 0; k < n; k++) if (es[k] == pid) dup = 1;
        if (!dup) es[n++] = pid;
        i += 5 + info;
    }
    memcpy(r->es, es, sizeof(int) * (size_t)n);
    r->nes = n;
}

static void rec_ts(X1Engine *e, Rec *r, const uint8_t *p, int pid) {
    Program *pg = program_for(&e->dmx, r->number, 0);
    int pmt = pg ? pg->pmt_pid : 0;
    if (pid == 0) { if ((p[1] & 0x40) && pmt > 0) rec_pat(e, r, pmt); return; }
    if (pmt > 0 && pid == pmt) { rec_pmt(r, p); rec_ts_put(r, p); return; }
    for (int i = 0; i < r->nes; i++) if (r->es[i] == pid) { rec_ts_put(r, p); return; }
    if (r->ts_len && now_ns() - r->ts_ns > 250000000LL) rec_ts_flush(r);
}

static int rec_grow(uint8_t **buf, int *cap, int need) {
    if (need <= *cap) return 1;
    if (need > (16 << 20)) return 0;
    int c = need + (need >> 1) + 65536;
    uint8_t *b = realloc(*buf, (size_t)c);
    if (!b) return 0;
    *buf = b;
    *cap = c;
    return 1;
}

static void rec_seg_done(Rec *r, int kind) {
    RecSeg *g = &r->seg[kind];
    if (g->active && g->len > 8) rec_push(r, kind | (g->damaged ? 0x20 : 0), g->toi, g->buf, g->len);
    g->active = 0;
    g->done = 1;
    g->len = 0;
}

// Types in the queue: kind (0 video, 1 audio) | 0x10 init segment | 0x20 holes zero-filled; 8 = TS batch.
static void rec_raw(Rec *r, int kind, int init, uint32_t toi, uint32_t offset, int64_t length,
                    int close, const uint8_t *data, int size) {
    RecSeg *g = &r->seg[kind];
    if (init) {
        if (offset == 0) g->init_len = 0;
        if ((int)offset != g->init_len || !rec_grow(&g->init, &g->init_cap, g->init_len + size)) return;
        memcpy(g->init + g->init_len, data, (size_t)size);
        g->init_len += size;
        if ((length > 0 && g->init_len >= length) || close) {
            uint32_t crc = (uint32_t)crc32(0, g->init, (uInt)g->init_len);
            if (crc != g->init_crc) { g->init_crc = crc; rec_push(r, kind | 0x10, toi, g->init, g->init_len); }
            g->init_len = 0;
        }
        return;
    }
    if (toi != g->toi) {
        if (g->active) rec_seg_done(r, kind);   // the previous segment's tail never came
        g->toi = toi;
        g->done = 0;
        g->len = 0;
        g->damaged = 0;
        g->length = length;
        g->active = offset == 0;                 // joined mid-segment: wait for the next one
        if (!g->active) return;
    }
    if (!g->active || g->done) return;
    if (length > 0) g->length = length;
    int end = (int)offset + size;
    if (end <= g->len) return;                   // repeat
    if (!rec_grow(&g->buf, &g->cap, end)) { g->active = 0; return; }
    if ((int)offset > g->len) { memset(g->buf + g->len, 0, (size_t)((int)offset - g->len)); g->damaged = 1; }
    int skip = g->len > (int)offset ? g->len - (int)offset : 0;
    memcpy(g->buf + offset + skip, data + skip, (size_t)(size - skip));
    g->len = end;
    if ((g->length > 0 && g->len >= g->length) || close) rec_seg_done(r, kind);
}

static void a3_on_raw(void *ctx, int service, int kind, int init, uint32_t toi, uint32_t offset, int64_t length,
                      int close, const uint8_t *data, int size) {
    X1Engine *e = ctx;
    if (kind < 0 || kind > 1) return;
    for (int i = 0; i < X1_REC_TAPS; i++) {
        Rec *r = &e->rec[i];
        if (r->active && r->standard == X1_STD_ATSC3 && service == r->number)
            rec_raw(r, kind, init, toi, offset, length, close, data, size);
    }
}

static void rec_reset(Rec *r) {
    for (int k = 0; k < 2; k++) {
        free(r->seg[k].buf);
        free(r->seg[k].init);
        memset(&r->seg[k], 0, sizeof r->seg[k]);
    }
    r->ts_len = 0;
    r->nes = 0;
}

// --------------------------------------------------------- ATSC 3.0 ----

static Program *a3_program(X1Engine *e, int service) {
    Program *p = program_for(&e->dmx, service, 0);
    if (p) return p;
    if (!(p = program_for(&e->dmx, service, 1))) return NULL;
    int category = 0;
    a3_service(e->a3, service, &category);
    // Video is expected unless the service is audio-only (category 2): audio waits for it.
    p->vcodec = category == 2 ? 0 : X1_CODEC_HEVC;
    p->acodec = X1_CODEC_AC4;
    return p;
}

// es: the sample's size as carried, before framing added for decoders (for the bitrate meter).
static void a3_sample(X1Engine *e, int service, int kind, int codec, int64_t pts_us, const uint8_t *data, int size, int key, int64_t es) {
    Program *p = a3_program(e, service);
    if (!p) return;
    if (kind == X1_VIDEO) {
        p->vcodec = codec;
        static int v_logged = 0;
        if (v_logged < 8 && size >= 16) {
            v_logged++;
            LOG("A3 VIDEO svc=%d key=%d size=%d pts=%lld: %02x %02x %02x %02x %02x %02x %02x %02x | %02x %02x %02x %02x %02x %02x %02x %02x",
                service, key, size, (long long)pts_us,
                data[0],data[1],data[2],data[3],data[4],data[5],data[6],data[7],
                data[8],data[9],data[10],data[11],data[12],data[13],data[14],data[15]);
        }
    } else p->acodec = codec;
    emit_es(e, p, kind, codec, pts_us, data, size, key, es);
}


// A caption document of the selected service's chosen route. Under e->m (the reader feeds ROUTE).
static void a3_on_text(void *ctx, int service, int64_t pts_us, const uint8_t *data, int size) {
    X1Engine *e = ctx;
    if (!e->text_route || service != e->sel_number || e->cur_standard != X1_STD_ATSC3 || size <= 0) return;
    X1Frame f = {pts_us, X1_CODEC_IMSC, 0, size, 0};
    f.serial = e->serial;
    Node *n = node_new(&f, data);
    if (!n) return;
    list_push(&e->text_out, n);
    while (e->text_out.count > 32) { Node *o = list_pop(&e->text_out); free(o->data); free(o); }
    pthread_cond_signal(&e->wake_text);
}

static void a3_on_sample(void *ctx, int service, int kind, int codec, int64_t pts_us, const uint8_t *data, int size, int key) {
    X1Engine *e = ctx;
    a3_sample(e, service, kind, codec, pts_us, data, size, key, a3_sample_size(e->a3));
}

typedef struct {
    X1Engine *e;
    uint32_t serial;
    int service, kind, codec, count;
    const Mp4Frag *frag;
} Broadband;

static void broadband_sample(void *ctx, const uint8_t *data, int size, int64_t pts, int key) {
    Broadband *b = ctx;
    X1Engine *e = b->e;
    pthread_mutex_lock(&e->m);
    int flags = a3_service(e->a3, b->service, NULL);
    if (b->serial == e->serial && !e->request_pending && e->cur_standard == X1_STD_ATSC3 &&
        b->service == e->sel_number && (flags & A3_INTERNET_MEDIA) &&
        !(flags & (A3_PROTECTED | A3_BROADCAST_MEDIA))) {
        a3_sample(e, b->service, b->kind, b->codec, pts, data, size, key, b->frag->sample_size);
        b->count++;
    }
    pthread_mutex_unlock(&e->m);
}

int x1e_broadband(X1Engine *e, uint32_t serial, int service, int kind,
                   const uint8_t *init, int init_n, const uint8_t *segment, int n) {
    Mp4Track t;
    if (!mp4_init(&t, init, init_n) || t.scrambled || t.codec != (kind ? X1_CODEC_AC4 : X1_CODEC_HEVC)) return -1;
    Broadband b = {e, serial, service, kind, t.codec, 0, NULL};
    Mp4Frag f = {0};
    b.frag = &f;
    mp4_frag_feed(&f, &t, segment, n, broadband_sample, &b);
    mp4_frag_free(&f);
    return b.count;
}

static void a3_on_track(void *ctx, int service, int kind, int codec, int width, int height) {
    X1Engine *e = ctx;
    Program *p = a3_program(e, service);
    if (!p) return;
    if (kind == X1_VIDEO) p->vcodec = codec; else p->acodec = codec;
    LOG("service %d %s codec %d %dx%d", service, kind ? "audio" : "video", codec, width, height);
}

static void a3_on_object(void *ctx, int service, const char *name, const char *type, const uint8_t *data, int size) {
    object_push(ctx, service, name, type, data, size);
}

static void a3_on_udp(void *ctx, const uint8_t *ip, int size) {
    X1Engine *e = ctx;
    if (e->a3_slt_version != e->lls.slt_version) {
        e->a3_slt_version = e->lls.slt_version;
        a3_slt(e->a3, e->lls.slt);
    }
    br_check(e);
    x1_br_add(&e->br, X1_BR_ALL, (uint64_t)size);
    if (size >= 24 && ip[0] >> 4 == 4) {
        uint32_t dst = (uint32_t)ip[16] << 24 | ip[17] << 16 | ip[18] << 8 | ip[19];
        int ihl = (ip[0] & 15) * 4, port = size >= ihl + 4 ? (ip[ihl + 2] << 8) | ip[ihl + 3] : 0;
        static const int which[3] = {X1_BR_VIDEO, X1_BR_AUDIO, X1_BR_SIGNALING};
        for (int i = 0; i < 3; i++)
            if (e->br_port[i] && dst == e->br_ip[i] && port == e->br_port[i]) { x1_br_add(&e->br, which[i], (uint64_t)size); break; }
    }
    a3_udp(e->a3, ip, size);
}

static void a3_on_table(void *ctx, int id, int version, const char *body, int size) {
    X1Engine *e = ctx;
    // SLT, RRT, SystemTime, AEAT (alerts), OnscreenMessageNotification, and the
    // CertificationData table (6: the broadcaster's public signing certificates, which
    // identify the station). Not UserDefined (vendor data with credentials).
    if (id < 1 || id > 6) return;
    char name[32];
    snprintf(name, sizeof name, "lls/%d", id);
    if (changed(e, name, (uint32_t)crc32(0, (const Bytef *)body, (uInt)size)))
        object_push(e, 0, name, "application/xml", (const uint8_t *)body, size);
}

static void a3_hook(X1Engine *e) {
    e->lls.udp = a3_on_udp;
    e->lls.table = a3_on_table;
    e->lls.ctx = e;
    e->a3_slt_version = 0;
}

// ------------------------------------------------------- Elementary ----

static int video_key(int codec, const uint8_t *b, int n) { return x1c_video_key(codec, b, n); }

static const uint16_t ac3_words_48k[38] = {64,64,80,80,96,96,112,112,128,128,160,160,192,192,224,224,
    256,256,320,320,384,384,448,448,512,512,640,640,768,768,896,896,1024,1024,1152,1152,1280,1280};

// Returns frame bytes, samples and sample rate, or 0 if the header is not recognizable.
static int audio_frame(int codec, const uint8_t *b, int n, int *samples, int *rate, int *actual_codec) {
    *rate = 48000;
    *actual_codec = codec;
    switch (codec) {
    case X1_CODEC_AAC:
        if (n < 7 || b[0] != 0xff || (b[1] & 0xf6) != 0xf0) return 0;
        *samples = 1024 * ((b[6] & 3) + 1);
        if (!(*rate = x1c_aac_rates[(b[2] >> 2) & 15])) return 0;
        return ((b[3] & 3) << 11) | (b[4] << 3) | (b[5] >> 5);
    case X1_CODEC_MPA: return x1c_mpa_frame(b, n, samples, rate);
    case X1_CODEC_DTS: return x1c_dts_frame(b, n, samples, rate);
    case X1_CODEC_AC4: return x1c_ac4_frame(b, n, samples, rate);
    case X1_CODEC_AC3: case X1_CODEC_EAC3: break;
    default: return 0;
    }
    if (n < 6 || b[0] != 0x0b || b[1] != 0x77) return 0;
    int bsid = b[5] >> 3;
    if (bsid <= 10) {
        int fscod = b[4] >> 6, code = b[4] & 63;
        if (fscod != 0 || code >= 38) return 0;
        *samples = 1536;
        *actual_codec = X1_CODEC_AC3;
        return ac3_words_48k[code] * 2;
    }
    if (bsid <= 16) {
        int fscod = b[4] >> 6, blocks = fscod == 3 ? 6 : (int[]){1, 2, 3, 6}[(b[4] >> 4) & 3];
        *samples = 256 * blocks;
        *actual_codec = X1_CODEC_EAC3;
        return ((((b[2] & 7) << 8) | b[3]) + 1) * 2;
    }
    return 0;
}

// The sample rate an AudioSpecificConfig names (its core rate: AAC frames are 1024 of those).
static int asc_rate(const uint8_t *asc, int n) {
    X1Bits r = {asc, n, 0};
    x1c_aot(&r);
    int index = (int)x1c_bits(&r, 4);
    return index == 15 ? (int)x1c_bits(&r, 24) : x1c_aac_rates[index];
}

typedef struct { uint8_t *out; int len, cap; const X1Latm *st; } LatmUnit;
// The element's StreamMuxConfig (if it had one) is parsed by the time its frame comes out.
static void latm_frame(void *ctx, const uint8_t *frame, int n) {
    LatmUnit *u = ctx;
    if (u->len || !u->st->asc_len || 6 + u->st->asc_len + n > u->cap) return;   // one raw frame per element
    u->len = x1c_wrap(u->st->asc, u->st->asc_len, frame, n, u->out);
}

// AC-3 and E-AC-3 crc2 (CRC-16, x^16 + x^15 + x^2 + 1) covers the frame after the sync
// word, so it comes out 0 over an intact frame.
static int ac3_crc_ok(const uint8_t *b, int n) {
    static uint16_t table[256];
    if (!table[1]) {
        for (int i = 0; i < 256; i++) {
            uint16_t c = (uint16_t)(i << 8);
            for (int j = 0; j < 8; j++) c = c & 0x8000 ? (uint16_t)((c << 1) ^ 0x8005) : (uint16_t)(c << 1);
            table[i] = c;
        }
    }
    uint16_t crc = 0;
    for (int i = 2; i < n; i++) crc = (uint16_t)((crc << 8) ^ table[(crc >> 8) ^ b[i]]);
    return crc == 0;
}

// damaged: packets of this PES were lost. Its frames that still check out play; the rest
// are dropped, and so are frames after them until the next PES timestamp (their time is unknown).
static void audio_pes(X1Engine *e, Program *p, const uint8_t *data, int size, int64_t pts, int damaged) {
    AudioFramer *a = &p->framer;
    if (a->carry_len + size > (int)sizeof a->carry) { a->carry_len = 0; a->bad_from = -1; }   // Lost sync: restart.
    if (size > (int)sizeof a->carry) return;
    if (pts >= 0) { a->pending_pts = pts; a->pending_offset = a->carry_len; }
    if (damaged) {
        e->dmx.damaged_ns = now_ns();
        if (a->bad_from < 0) a->bad_from = a->carry_len;
        a->bad_to = a->carry_len + size;
    }
    memcpy(a->carry + a->carry_len, data, (size_t)size);
    a->carry_len += size;
    int at = 0;
    int latm = p->info.atype == 0x11, opus = p->acodec == X1_CODEC_OPUS;
    while (a->carry_len - at >= 4) {
        int samples = 0, rate = 48000, codec = p->acodec, payload = 0, payload_len = 0;
        int bytes = latm ? x1c_loas_frame(a->carry + at, a->carry_len - at)
                  : opus ? x1c_opus_ts(a->carry + at, a->carry_len - at, &payload, &payload_len)
                  : audio_frame(p->acodec, a->carry + at, a->carry_len - at, &samples, &rate, &codec);
        if (bytes <= 0) { at++; continue; }                 // Resynchronize.
        if (a->carry_len - at < bytes) break;
        int64_t frame_pts = a->running_pts;
        int pes_start = a->pending_pts >= 0 && at >= a->pending_offset;
        if (pes_start) { frame_pts = a->pending_pts; a->pending_pts = -1; }
        if (a->bad_from >= 0 && at < a->bad_to && at + bytes > a->bad_from
                && ((codec != X1_CODEC_AC3 && codec != X1_CODEC_EAC3) || !ac3_crc_ok(a->carry + at, bytes))) {
            // Damaged (only AC-3 has a check to trust here): drop it and look for the next sync word.
            e->dmx.damaged_audio_dropped++;
            a->running_pts = -1;
            at++;
            continue;
        }
        if (a->bad_from >= 0 && at < a->bad_to && at + bytes > a->bad_from) e->dmx.damaged_audio_kept++;
        if (latm || opus) {
            // Raw frames whose decoder needs a configuration: it goes in front (X1C_CONFIG_MAGIC).
            uint8_t unit[16384], cfg[64];
            int cfg_len = 0, len = 0;
            if (latm) {
                LatmUnit u = {unit, 0, (int)sizeof unit, &a->latm};
                x1c_latm(&a->latm, a->carry + at, bytes, latm_frame, &u);
                len = u.len;
                samples = 1024;
                rate = len > 0 ? asc_rate(a->latm.asc, a->latm.asc_len) : 0;
            } else {
                cfg_len = x1c_opus_head(p->opus_cc, cfg);
                samples = x1c_opus_samples(a->carry + at + payload, payload_len);
                if (samples && 6 + cfg_len + payload_len <= (int)sizeof unit)
                    len = x1c_wrap(cfg, cfg_len, a->carry + at + payload, payload_len, unit);
            }
            if (len > 0 && rate > 0 && frame_pts >= 0) {
                int64_t us = unwrap(&p->last_pts, frame_pts) * 100 / 9;
                emit_es(e, p, X1_AUDIO, codec, us, unit, len, 1, bytes);
                a->running_pts = frame_pts + (int64_t)samples * 90000 / rate;
            } else if (len <= 0) a->running_pts = -1;
            at += bytes;
            continue;
        }
        if (frame_pts >= 0) {
            emit(e, p, X1_AUDIO, codec, frame_pts, a->carry + at, bytes, 1);
            a->running_pts = frame_pts + (int64_t)samples * 90000 / rate;
        }
        at += bytes;
    }
    memmove(a->carry, a->carry + at, (size_t)(a->carry_len - at));
    a->carry_len -= at;
    a->pending_offset -= at;
    if (a->pending_offset < 0) a->pending_offset = 0;
    if (a->bad_from >= 0) {
        a->bad_from -= at;
        a->bad_to -= at;
        if (a->bad_from < 0) a->bad_from = 0;
        if (a->bad_to <= 0) a->bad_from = -1;
    }
}

static void pes_finish(X1Engine *e, int pid) {
    Pes *s = e->dmx.pes[pid];
    if (!s || !s->active) return;
    s->active = 0;
    // A damaged PES (lost or errored transport packets) still plays, like on a TV: the video
    // decoder conceals what is missing, and audio keeps the frames that check out.
    if (s->len < 9 || s->buf[0] || s->buf[1] || s->buf[2] != 1) return;
    int header = 9 + s->buf[8];
    if (header > s->len) return;
    int flags = s->buf[7];
    int64_t pts = -1;
    if (flags & 0x80) {
        const uint8_t *b = s->buf + 9;
        pts = ((int64_t)(b[0] & 0x0e) << 29) | (b[1] << 22) | ((b[2] & 0xfe) << 14) | (b[3] << 7) | (b[4] >> 1);
    }
    Program *p = &e->dmx.programs[e->dmx.prog[pid]];
    const uint8_t *payload = s->buf + header;
    int size = s->len - header;
    if (e->dmx.kind[pid] == PID_VIDEO) {
        if (s->bad) { e->dmx.damaged_video++; e->dmx.damaged_ns = now_ns(); }
        if (p->vcodec == X1_CODEC_AV1) {
            // AV1 in TS: start codes and emulation prevention out, OBU sizes in.
            uint8_t *obus = malloc((size_t)size + 1024);
            if (!obus) return;
            int n = x1c_av1_ts(payload, size, obus, size + 1024);
            if (n > 0 && pts >= 0)
                emit_es(e, p, X1_VIDEO, p->vcodec, unwrap(&p->last_pts, pts) * 100 / 9, obus, n, video_key(p->vcodec, obus, n), size);
            free(obus);
            return;
        }
        if (p->vcodec == X1_CODEC_MPEG4) {
            int cfg = x1c_mpeg4_config(payload, size);
            if (cfg > 0 && cfg <= (int)sizeof p->vcfg) { memcpy(p->vcfg, payload, (size_t)cfg); p->vcfg_len = cfg; }
            else if (!cfg && p->vcfg_len && video_key(p->vcodec, payload, size) && pts >= 0) {
                // An I-VOP without the headers: put the last ones in front so a decoder can start here.
                uint8_t *unit = malloc((size_t)(p->vcfg_len + size));
                if (!unit) return;
                memcpy(unit, p->vcfg, (size_t)p->vcfg_len);
                memcpy(unit + p->vcfg_len, payload, (size_t)size);
                emit_es(e, p, X1_VIDEO, p->vcodec, unwrap(&p->last_pts, pts) * 100 / 9, unit, p->vcfg_len + size, 1, size);
                free(unit);
                return;
            }
        }
        emit(e, p, X1_VIDEO, p->vcodec, pts, payload, size, video_key(p->vcodec, payload, size));
    } else audio_pes(e, p, payload, size, pts, s->bad);
}

static void pes_data(X1Engine *e, int pid, int start, const uint8_t *data, int size) {
    Demux *d = &e->dmx;
    if (!d->pes[pid] && !(d->pes[pid] = calloc(1, sizeof(Pes)))) return;
    Pes *s = d->pes[pid];
    if (start) {
        pes_finish(e, pid);
        s->len = 0;
        s->bad = 0;
        s->active = 1;
        s->expected = size >= 6 ? ((data[4] << 8) | data[5]) : 0;
        if (s->expected) s->expected += 6;
    } else if (!s->active) return;
    if (s->len + size > s->cap) {
        int cap = s->cap ? s->cap * 2 : 65536;
        while (cap < s->len + size) cap *= 2;
        if (cap > (8 << 20)) { s->active = 0; return; }
        uint8_t *b = realloc(s->buf, (size_t)cap);
        if (!b) { s->active = 0; return; }
        s->buf = b;
        s->cap = cap;
    }
    memcpy(s->buf + s->len, data, (size_t)size);
    s->len += size;
    if (s->expected && s->len >= s->expected) { s->len = s->expected; pes_finish(e, pid); }
}

// ------------------------------------------------------------ Tables ----

static void utf16_name(const uint8_t *b, int chars, char *out, int cap) {
    int o = 0;
    for (int i = 0; i < chars && o < cap - 1; i++) {
        unsigned c = (b[2 * i] << 8) | b[2 * i + 1];
        if (!c) break;
        out[o++] = c < 0x80 && c >= 0x20 ? (char)c : '?';
    }
    while (o > 0 && out[o - 1] == ' ') o--;
    out[o] = 0;
}

static void parse_pat(X1Engine *e, const uint8_t *s, int n) {
    Demux *d = &e->dmx;
    int tsid = (s[3] << 8) | s[4];
    if (e->hint.tsid >= 0 && tsid != e->hint.tsid) return;   // Residue from the previous mux.
    d->tsid = tsid;
    d->pat_seen = 1;
    for (int i = 8; i + 4 <= n - 4; i += 4) {
        int number = (s[i] << 8) | s[i + 1], pid = ((s[i + 2] & 31) << 8) | s[i + 3];
        if (!number) continue;
        Program *p = program_for(d, number, 1);
        if (!p) continue;
        d->pid_program[pid] = (uint16_t)number;
        if (p->pmt_pid != pid) {
            p->pmt_pid = pid;
            d->kind[pid] = PID_PMT;
            d->prog[pid] = (int8_t)(p - d->programs);
        }
    }
}

static void lang3(char *out, const uint8_t *b) {
    for (int k = 0; k < 3; k++) out[k] = (b[k] >= 'A' && b[k] <= 'Z') || (b[k] >= 'a' && b[k] <= 'z') ? (char)(b[k] | 0x20) : 0;
    out[3] = 0;
    if (!out[0] || !out[1] || !out[2]) out[0] = 0;
}

// Caption service descriptor (A/65 6.9.2): which services there are, in which language.
static void caption_services(Program *p, const uint8_t *v, int len) {
    if (len < 1) return;
    int count = v[0] & 31;
    p->caption_count = 0;
    for (int k = 0; k < count && 1 + 6 * k + 6 <= len && p->caption_count < MAX_CAPTION_SERVICES; k++) {
        const uint8_t *c = v + 1 + 6 * k;
        CaptionService *cs = &p->captions[p->caption_count++];
        lang3(cs->lang, c);
        cs->digital = c[3] >> 7;
        cs->number = cs->digital ? (c[3] & 63) : (c[3] & 1) + 1;   // 708 service, or 608 field 1/2
        cs->easy = c[4] >> 7;
        cs->wide = (c[4] >> 6) & 1;
    }
}

// A/52 bsmod (and E-AC-3 audio_service_type) to the kinds above: 2 is visually impaired, 3 hearing impaired.
static int bsmod_kind(int bsmod) { return bsmod == 2 ? 3 : bsmod == 3 ? 2 : bsmod; }

// What one audio ES says about itself: ISO 639, the ATSC AC-3 (0x81) and E-AC-3 (0xcc) descriptors.
static void audio_track(Track *t, const uint8_t *v, int len) {
    for (int i = 0; i + 2 <= len;) {
        int tag = v[i], l = v[i + 1];
        const uint8_t *b = v + i + 2;
        if (i + 2 + l > len) break;
        if (tag == 0x0a && l >= 4) {
            if (!t->lang[0]) lang3(t->lang, b);
            int type = b[3];
            if (!t->kind) t->kind = type == 1 ? 8 : type == 2 ? 2 : type == 3 ? 3 : 0;
        } else if (tag == 0x81 && l >= 3) {
            int bsmod = b[2] >> 5, ch = (b[2] >> 1) & 15;
            if (bsmod && !t->kind) t->kind = bsmod_kind(bsmod);
            t->layout = ch == 0 ? 3 : ch == 1 || ch == 8 ? 1 : ch == 2 || ch == 9 ? 2 : 4;
            // langcod (and langcod2 for 1+1), mainid or asvcflags, text, then the language flags.
            int at = 3 + 1 + (ch == 0) + 1;
            if (at < l) {
                at += 1 + (b[at] >> 1);
                if (at < l && (b[at] >> 7) && at + 4 <= l && !t->lang[0]) lang3(t->lang, b + at + 1);
            }
        } else if (tag == 0xcc && l >= 3) {
            int service = (b[1] >> 3) & 7, ch = b[1] & 7;
            if (service && !t->kind) t->kind = bsmod_kind(service);
            t->layout = ch == 0 ? 1 : ch == 1 ? 3 : ch <= 3 ? 2 : 4;
            int at = 3 + ((b[0] >> 5) & 1) + ((b[0] >> 4) & 1) + ((b[0] >> 2) & 1) + ((b[0] >> 1) & 1) + (b[0] & 1);
            if ((b[2] >> 7) && at + 3 <= l && !t->lang[0]) lang3(t->lang, b + at);
        }
        i += 2 + l;
    }
}

static void parse_pmt(X1Engine *e, Program *p, const uint8_t *s, int n) {
    Demux *d = &e->dmx;
    if (((s[3] << 8) | s[4]) != p->number) return;
    int info = ((s[10] & 15) << 8) | s[11], vpid = 0, vtype = 0, apid = 0, atype = 0;
    p->track_count = 0;
    int pcr = ((s[8] & 31) << 8) | s[9];
    if (pcr < 0x1fff) { d->pid_flags[pcr] |= 1; if (!d->pid_program[pcr]) d->pid_program[pcr] = (uint16_t)p->number; }
    for (int i = 12; i + 2 <= 12 + info && i + 2 <= n - 4;) {      // Program info loop
        int tag = s[i], len = s[i + 1];
        if (tag == 0x86 && i + 2 + len <= n - 4) caption_services(p, s + i + 2, len);
        i += 2 + len;
    }
    for (int i = 12 + info; i + 5 <= n - 4;) {
        int type = s[i], pid = ((s[i + 1] & 31) << 8) | s[i + 2], len = ((s[i + 3] & 15) << 8) | s[i + 4];
        int cc = -1, whole = i + 5 + len <= n - 4;
        d->pid_type[pid] = (uint8_t)type;
        d->pid_program[pid] = (uint16_t)p->number;
        if (whole) type = x1c_es_type(type, s + i + 5, len, &cc);
        if (!vpid && codec_for(type, 1)) {
            vpid = pid; vtype = type;
            for (int k = i + 5; whole && k + 2 <= i + 5 + len;) {   // Captions in the video's loop
                if (s[k] == 0x86 && k + 2 + s[k + 1] <= i + 5 + len) caption_services(p, s + k + 2, s[k + 1]);
                k += 2 + s[k + 1];
            }
        }
        if (codec_for(type, 0) && p->track_count < MAX_TRACKS) {
            Track *t = &p->tracks[p->track_count++];
            memset(t, 0, sizeof *t);
            t->pid = pid; t->type = type; t->codec = codec_for(type, 0); t->opus_cc = cc;
            if (whole) audio_track(t, s + i + 5, len);
        }
        i += 5 + len;
    }
    int picked = -1;
    for (int k = 0; k < p->track_count; k++) if (p->tracks[k].pid == p->audio_pick) picked = k;
    if (picked < 0) { p->audio_pick = 0; picked = p->track_count ? 0 : -1; }   // Chosen track gone: the first.
    if (picked >= 0) { apid = p->tracks[picked].pid; atype = p->tracks[picked].type; p->opus_cc = p->tracks[picked].opus_cc; }
    p->pmt_seen = 1;
    if (vpid != p->info.vpid || apid != p->info.apid) {
        if (p->info.vpid && d->kind[p->info.vpid] == PID_VIDEO) d->kind[p->info.vpid] = PID_NONE;
        if (p->info.apid && d->kind[p->info.apid] == PID_AUDIO) d->kind[p->info.apid] = PID_NONE;
        p->info.vpid = vpid; p->info.vtype = vtype; p->info.apid = apid; p->info.atype = atype;
        route_pids(d, p);
    }
}

static void parse_vct(X1Engine *e, const uint8_t *s, int n) {
    Demux *d = &e->dmx;
    int count = s[9], at = 10;
    for (int c = 0; c < count && at + 32 <= n - 4; c++) {
        const uint8_t *ch = s + at;
        int tsid = (ch[22] << 8) | ch[23], number = (ch[24] << 8) | ch[25];
        int dlen = ((ch[30] & 3) << 8) | ch[31];
        if ((d->tsid < 0 || tsid == d->tsid) && number && number != 0xffff) {
            Program *p = program_for(d, number, 1);
            if (p) {
                utf16_name(ch, 7, p->info.name, sizeof p->info.name);
                p->info.major = ((ch[14] & 15) << 6) | (ch[15] >> 2);
                p->info.minor = ((ch[15] & 3) << 8) | ch[16];
                p->info.access_controlled = (ch[26] >> 5) & 1;
                p->info.hidden = (ch[26] >> 4) & 1;
                p->info.service_type = ch[27] & 63;
                int source = (ch[28] << 8) | ch[29], known = 0;
                for (int k = 0; k < d->source_count; k++) known |= d->sources[k].source == source;
                if (!known && d->source_count < MAX_PROGRAMS) {
                    d->sources[d->source_count].source = source;
                    d->sources[d->source_count].major = p->info.major;
                    d->sources[d->source_count++].minor = p->info.minor;
                }
                for (int i = 32; i + 2 <= 32 + dlen && at + i + 2 <= n - 4;) {
                    int tag = ch[i], len = ch[i + 1];
                    if (tag == 0xa1 && !p->pmt_seen) {     // Service location: PIDs before the PMT.
                        int elements = ch[i + 4];
                        for (int k = 0; k < elements; k++) {
                            const uint8_t *el = ch + i + 5 + 6 * k;
                            int type = el[0], pid = ((el[1] & 31) << 8) | el[2];
                            if (!p->info.vpid && codec_for(type, 1)) { p->info.vpid = pid; p->info.vtype = type; }
                            if (!p->info.apid && codec_for(type, 0)) { p->info.apid = pid; p->info.atype = type; }
                        }
                        route_pids(d, p);
                    }
                    i += 2 + len;
                }
            }
        }
        at += 32 + dlen;
    }
    d->vct_seen = 1;
}

// ------------------------------------------------- PSIP guide (A/65) ----

typedef struct { char *b; int len, cap; } Json;

static void js(Json *j, const char *text) {
    int n = (int)strlen(text);
    if (j->len + n + 1 > j->cap) {
        int cap = j->cap ? j->cap : 4096;
        while (cap < j->len + n + 1) cap *= 2;
        char *b = realloc(j->b, (size_t)cap);
        if (!b) return;
        j->b = b;
        j->cap = cap;
    }
    memcpy(j->b + j->len, text, (size_t)n + 1);
    j->len += n;
}

static void jstr(Json *j, const char *text) {
    char c[8];
    js(j, "\"");
    for (const unsigned char *p = (const unsigned char *)text; *p; p++) {
        if (*p == '"' || *p == '\\') { c[0] = '\\'; c[1] = (char)*p; c[2] = 0; }
        else if (*p < 0x20) snprintf(c, sizeof c, "\\u%04x", *p);
        else { c[0] = (char)*p; c[1] = 0; }
        js(j, c);
    }
    js(j, "\"");
}

static void jint(Json *j, const char *key, long long v) {
    char t[64];
    snprintf(t, sizeof t, "\"%s\":%lld", key, v);
    js(j, t);
}

static int utf8_put(char *out, int at, int cap, unsigned cp) {
    if (cp < 0x80) { if (at + 1 < cap) out[at++] = (char)cp; }
    else if (cp < 0x800) { if (at + 2 < cap) { out[at++] = (char)(0xc0 | cp >> 6); out[at++] = (char)(0x80 | (cp & 63)); } }
    else if (at + 3 < cap) {
        out[at++] = (char)(0xe0 | cp >> 12);
        out[at++] = (char)(0x80 | ((cp >> 6) & 63));
        out[at++] = (char)(0x80 | (cp & 63));
    }
    return at;
}

// multiple_string_structure: the first (English if present) uncompressed string.
static void mss_text(const uint8_t *b, int n, char *out, int cap) {
    out[0] = 0;
    if (n < 1) return;
    int strings = b[0], at = 1, best = -1;
    for (int pass = 0; pass < 2 && best < 0; pass++) {
        at = 1;
        for (int i = 0; i < strings && at + 4 <= n; i++) {
            int english = !memcmp(b + at, "eng", 3);
            int segments = b[at + 3], start = at;
            at += 4;
            for (int k = 0; k < segments && at + 3 <= n; k++) at += 3 + b[at + 2];
            if (pass == 1 || english) { best = start; break; }
        }
    }
    if (best < 0) return;
    int segments = b[best + 3], o = 0;
    at = best + 4;
    for (int k = 0; k < segments && at + 3 <= n; k++) {
        int compression = b[at], mode = b[at + 1], len = b[at + 2];
        const uint8_t *t = b + at + 3;
        if (at + 3 + len > n) break;
        if (compression == 0 && mode == 0x3f) {
            for (int i = 0; i + 1 < len; i += 2) o = utf8_put(out, o, cap, (unsigned)(t[i] << 8 | t[i + 1]));
        } else if (compression == 0 && mode < 0x07) {
            for (int i = 0; i < len; i++) o = utf8_put(out, o, cap, (unsigned)(mode << 8 | t[i]));
        }
        at += 3 + len;
    }
    out[o < cap ? o : cap - 1] = 0;
    // Trim trailing spaces and NULs some encoders pad with.
    while (o > 0 && (out[o - 1] == ' ' || out[o - 1] == 0)) out[--o] = 0;
}

static int source_channel(Demux *d, int source, int *major, int *minor) {
    for (int i = 0; i < d->source_count; i++)
        if (d->sources[i].source == source) { *major = d->sources[i].major; *minor = d->sources[i].minor; return 1; }
    return 0;
}

static void parse_mgt(X1Engine *e, const uint8_t *s, int n) {
    Demux *d = &e->dmx;
    int count = (s[9] << 8) | s[10], at = 11;
    for (int i = 0; i < count && at + 11 <= n - 4; i++) {
        const uint8_t *t = s + at;
        int type = (t[0] << 8) | t[1], pid = ((t[2] & 31) << 8) | t[3];
        int dlen = ((t[9] & 15) << 8) | t[10];
        if (pid < 0x1fff && type >= 4) d->pid_table[pid] = (uint16_t)type;
        // EIT-0..7 (24 h) and their ETTs; the channel ETT.
        if (((type >= 0x100 && type <= 0x107) || (type >= 0x200 && type <= 0x207) || type == 0x0004)
            && pid > 0x20 && pid < 0x1fff && d->kind[pid] == PID_NONE) d->kind[pid] = PID_PSIP;
        at += 11 + dlen;
    }
}

static void parse_eit(X1Engine *e, const uint8_t *s, int n, int pid) {
    Demux *d = &e->dmx;
    int source = (s[3] << 8) | s[4], major, minor;
    if (!source_channel(d, source, &major, &minor)) return;     // Wait for the VCT.
    char name[96];
    snprintf(name, sizeof name, "psip/%d/eit/%d/%d/%d", d->tsid, source, pid, s[6]);
    if (!changed(e, name, (uint32_t)s[n - 4] << 24 | s[n - 3] << 16 | s[n - 2] << 8 | s[n - 1])) return;
    Json j = {0};
    js(&j, "{\"kind\":\"eit\",");
    jint(&j, "tsid", d->tsid); js(&j, ",");
    jint(&j, "source", source); js(&j, ",");
    jint(&j, "major", major); js(&j, ",");
    jint(&j, "minor", minor); js(&j, ",\"events\":[");
    int events = s[9], at = 10;
    for (int i = 0; i < events && at + 12 <= n - 4; i++) {
        const uint8_t *b = s + at;
        int id = ((b[0] & 0x3f) << 8) | b[1];
        uint32_t gps = (uint32_t)b[2] << 24 | b[3] << 16 | b[4] << 8 | b[5];
        int etm = (b[6] >> 4) & 3, length = ((b[6] & 15) << 16) | (b[7] << 8) | b[8], tlen = b[9];
        if (at + 10 + tlen + 2 > n - 4) break;
        char title[512];
        mss_text(b + 10, tlen, title, sizeof title);
        const uint8_t *desc = b + 10 + tlen;
        int dlen = ((desc[0] & 15) << 8) | desc[1];
        if (i) js(&j, ",");
        js(&j, "{");
        jint(&j, "id", id); js(&j, ",");
        jint(&j, "start", (long long)gps + 315964800LL - d->gps_utc_offset); js(&j, ",");
        jint(&j, "duration", length); js(&j, ",");
        jint(&j, "etm", etm != 0); js(&j, ",\"title\":");
        jstr(&j, title);
        int cc = 0;
        char genres[128] = "", rating[64] = "";
        for (int k = 2; k + 2 <= 2 + dlen && 10 + tlen + k + 2 <= n - 4 - at;) {
            int tag = desc[k], len = desc[k + 1];
            const uint8_t *v = desc + k + 2;
            if (tag == 0x86) cc = 1;                       // Caption service
            if (tag == 0xab && len >= 1) {                 // Genre: A/65 Table 6.20 codes
                int count = v[0] & 31, gl = 0;
                for (int g = 0; g < count && 1 + g < len; g++)
                    gl += snprintf(genres + gl, sizeof genres - (size_t)gl, "%s%d", g ? "," : "", v[1 + g]);
            }
            if (tag == 0x87 && len >= 2 && !rating[0]) {   // Content advisory: region 1 rating text
                int regions = v[0] & 63, r = 1;
                for (int g = 0; g < regions && r + 2 <= len; g++) {
                    int dims = v[r + 1], q = r + 2 + 2 * dims;
                    if (q >= len) break;
                    int rlen = v[q];
                    if (v[r] == 1 && q + 1 + rlen <= len) mss_text(v + q + 1, rlen, rating, sizeof rating);
                    r = q + 1 + rlen;
                }
            }
            k += 2 + len;
        }
        js(&j, ",\"cc\":"); js(&j, cc ? "true" : "false");
        js(&j, ",\"genre\":["); js(&j, genres); js(&j, "],\"rating\":"); jstr(&j, rating);
        js(&j, "}");
        at += 12 + tlen + dlen;
    }
    js(&j, "]}");
    if (j.b) object_push(e, 0, name, "application/x-psip-eit+json", (const uint8_t *)j.b, j.len);
    free(j.b);
}

static void parse_ett(X1Engine *e, const uint8_t *s, int n) {
    Demux *d = &e->dmx;
    if (n < 18) return;
    uint32_t etm = (uint32_t)s[9] << 24 | s[10] << 16 | s[11] << 8 | s[12];
    int source = (int)(etm >> 16), event = (int)((etm >> 2) & 0x3fff), major, minor;
    if (!source_channel(d, source, &major, &minor)) return;
    char name[96];
    snprintf(name, sizeof name, "psip/%d/ett/%u", d->tsid, etm);
    if (!changed(e, name, (uint32_t)s[n - 4] << 24 | s[n - 3] << 16 | s[n - 2] << 8 | s[n - 1])) return;
    static char text[4096];
    mss_text(s + 13, n - 4 - 13, text, sizeof text);
    Json j = {0};
    js(&j, "{\"kind\":\"ett\",");
    jint(&j, "tsid", d->tsid); js(&j, ",");
    jint(&j, "source", source); js(&j, ",");
    jint(&j, "major", major); js(&j, ",");
    jint(&j, "minor", minor); js(&j, ",");
    jint(&j, "event", (etm & 3) == 2 ? event : -1); js(&j, ",\"text\":");
    jstr(&j, text);
    js(&j, "}");
    if (j.b) object_push(e, 0, name, "application/x-psip-ett+json", (const uint8_t *)j.b, j.len);
    free(j.b);
}

static void section(X1Engine *e, int pid, const uint8_t *s, int n) {
    if (n < 12 || !crc_ok(s, n)) return;
    Demux *d = &e->dmx;
    int kind = d->kind[pid];
    if (kind == PID_PAT && s[0] == 0x00) parse_pat(e, s, n);
    else if (kind == PID_PMT && s[0] == 0x02) parse_pmt(e, &d->programs[d->prog[pid]], s, n);
    else if (kind == PID_PSIP && (s[0] == 0xc8 || s[0] == 0xc9)) parse_vct(e, s, n);
    else if (kind == PID_PSIP && s[0] == 0xc7 && pid == 0x1ffb) parse_mgt(e, s, n);
    else if (kind == PID_PSIP && s[0] == 0xcd && pid == 0x1ffb && n >= 14) e->dmx.gps_utc_offset = s[13];
    else if (kind == PID_PSIP && s[0] == 0xcb) parse_eit(e, s, n, pid);
    else if (kind == PID_PSIP && s[0] == 0xcc) parse_ett(e, s, n);
    if (kind == PID_PMT || kind == PID_PAT) {
        Program *p = selected(e);
        if (p && !e->sel_vstarted && !e->sel_astarted) start_selection(e);
    }
}

static void psi_data(X1Engine *e, int pid, int start, const uint8_t *data, int size) {
    Demux *d = &e->dmx;
    if (!d->sect[pid] && !(d->sect[pid] = calloc(1, sizeof(Section)))) return;
    Section *s = d->sect[pid];
    if (start) {
        int pointer = data[0];
        if (pointer + 1 > size) return;
        if (s->len && pointer) {   // Tail of the previous section.
            int take = pointer < (int)sizeof s->buf - s->len ? pointer : (int)sizeof s->buf - s->len;
            memcpy(s->buf + s->len, data + 1, (size_t)take);
            s->len += take;
            if (s->need && s->len >= s->need) section(e, pid, s->buf, s->need);
        }
        data += 1 + pointer;
        size -= 1 + pointer;
        s->len = s->need = 0;
        while (size >= 3 && data[0] != 0xff) {
            int need = 3 + (((data[1] & 15) << 8) | data[2]);
            if (need <= size) { section(e, pid, data, need); data += need; size -= need; continue; }
            if (need > (int)sizeof s->buf) return;
            memcpy(s->buf, data, (size_t)size);
            s->len = size;
            s->need = need;
            return;
        }
        return;
    }
    if (!s->need) return;
    int take = size < s->need - s->len ? size : s->need - s->len;
    memcpy(s->buf + s->len, data, (size_t)take);
    s->len += take;
    if (s->len >= s->need) { section(e, pid, s->buf, s->need); s->len = s->need = 0; }
}

static void ts_packet(X1Engine *e, const uint8_t *p) {
    Demux *d = &e->dmx;
    int pid = ((p[1] & 31) << 8) | p[2], kind = d->kind[pid];
    for (int i = 0; i < X1_REC_TAPS; i++)
        if (e->rec[i].active && e->rec[i].standard == X1_STD_ATSC1) rec_ts(e, &e->rec[i], p, pid);
    d->rate.packets++;
    d->ts_packets++;
    d->pid_packets[pid]++;
    if (p[3] & 0xc0) d->pid_flags[pid] |= 2;
    if (p[1] & 0x80) d->pid_flags[pid] |= 4;
    if (p[1] & 0x80) d->tei_packets++;
    br_check(e);
    x1_br_add(&e->br, X1_BR_ALL, 188);
    if (pid != 0x1fff) x1_br_add(&e->br, X1_BR_PAYLOAD, 188);
    if (pid == e->br_vpid) x1_br_add(&e->br, X1_BR_VIDEO, 188);
    else if (pid == e->br_apid) x1_br_add(&e->br, X1_BR_AUDIO, 188);
    else if (pid == 0 || pid == e->br_pmt || kind == PID_PSIP || pid == 0x1ffb) x1_br_add(&e->br, X1_BR_SIGNALING, 188);
    if ((p[3] & 0x20) && p[4] && (p[5] & 0x90)) {
        int64_t now = now_ns();
        x1_rate_pcr(&d->rate, pid, p, now);
        int64_t before = e->br.closed_ns;
        x1_br_pcr(&e->br, pid, p, now);
        if (e->br.closed_ns != before) br_flows(e);   // PIDs can change with a new PMT
    }
    // A packet the tuner couldn't correct (TEI) still carries mostly right data. Pictures and
    // sound get it, marked damaged, like a TV: the decoder conceals the errors and plays a run of
    // visible corruption. Thrown away, whole pieces of pictures were missing (picture starts too)
    // and the box's decoder dropped nearly all of them: a frozen screen at 13.9 dB (2026-12-30).
    // Tables are left out: sections can't be concealed, and their CRCs catch it anyway.
    if (kind == PID_NONE || ((p[1] & 0x80) && kind != PID_VIDEO && kind != PID_AUDIO)) return;
    if (p[1] & 0x80) {
        if (!d->pes[pid] && !(p[1] & 0x40)) return;   // Nothing to add to yet.
        if (d->pes[pid]) d->pes[pid]->bad = 1;
    }
    int afc = (p[3] >> 4) & 3, cc = p[3] & 15, start = p[1] & 0x40;
    if (!(afc & 1)) return;
    if (d->cc[pid] >= 0 && cc != ((d->cc[pid] + 1) & 15) && cc != d->cc[pid]) {
        d->continuity_errors++;
        if (d->pid_errors[pid] < 65535) d->pid_errors[pid]++;
        if (d->pes[pid]) d->pes[pid]->bad = 1;
    }
    if (cc == d->cc[pid] && d->cc[pid] >= 0) return;   // Duplicate packet.
    d->cc[pid] = (int8_t)cc;
    int at = 4;
    if (afc & 2) at += 1 + p[4];
    if (at >= 188) return;
    if (kind == PID_VIDEO || kind == PID_AUDIO) {
        pes_data(e, pid, start, p + at, 188 - at);
        if ((p[1] & 0x80) && d->pes[pid]) d->pes[pid]->bad = 1;
    }
    else psi_data(e, pid, start, p + at, 188 - at);
}

static void ts_feed(X1Engine *e, const uint8_t *b, int n) {
    Demux *d = &e->dmx;
    if (d->carry_len) {
        int need = 188 - d->carry_len;
        if (n < need) { memcpy(d->carry + d->carry_len, b, (size_t)n); d->carry_len += n; return; }
        memcpy(d->carry + d->carry_len, b, (size_t)need);
        if (d->carry[0] == 0x47) ts_packet(e, d->carry);
        b += need; n -= need; d->carry_len = 0;
    }
    int i = 0;
    while (i + 188 <= n) {
        if (b[i] != 0x47 || (i + 376 <= n && b[i + 188] != 0x47)) { i++; continue; }
        ts_packet(e, b + i);
        i += 188;
    }
    if (n - i > 0 && n - i < 188 && b[i] == 0x47) { memcpy(d->carry, b + i, (size_t)(n - i)); d->carry_len = n - i; }
}

// --------------------------------------------------------- USB reader ----

static uint32_t read_u32_auto(const uint8_t *p, int *big_endian) {
    uint32_t le = (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
    uint32_t be = ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | (uint32_t)p[3];
    if (le == 209 || le == 212) { *big_endian = 0; return le; }
    if (be == 209 || be == 212) { *big_endian = 1; return be; }
    return *big_endian ? be : le;
}

// Wraps raw ALP bytes into 188-byte Sony "ALP-div-TS" packets (0x47 sync) for lls_feed().
// pusi=1 ONLY at the very first byte of a new type-212 ALP block; 0 for continuation chunks.
static void feed_alp_as_ts(X1Engine *e, const uint8_t *alp, int len, int pusi) {
    uint8_t ts[188];
    int first = pusi;
    while (len > 0) {
        ts[0] = 0x47;
        ts[1] = first ? 0x40 : 0x00;
        ts[2] = 0x00;
        if (first) {
            ts[3] = 0x00; // pointer_field = 0
            int take = len < 184 ? len : 184;
            memcpy(ts + 4, alp, (size_t)take);
            if (take < 184) memset(ts + 4 + take, 0xff, (size_t)(184 - take));
            alp += take;
            len -= take;
            first = 0;
        } else {
            int take = len < 185 ? len : 185;
            memcpy(ts + 3, alp, (size_t)take);
            if (take < 185) memset(ts + 3 + take, 0xff, (size_t)(185 - take));
            alp += take;
            len -= take;
        }
        lls_feed(&e->lls, ts, 188);
    }
}


static void adth_a3_feed(X1Engine *e, const uint8_t *b, int n) {
    static uint32_t seen_types[16];
    static int seen_type_count = 0;
    int i = 0;
    while (i < n) {
        // 1. Drain valid payload bytes of the current SL3000 block
        if (e->adth_rem > 0) {
            int take = n - i < e->adth_rem ? n - i : e->adth_rem;
            if (e->adth_is_alp && take > 0) {
                lls_alp_feed(&e->lls, b + i, take); // continuation: pusi = 0
            }
            e->adth_rem -= take;
            i += take;
            continue;
        }
        // 1b. Discard trailing padding bytes
        if (e->adth_pad > 0) {
            int skip = n - i < e->adth_pad ? n - i : e->adth_pad;
            e->adth_pad -= skip;
            i += skip;
            continue;
        }
        // 2. Complete a partial 188-byte SL3000 header
        if (e->adth_hdr_len > 0) {
            int need = 188 - e->adth_hdr_len;
            int take = n - i < need ? n - i : need;
            memcpy(e->adth_hdr + e->adth_hdr_len, b + i, (size_t)take);
            e->adth_hdr_len += take;
            i += take;
            if (e->adth_hdr_len < 188) break;
            e->adth_hdr_len = 0;

            uint32_t plen = (uint32_t)e->adth_hdr[4] | ((uint32_t)e->adth_hdr[5] << 8)

            | ((uint32_t)e->adth_hdr[6] << 16) | ((uint32_t)e->adth_hdr[7] << 24);
            int pad = e->adth_hdr[11] & 0xff;
            uint32_t type = (uint32_t)e->adth_hdr[28] | ((uint32_t)e->adth_hdr[29] << 8)

            | ((uint32_t)e->adth_hdr[30] << 16) | ((uint32_t)e->adth_hdr[31] << 24);
            if (plen > (4u << 20)) continue;

            int known = 0;
            for (int k = 0; k < seen_type_count; k++) if (seen_types[k] == type) known = 1;
            if (!known && seen_type_count < 16) {
                seen_types[seen_type_count++] = type;
                LOG("ADTH A3 new block type=%u plen=%u pad=%d", type, plen, pad);
            }

            e->adth_rem = (int)plen; e->adth_pad = pad;
            e->adth_is_alp = (type != 209);
            if (e->adth_is_alp && e->adth_rem > 0 && i < n) {
                int take0 = n - i < e->adth_rem ? n - i : e->adth_rem;
                lls_alp_feed(&e->lls, b + i, take0); // start of block: pusi = 1
                e->adth_rem -= take0;
                i += take0;
            }
            continue;
        }

        // 3. Scan for ADTH's 4-byte sync magic: 0x57 0x13 0x68 0x24
        if (b[i] == 0x57 && i + 4 <= n && b[i + 1] == 0x13 && b[i + 2] == 0x68 && b[i + 3] == 0x24) {
            if (n - i < 188) {
                memcpy(e->adth_hdr, b + i, (size_t)(n - i));
                e->adth_hdr_len = n - i;
                break;
            }
            uint32_t plen = (uint32_t)b[i + 4] | ((uint32_t)b[i + 5] << 8)

            | ((uint32_t)b[i + 6] << 16) | ((uint32_t)b[i + 7] << 24);
            int pad = b[i + 11] & 0xff;
            uint32_t type = (uint32_t)b[i + 28] | ((uint32_t)b[i + 29] << 8)

            | ((uint32_t)b[i + 30] << 16) | ((uint32_t)b[i + 31] << 24);
            i += 188;
            if (plen > (4u << 20)) continue;

            int known = 0;
            for (int k = 0; k < seen_type_count; k++) if (seen_types[k] == type) known = 1;
            if (!known && seen_type_count < 16) {
                seen_types[seen_type_count++] = type;
                LOG("ADTH A3 new block type=%u plen=%u pad=%d", type, plen, pad);
            }

            e->adth_rem = (int)plen; e->adth_pad = pad;
            e->adth_is_alp = (type != 209);
            if (e->adth_is_alp && e->adth_rem > 0 && i < n) {
                int take0 = n - i < e->adth_rem ? n - i : e->adth_rem;
                lls_alp_feed(&e->lls, b + i, take0); // start of block: pusi = 1
                e->adth_rem -= take0;
                i += take0;
            }
        } else {
            i++;
        }
    }
}



static void *reader_main(void *arg) {
    X1Engine *e = arg;
    // Multiview runs up to 18 decoder threads; the tuner's FIFO overflows if this one waits.
    if (setpriority(PRIO_PROCESS, 0, -19) != 0) LOG("reader priority unchanged (%d)", errno);
    int64_t last_reap = now_ns(), worst_gap = 0, last_report = last_reap;
    uint64_t seen_video = 0, seen_kept = 0, seen_dropped = 0;
    struct usbdevfs_urb urb[URB_COUNT];
    uint8_t *buffer[URB_COUNT];
    int live[URB_COUNT] = {0};
    for (int i = 0; i < URB_COUNT; i++) buffer[i] = malloc(URB_BYTES);
    for (int i = 0; i < URB_COUNT; i++) {
        memset(&urb[i], 0, sizeof urb[i]);
        urb[i].type = USBDEVFS_URB_TYPE_BULK;
        urb[i].endpoint = TS_ENDPOINT;
        urb[i].buffer = buffer[i];
        urb[i].buffer_length = URB_BYTES;
        urb[i].usercontext = (void *)(long)i;
        live[i] = ioctl(e->fd, USBDEVFS_SUBMITURB, &urb[i]) == 0;
    }
    while (!e->stop) {
        struct pollfd p = {e->fd, POLLOUT | POLLWRNORM, 0};
        if (poll(&p, 1, 100) <= 0) continue;
        if (p.revents & (POLLERR | POLLHUP)) { LOG("tuner disconnected"); break; }
        struct usbdevfs_urb *done = NULL;
        if (ioctl(e->fd, USBDEVFS_REAPURBNDELAY, &done) < 0) continue;
        int i = (int)(long)done->usercontext;
        live[i] = 0;
        int len = done->actual_length;
        int64_t t = now_ns();
        if (t - last_reap > worst_gap) worst_gap = t - last_reap;
        last_reap = t;
        if (t - last_report > 10000000000LL) {
            if (worst_gap > 80000000LL) LOG("reader: longest gap %lld ms in 10 s", (long long)(worst_gap / 1000000));
            Demux *d = &e->dmx;
            uint64_t v = d->damaged_video, k = d->damaged_audio_kept, x = d->damaged_audio_dropped;
            if (v < seen_video || k < seen_kept || x < seen_dropped) seen_video = seen_kept = seen_dropped = 0;
            if (v != seen_video || k != seen_kept || x != seen_dropped)
                LOG("damaged in 10 s: %llu pictures played, audio frames %llu kept, %llu dropped",
                    (unsigned long long)(v - seen_video), (unsigned long long)(k - seen_kept), (unsigned long long)(x - seen_dropped));
                seen_video = v; seen_kept = k; seen_dropped = x;
            worst_gap = 0;
            last_report = t;
        }
        if (len > 0) {
            uint8_t *copy = malloc((size_t)len);
            if (copy) memcpy(copy, buffer[i], (size_t)len);
            if (!e->stop) live[i] = ioctl(e->fd, USBDEVFS_SUBMITURB, &urb[i]) == 0;
            if (copy) {
                pthread_mutex_lock(&e->m);
                if (e->dropping) {
                    e->br.open = 0;
                } else if (e->drop_urbs > 0) {
                    e->drop_urbs--;
                    e->br.open = 0;
                } else {
                    e->bytes += (uint64_t)len;
                    if (e->cur_standard == X1_STD_ATSC1) ts_feed(e, copy, len);
                    else if (e->cur_standard == X1_STD_ATSC3) {
                        adth_a3_feed(e, copy, len);
                        br_check(e);
                        int64_t before = e->br.closed_ns;
                        x1_br_transfer(&e->br, t);
                        if (e->br.closed_ns != before) br_flows(e);
                    }
                }
                pthread_mutex_unlock(&e->m);
                free(copy);
            }
        } else if (!e->stop) {
            live[i] = ioctl(e->fd, USBDEVFS_SUBMITURB, &urb[i]) == 0;
        }
        if (!e->stop) live[i] = ioctl(e->fd, USBDEVFS_SUBMITURB, &urb[i]) == 0;
    }
    for (int i = 0; i < URB_COUNT; i++) if (live[i]) ioctl(e->fd, USBDEVFS_DISCARDURB, &urb[i]);
    for (int i = 0; i < URB_COUNT; i++) {
        if (!live[i]) continue;
        struct usbdevfs_urb *done;
        if (ioctl(e->fd, USBDEVFS_REAPURB, &done) == 0) live[(long)done->usercontext] = 0;
    }
    for (int i = 0; i < URB_COUNT; i++) free(buffer[i]);
    return NULL;
}

// ----------------------------------------------------------- Control ----

static void clear_output(X1Engine *e) {
    list_clear(&e->out[0]);
    list_clear(&e->out[1]);
    e->sel_vstarted = e->sel_astarted = 0;
    e->ms_video = e->ms_audio = 0;
}

// Retune the demodulator. Caller holds neither lock.
static int retune(X1Engine *e, const X1Tune *t) {
    pthread_mutex_lock(&e->m);
    e->dropping = 1;
    e->tuned = 0;
    e->cur_standard = X1_STD_NONE;
    e->signal_locked = e->signal_snr_valid = e->signal_rssi_valid = e->signal_sq_valid = 0;
    demux_reset(&e->dmx);
    for (int i = 1; i <= X1_MAX_VIEWS; i++) view_clear(e, i);
    lls_reset(&e->lls);
    a3_reset(e->a3, t->standard == X1_STD_ATSC3 ? t->hz : 0);
    a3_focus(e->a3, e->sel_number > 0 ? e->sel_number : 0);
    a3_hook(e);
    pthread_mutex_unlock(&e->m);

    pthread_mutex_lock(&e->ctl);
    int n = t->standard == X1_STD_ATSC3 ? t->plp_count : 0;
    int r = bdc_mate_tune(e->mate, t->hz, t->standard, n ? t->plps : NULL, n);
    pthread_mutex_unlock(&e->ctl);

    pthread_mutex_lock(&e->m);
    e->dropping = 0;
    e->drop_urbs = 1;
    if (!r) {
        e->cur_hz = t->hz;
        e->cur_standard = t->standard;
        e->tuned = 1;
        e->hint = *t;
        if (t->standard == X1_STD_ATSC1 && t->program.number > 0) {
            Program *p = program_for(&e->dmx, t->program.number, 1);
            if (p) { p->info = t->program; route_pids(&e->dmx, p); }
        }
        for (int i = 1; t->standard == X1_STD_ATSC1 && i <= X1_MAX_VIEWS; i++) {
            View *v = &e->views[i];
            if (v->number <= 0 || v->hint.vpid <= 0 || program_for(&e->dmx, v->number, 0)) continue;
            Program *p = program_for(&e->dmx, v->number, 1);
            if (p) { p->info = v->hint; route_pids(&e->dmx, p); }
        }
    }
    pthread_mutex_unlock(&e->m);
    return r;
}

// Signal loss on the channel being watched: the demodulator usually relocks by itself, but
// after a long or deep fade it may not. With no audio or video for a while, tune the same
// channel again, and keep trying for as long as it takes. Output state (serial, started
// flags) is kept, so the player resumes on the next keyframe without a channel change.
#define WATCHDOG_QUIET_NS 12000000000LL

static void watchdog(X1Engine *e) {
    // Not e->tuned: a retune that failed (no signal at all) leaves it 0, and must be retried.
    if (!e->media_seen || e->sel_number == -1 || e->request_pending || !e->hint.hz) return;
    int64_t t = now_ns(), quiet = t - e->media_ns;
    int64_t every = e->cur_standard == X1_STD_ATSC3 ? 12000000000LL : 6000000000LL;   // Let it acquire.
    if (quiet < WATCHDOG_QUIET_NS || t - e->watchdog_ns < every) return;
    e->watchdog_ns = t;
    X1Tune again = e->hint;
    LOG("no audio or video for %lld s: retuning %d Hz (same channel)", (long long)(quiet / 1000000000LL), again.hz);
    pthread_mutex_unlock(&e->m);
    int r = retune(e, &again);
    pthread_mutex_lock(&e->m);
    if (r) LOG("retune %d Hz failed (%d)", again.hz, r);
}

static void *control_main(void *arg) {
    X1Engine *e = arg;
    pthread_mutex_lock(&e->m);
    while (!e->stop) {
        if (!e->request_pending) {
            // Always a timed wait: nothing signals when media first arrives (media_seen), so an
            // untimed wait here would leave the watchdog asleep for the whole channel.
            struct timespec until;
            clock_gettime(CLOCK_REALTIME, &until);
            until.tv_sec += 1;
            pthread_cond_timedwait(&e->wake_control, &e->m, &until);
            if (!e->stop) watchdog(e);
            continue;
        }
        X1Tune t = e->request;
        int64_t started = e->request_ns;
        e->request_pending = 0;
        int same = e->tuned && t.hz == e->cur_hz && t.standard == e->cur_standard;
        if (same) {
            clear_output(e);
            e->sel_number = t.program.number;
            if (e->a3) a3_focus(e->a3, e->sel_number > 0 ? e->sel_number : 0);
            e->hint = t;
            e->same_multiplex = 1;
            e->ms_tuned = (int)((now_ns() - started) / 1000000);
            if (t.standard == X1_STD_ATSC3 && (a3_service(e->a3, e->sel_number, NULL)
                & (A3_BROADCAST_MEDIA | A3_INTERNET_MEDIA)) == A3_INTERNET_MEDIA) {
                Program *p = selected(e);
            if (p) { list_clear(&p->vcache); list_clear(&p->acache); p->last_audio_us = 0; }
                } else if (!t.program.access_controlled) start_selection(e);
                continue;
        }
        clear_output(e);
        e->sel_number = t.program.number;
        if (e->a3) a3_focus(e->a3, e->sel_number > 0 ? e->sel_number : 0);
        e->same_multiplex = 0;
        pthread_mutex_unlock(&e->m);
        int r = retune(e, &t);
        pthread_mutex_lock(&e->m);
        if (r) LOG("tune %d Hz failed (%d)", t.hz, r);
        if (!e->request_pending) e->ms_tuned = (int)((now_ns() - started) / 1000000);
    }
    pthread_mutex_unlock(&e->m);
    return NULL;
}

// ------------------------------------------------------------ Public ----

X1Engine *x1e_open(int fd, char *error, int cap) {
    X1Engine *e = calloc(1, sizeof *e);
    if (!e) return NULL;
    e->fd = fd;
    demux_reset(&e->dmx);
    lls_reset(&e->lls);
    A3Callbacks cb = {e, a3_on_sample, a3_on_track, a3_on_object, a3_on_raw, a3_on_text};
    if (!(e->a3 = a3_new(&cb))) { free(e); return NULL; }
    a3_hook(e);
    e->hint.tsid = -1;
    if (!(e->mate = bdc_mate_open_fd(fd, NULL, error, cap))) { a3_free(e->a3); free(e); return NULL; }
    pthread_mutex_init(&e->ctl, NULL);
    pthread_mutex_init(&e->m, NULL);
    pthread_cond_init(&e->wake_control, NULL);
    for (int i = 0; i < X1_OUTPUTS; i++) pthread_cond_init(&e->wake_out[i], NULL);
    pthread_cond_init(&e->wake_text, NULL);
    for (int i = 0; i < X1_REC_TAPS; i++) pthread_cond_init(&e->rec[i].wake, NULL);
    pthread_create(&e->reader, NULL, reader_main, e);
    pthread_create(&e->control, NULL, control_main, e);
    return e;
}

void x1e_close(X1Engine *e) {
    if (!e) return;
    pthread_mutex_lock(&e->m);
    e->stop = 1;
    pthread_cond_broadcast(&e->wake_control);
    for (int i = 0; i < X1_OUTPUTS; i++) pthread_cond_broadcast(&e->wake_out[i]);
    pthread_cond_broadcast(&e->wake_text);
    for (int i = 0; i < X1_REC_TAPS; i++) pthread_cond_broadcast(&e->rec[i].wake);
    pthread_mutex_unlock(&e->m);
    pthread_join(e->control, NULL);
    pthread_join(e->reader, NULL);
    bdc_mate_close(e->mate);
    demux_reset(&e->dmx);
    lls_reset(&e->lls);
    a3_free(e->a3);
    objects_clear(e);
    for (int i = 0; i < X1_OUTPUTS; i++) list_clear(&e->out[i]);
    list_clear(&e->text_out);
    for (int i = 0; i < X1_REC_TAPS; i++) { rec_reset(&e->rec[i]); list_clear(&e->rec[i].q); }
    free(e);
}

// The ATSC 3.0 services any tap records: ROUTE hands their raw objects to a3_on_raw.
static void rec_services(X1Engine *e) {
    int ids[X1_REC_TAPS], n = 0;
    for (int i = 0; i < X1_REC_TAPS; i++)
        if (e->rec[i].active && e->rec[i].standard == X1_STD_ATSC3) ids[n++] = e->rec[i].number;
    a3_record_services(e->a3, ids, n);
}

int x1e_record_tap(X1Engine *e, int tap, int standard, int number) {
    if (tap < 0 || tap >= X1_REC_TAPS) return 0;
    pthread_mutex_lock(&e->m);
    Rec *r = &e->rec[tap];
    if (r->active && r->standard == X1_STD_ATSC1) rec_ts_flush(r);
    if (r->active && r->standard == X1_STD_ATSC3) for (int k = 0; k < 2; k++) if (r->seg[k].active) rec_seg_done(r, k);
    rec_reset(r);
    r->active = 0;
    if (standard == X1_STD_ATSC1 || standard == X1_STD_ATSC3) {
        list_clear(&r->q);
        r->dropped = 0;
        r->standard = standard;
        r->number = number;
        r->ts_ns = now_ns();
        r->active = 1;
        LOG("tap %d: %s program %d", tap, standard == X1_STD_ATSC3 ? "ATSC 3.0" : "ATSC 1.0", number);
    }
    rec_services(e);
    pthread_cond_broadcast(&r->wake);
    pthread_mutex_unlock(&e->m);
    return 1;
}

int x1e_record(X1Engine *e, int standard, int number) { return x1e_record_tap(e, 0, standard, number); }

int x1e_record_tap_read(X1Engine *e, int tap, uint8_t *data, int cap, int *type, uint32_t *toi, uint64_t *dropped, int timeout_ms) {
    if (tap < 0 || tap >= X1_REC_TAPS) return 0;
    struct timespec until;
    clock_gettime(CLOCK_REALTIME, &until);
    until.tv_sec += timeout_ms / 1000;
    until.tv_nsec += (long)(timeout_ms % 1000) * 1000000;
    if (until.tv_nsec >= 1000000000) { until.tv_sec++; until.tv_nsec -= 1000000000; }
    pthread_mutex_lock(&e->m);
    Rec *r = &e->rec[tap];
    while (!e->stop && !r->q.head && r->active && timeout_ms > 0)
        if (pthread_cond_timedwait(&r->wake, &e->m, &until) == ETIMEDOUT) break;
    Node *n = r->q.head;
    int out = 0;
    *dropped = r->dropped;
    if (n) {
        *type = n->f.codec;
        *toi = (uint32_t)n->f.pts_us;
        if (n->f.size > cap) out = -n->f.size;
        else {
            list_pop(&r->q);
            memcpy(data, n->data, (size_t)n->f.size);
            out = n->f.size;
            free(n->data);
            free(n);
        }
    }
    pthread_mutex_unlock(&e->m);
    return out;
}

int x1e_record_read(X1Engine *e, uint8_t *data, int cap, int *type, uint32_t *toi, uint64_t *dropped, int timeout_ms) {
    return x1e_record_tap_read(e, 0, data, cap, type, toi, dropped, timeout_ms);
}

uint32_t x1e_select(X1Engine *e, const X1Tune *t) {
    pthread_mutex_lock(&e->m);
    e->request = *t;
    e->request_pending = 1;
    e->request_ns = e->select_ns = now_ns();
    uint32_t serial = ++e->serial;
    e->ms_tuned = e->ms_video = e->ms_audio = 0;
    e->media_seen = 0;
    e->watchdog_ns = 0;
    clear_output(e);
    if (e->text_route && e->a3) a3_text(e->a3, e->sel_number, 0);   // the app asks again per channel
    e->text_route = 0;
    list_clear(&e->text_out);
    pthread_cond_signal(&e->wake_control);
    pthread_cond_broadcast(&e->wake_out[0]);
    pthread_cond_broadcast(&e->wake_out[1]);
    pthread_mutex_unlock(&e->m);
    return serial;
}

void x1e_stop(X1Engine *e) {
    pthread_mutex_lock(&e->m);
    e->serial++;
    clear_output(e);
    e->sel_number = -1;    // Matches nothing: output stays empty.
    e->media_seen = 0;
    pthread_mutex_unlock(&e->m);
}

uint32_t x1e_view(X1Engine *e, int index, const X1Program *program, int audio) {
    if (index < 1 || index > X1_MAX_VIEWS) return 0;
    int number = program ? program->number : 0;
    pthread_mutex_lock(&e->m);
    View *v = &e->views[index];
    audio = number > 0 && audio;
    if (number > 0 && number == v->number) {
        if (audio != v->audio) {          // Sound moves between screens: video keeps running.
            v->audio = audio;
            v->astarted = 0;
            list_clear(&e->out[2 * index + X1_AUDIO]);
            Program *p = program_for(&e->dmx, number, 0);
            if (p && audio) view_audio_from_cache(e, index, p);
        }
    } else {
        view_clear(e, index);
        v->number = number;
        v->audio = audio;
        v->serial = ++e->view_serial;
        memset(&v->hint, 0, sizeof v->hint);
        if (number > 0) {
            v->hint = *program;
            if (e->tuned && e->cur_standard == X1_STD_ATSC1 && program->vpid > 0
                    && !program_for(&e->dmx, number, 0)) {
                Program *p = program_for(&e->dmx, number, 1);
                if (p) { p->info = *program; route_pids(&e->dmx, p); }
            }
            view_start(e, index);
        }
    }
    uint32_t serial = v->serial;
    pthread_cond_broadcast(&e->wake_out[2 * index + X1_VIDEO]);
    pthread_cond_broadcast(&e->wake_out[2 * index + X1_AUDIO]);
    pthread_mutex_unlock(&e->m);
    return serial;
}

int x1e_read(X1Engine *e, int kind, uint8_t *data, int cap, X1Frame *f, int timeout_ms) {
    if (kind < 0 || kind >= X1_OUTPUTS) return 0;
    struct timespec until;
    clock_gettime(CLOCK_REALTIME, &until);
    until.tv_sec += timeout_ms / 1000;
    until.tv_nsec += (long)(timeout_ms % 1000) * 1000000;
    if (until.tv_nsec >= 1000000000) { until.tv_sec++; until.tv_nsec -= 1000000000; }
    pthread_mutex_lock(&e->m);
    while (!e->stop && !e->out[kind].head)
        if (pthread_cond_timedwait(&e->wake_out[kind], &e->m, &until) == ETIMEDOUT) break;
    Node *n = e->out[kind].head;
    int r = 0;
    if (n) {
        *f = n->f;
        if (n->f.size > cap) r = -1;
        else {
            list_pop(&e->out[kind]);
            Node *last = e->out[kind].tail;
            f->backlog_us = last && last->f.serial == f->serial ? last->f.pts_us - f->pts_us : 0;
            memcpy(data, n->data, (size_t)n->f.size);
            r = n->f.size;
            free(n->data);
            free(n);
        }
    }
    pthread_mutex_unlock(&e->m);
    return r;
}

void x1e_mark_presented(X1Engine *e, uint32_t serial, int kind) {
    pthread_mutex_lock(&e->m);
    if (serial == e->serial) {
        int ms = (int)((now_ns() - e->select_ns) / 1000000);
        if (kind == X1_VIDEO && !e->ms_video) e->ms_video = ms;
        if (kind == X1_AUDIO && !e->ms_audio) e->ms_audio = ms;
    }
    pthread_mutex_unlock(&e->m);
}

int x1e_status(X1Engine *e, X1Status *s, int read_signal) {
    return x1e_monitor(e, s, read_signal, NULL);
}

int x1e_monitor(X1Engine *e, X1Status *s, int read_signal, X1Monitor *monitor) {
    memset(s, 0, sizeof *s);
    if (monitor) memset(monitor, 0, sizeof *monitor);
    if (read_signal && pthread_mutex_trylock(&e->ctl) == 0) {
        BDCMateStatus b = {0};
        int ok = bdc_mate_status(e->mate, &b) == 0;
        if (monitor && ok && b.standard == X1_STD_ATSC3)
            monitor->signaling = !bdc_mate_signaling(e->mate, &monitor->l1, monitor->detail, sizeof monitor->detail);
        pthread_mutex_lock(&e->m);
        if (e->tuned && !e->request_pending && e->cur_standard == b.standard) {
            e->signal_locked = ok && b.locked;
            e->signal_snr_valid = ok && b.snr_valid;
            e->signal_rssi_valid = ok && b.rssi_valid;
            e->signal_snr = b.snr_db;
            e->signal_rssi = b.rssi_dbm;
            if (!(ok && b.locked)) e->signal_sq_valid = 0;
            else if (b.standard == X1_STD_ATSC3) {
                e->signal_sq_valid = b.per_valid;
                e->signal_sq = 100.0 * (1.0 - b.per);
            } else {
                uint64_t n = e->dmx.ts_packets, t = e->dmx.tei_packets;
                if (n < e->sq_packets || t < e->sq_tei) { e->sq_packets = n; e->sq_tei = t; }
                uint64_t dn = n - e->sq_packets, dt = t - e->sq_tei;
                if (dn >= 2000) {   // About 0.1 s of 19.39 Mb/s
                    e->signal_sq_valid = 1;
                    e->signal_sq = 100.0 * (1.0 - (double)dt / (double)dn);
                    e->sq_packets = n;
                    e->sq_tei = t;
                }
            }
            if (monitor) { monitor->valid = ok; monitor->status = b; }
        }
        pthread_mutex_unlock(&e->ctl);
    } else pthread_mutex_lock(&e->m);
    s->serial = e->serial;
    s->standard = e->cur_standard;
    s->locked = e->signal_locked;
    s->snr_valid = e->signal_snr_valid;
    s->rssi_valid = e->signal_rssi_valid;
    s->snr_db = e->signal_snr;
    s->rssi_dbm = e->signal_rssi;
    s->sq_valid = e->signal_sq_valid && e->signal_locked;
    s->sq = e->signal_sq;
    s->tsid = e->dmx.tsid;
    s->program_count = e->dmx.program_count;
    s->ms_to_tuned = e->ms_tuned;
    s->ms_to_first_video = e->ms_video;
    s->ms_to_first_audio = e->ms_audio;
    s->same_multiplex = e->same_multiplex;
    s->bytes = e->bytes;
    s->sample_ns = now_ns();
    if (e->tuned && !e->request_pending) {
        if (e->cur_standard == X1_STD_ATSC1)
            s->ts_bps = x1_rate_bps(&e->dmx.rate, s->sample_ns);
        if (e->cur_standard == X1_STD_ATSC3)
            a3_endpoints(e->a3, e->sel_number, s->ips, s->ports);
    }
    s->continuity_errors = e->dmx.continuity_errors;
    if (e->tuned && !e->request_pending && e->br.generation == e->serial && x1_br_fresh(&e->br, s->sample_ns)) {
        for (int i = 0; i < X1_BR_COUNT; i++) s->rate_bps[i] = e->br.bps[i];
        s->rate_seconds = e->br.seconds;
        s->rate_clock = e->br.clock;
    }
    for (int k = 0; k < 2; k++)
        s->media_bps[k] = e->tuned && !e->request_pending && e->br.generation == e->serial
                && e->br.media[k].closed_ns && s->sample_ns - e->br.media[k].closed_ns < 3000000000LL
                ? e->br.media[k].bps : -1;
    pthread_mutex_unlock(&e->m);
    return 0;
}

int x1e_next_object(X1Engine *e, int *service, int *hz, char *name, int name_cap, char *type, int type_cap, uint8_t **data) {
    pthread_mutex_lock(&e->m);
    Obj *o = e->obj_head;
    if (o) {
        e->obj_head = o->next;
        if (!e->obj_head) e->obj_tail = NULL;
        e->obj_bytes -= (size_t)o->size;
    }
    pthread_mutex_unlock(&e->m);
    if (!o) return 0;
    *service = o->service;
    if (hz) *hz = o->hz;
    snprintf(name, (size_t)name_cap, "%s", o->name);
    snprintf(type, (size_t)type_cap, "%s", o->type);
    *data = o->data;
    int size = o->size;
    free(o);
    return size;
}

int x1e_service_flags(X1Engine *e, int service) {
    pthread_mutex_lock(&e->m);
    int f = a3_service(e->a3, service, NULL);
    pthread_mutex_unlock(&e->m);
    return f;
}

// Lines, one per track or service:
//   A <pid> <codec> <kind> <layout> <lang or -> <1 if playing>
//   C <number> <1 = CEA-708 service, 0 = CEA-608 field> <lang or -> <easy reader> <wide>
// The ATSC 1.0 multiplex view, one line per PID seen since the tune (counts only grow):
//   T <tsid> <packets> <continuity errors> <programs>
//   P <pid> <packets> <cc errors> <kind> <program> <stream_type> <table_type> <flags>
int x1e_pids(X1Engine *e, char *out, int cap) {
    int n = 0;
    out[0] = 0;
    pthread_mutex_lock(&e->m);
    if (e->cur_standard == X1_STD_ATSC1) {
        Demux *d = &e->dmx;
        n += snprintf(out + n, (size_t)(cap - n), "T %d %llu %llu %d\n", d->tsid, (unsigned long long)d->ts_packets,
                      (unsigned long long)d->continuity_errors, d->program_count);
        for (int pid = 0; pid < 8192 && n < cap - 96; pid++) {
            if (!d->pid_packets[pid]) continue;
            n += snprintf(out + n, (size_t)(cap - n), "P %d %u %u %d %d %d %d %d\n", pid, d->pid_packets[pid],
                          d->pid_errors[pid], d->kind[pid], d->pid_program[pid], d->pid_type[pid], d->pid_table[pid],
                          d->pid_flags[pid]);
        }
    }
    pthread_mutex_unlock(&e->m);
    return n;
}

int x1e_tracks(X1Engine *e, char *out, int cap) {
    int n = 0;
    out[0] = 0;
    pthread_mutex_lock(&e->m);
    if (e->cur_standard == X1_STD_ATSC3 && e->a3 && e->sel_number > 0) {
        A3Route r[16];
        int count = a3_routes(e->a3, e->sel_number, r, 16);
        for (int k = 0; k < count && n < cap - 64; k++) {
            const char *lang = r[k].lang[0] ? r[k].lang : "-";
            if (!r[k].text) n += snprintf(out + n, (size_t)(cap - n), "A %d %d %d 0 %s %d\n", r[k].tsi, r[k].codec, r[k].kind, lang, r[k].playing);
            else n += snprintf(out + n, (size_t)(cap - n), "C %d 2 %s 0 0\n", r[k].tsi, lang);   // 2: IMSC1
        }
    }
    Program *p = e->cur_standard == X1_STD_ATSC1 ? selected(e) : NULL;
    if (p) {
        for (int k = 0; k < p->track_count && n < cap - 64; k++) {
            Track *t = &p->tracks[k];
            n += snprintf(out + n, (size_t)(cap - n), "A %d %d %d %d %s %d\n", t->pid, t->codec, t->kind, t->layout,
                          t->lang[0] ? t->lang : "-", t->pid == p->info.apid);
        }
        for (int k = 0; k < p->caption_count && n < cap - 64; k++) {
            CaptionService *c = &p->captions[k];
            n += snprintf(out + n, (size_t)(cap - n), "C %d %d %s %d %d\n", c->number, c->digital,
                          c->lang[0] ? c->lang : "-", c->easy, c->wide);
        }
    }
    pthread_mutex_unlock(&e->m);
    return n;
}

int x1e_select_audio(X1Engine *e, int pid) {
    int done = 0;
    pthread_mutex_lock(&e->m);
    Demux *d = &e->dmx;
    if (e->cur_standard == X1_STD_ATSC3 && e->a3 && e->sel_number > 0) {
        A3Route r[16];
        int count = a3_routes(e->a3, e->sel_number, r, 16), playing = 0;
        for (int k = 0; k < count; k++) if (!r[k].text && r[k].playing) playing = r[k].tsi;
        Program *p3 = a3_program(e, e->sel_number);
        if (a3_select_audio(e->a3, e->sel_number, pid)) {
            int now = 0;
            count = a3_routes(e->a3, e->sel_number, r, 16);
            for (int k = 0; k < count; k++) if (!r[k].text && r[k].playing) now = r[k].tsi;
            if (now != playing && p3) {
                list_clear(&p3->acache);
                p3->last_audio_us = INT64_MIN;
                list_clear(&e->out[X1_AUDIO]);
                e->sel_astarted = 0;
                e->track_switch = 1;
                br_flows(e);
                LOG("audio route: TSI %d", now);
            }
            done = 1;
        }
        pthread_mutex_unlock(&e->m);
        return done;
    }
    Program *p = e->cur_standard == X1_STD_ATSC1 ? selected(e) : NULL;
    Track *t = NULL;
    for (int k = 0; p && k < p->track_count; k++) if (p->tracks[k].pid == pid || (!pid && !k)) t = &p->tracks[k];
    if (p && t) {
        p->audio_pick = pid ? t->pid : 0;
        if (t->pid != p->info.apid) {
            if (p->info.apid && d->kind[p->info.apid] == PID_AUDIO) d->kind[p->info.apid] = PID_NONE;
            p->info.apid = t->pid; p->info.atype = t->type; p->opus_cc = t->opus_cc;
            route_pids(d, p);
            // The other track's framing, cache and queue are worthless now.
            AudioFramer *a = &p->framer;
            a->carry_len = 0; a->pending_offset = 0; a->bad_from = -1; a->bad_to = 0;
            a->pending_pts = a->running_pts = -1;
            memset(&a->latm, 0, sizeof a->latm);
            list_clear(&p->acache);
            p->last_audio_us = INT64_MIN;
            list_clear(&e->out[X1_AUDIO]);
            e->sel_astarted = 0;
            e->track_switch = 1;
            br_flows(e);
            LOG("audio track: PID %d (%s, codec %d)", t->pid, t->lang[0] ? t->lang : "no language", t->codec);
        }
        done = 1;
    }
    pthread_mutex_unlock(&e->m);
    return done;
}

int x1e_headers(X1Engine *e, int service, int kind, int *codec, uint8_t *out, int cap) {
    pthread_mutex_lock(&e->m);
    int n = e->cur_standard == X1_STD_ATSC3 && e->a3 ? a3_headers(e->a3, service, kind, codec, out, cap) : 0;
    pthread_mutex_unlock(&e->m);
    return n;
}

void x1e_text(X1Engine *e, int tsi) {
    pthread_mutex_lock(&e->m);
    if (e->cur_standard == X1_STD_ATSC3 && e->a3 && e->sel_number > 0 && tsi != e->text_route) {
        a3_text(e->a3, e->sel_number, tsi);
        e->text_route = tsi;
        list_clear(&e->text_out);
        LOG("caption route: TSI %d", tsi);
    }
    pthread_mutex_unlock(&e->m);
}

int x1e_read_text(X1Engine *e, uint8_t *data, int cap, int64_t *pts_us, uint32_t *serial, int timeout_ms) {
    struct timespec until;
    clock_gettime(CLOCK_REALTIME, &until);
    until.tv_sec += timeout_ms / 1000;
    until.tv_nsec += (long)(timeout_ms % 1000) * 1000000;
    if (until.tv_nsec >= 1000000000) { until.tv_sec++; until.tv_nsec -= 1000000000; }
    pthread_mutex_lock(&e->m);
    while (!e->stop && !e->text_out.head)
        if (pthread_cond_timedwait(&e->wake_text, &e->m, &until) == ETIMEDOUT) break;
    Node *n = e->text_out.head;
    int r = 0;
    if (n) {
        list_pop(&e->text_out);
        *pts_us = n->f.pts_us;
        *serial = n->f.serial;
        r = n->f.size > cap ? -1 : n->f.size;
        if (r > 0) memcpy(data, n->data, (size_t)r);
        free(n->data);
        free(n);
    }
    pthread_mutex_unlock(&e->m);
    return r;
}

int x1e_programs(X1Engine *e, X1Program *out, int max) {
    pthread_mutex_lock(&e->m);
    int n = 0;
    if (e->cur_standard == X1_STD_ATSC3) {
        int bsid;
        n = lls_programs(&e->lls, out, max, &bsid);
    } else {
        for (int i = 0; i < e->dmx.program_count && n < max; i++) out[n++] = e->dmx.programs[i].info;
    }
    pthread_mutex_unlock(&e->m);
    return n;
}

static int wait_until(X1Engine *e, int64_t deadline, int (*done)(X1Engine *)) {
    while (now_ns() < deadline) {
        pthread_mutex_lock(&e->m);
        int ok = done(e);
        pthread_mutex_unlock(&e->m);
        if (ok) return 1;
        usleep(20000);
    }
    return 0;
}

static int atsc1_tables_ready(X1Engine *e) {
    Demux *d = &e->dmx;
    if (!d->pat_seen || !d->vct_seen) return 0;
    for (int i = 0; i < d->program_count; i++) if (d->programs[i].pmt_pid && !d->programs[i].pmt_seen) return 0;
    return 1;
}
static int atsc1_pat(X1Engine *e) { return e->dmx.pat_seen; }
static int atsc3_slt(X1Engine *e) { return e->lls.slt_found; }
static int atsc3_sls_ready(X1Engine *e) {
    X1Program list[MAX_PROGRAMS];
    int bsid, n = lls_programs(&e->lls, list, MAX_PROGRAMS, &bsid);
    for (int i = 0; i < n; i++)
        if (!list[i].hidden && !(a3_service(e->a3, list[i].number, NULL) & A3_SLS_SEEN)) return 0;
    return n > 0;
}

static int locked(X1Engine *e, int standard, int64_t deadline, double *snr) {
    while (now_ns() < deadline) {
        pthread_mutex_lock(&e->ctl);
        BDCMateStatus s;
        int r = bdc_mate_status(e->mate, &s);
        BDCMateSignaling g = {0};
        if (!r && standard == X1_STD_ATSC3) bdc_mate_signaling(e->mate, &g, NULL, 0);
        pthread_mutex_unlock(&e->ctl);
        if (!r && s.snr_valid) *snr = s.snr_db;
        if (!r && (standard == X1_STD_ATSC1 ? s.locked : g.basic_valid)) return 1;
        usleep(30000);
    }
    return 0;
}

// ATSC 3.0 acquisition during a scan. Waits for L1-Basic like locked(), and also notes
// whether a bootstrap was ever detected and averages SNR and signal strength, so a
// broadcast too weak to decode still shows. A detected bootstrap earns extra time.
static int locked3(X1Engine *e, int64_t deadline, double *snr) {
    int extended = 0;
    while (now_ns() < deadline) {
        pthread_mutex_lock(&e->ctl);
        BDCMateStatus s;
        BDCMateSignaling g = {0};
        int r = bdc_mate_status(e->mate, &s);
        int rg = bdc_mate_signaling(e->mate, &g, NULL, 0);
        pthread_mutex_unlock(&e->ctl);
        if (!r && s.snr_valid) { *snr = s.snr_db; e->scan_snr_sum += s.snr_db; e->scan_snr_n++; }
        if (!r && s.rssi_valid) { e->scan_rssi_sum += s.rssi_dbm; e->scan_rssi_n++; }
        if (!rg && g.bootstrap_valid) {
            e->scan_sig.bootstrap = 1;
            if (!extended) { deadline += 1500000000LL; extended = 1; }
        }
        if (!rg && g.basic_valid) { e->scan_sig.l1_basic = 1; return 1; }
        usleep(30000);
    }
    return 0;
}

// One SNR / strength sample for the scan report.
static void scan_sample(X1Engine *e) {
    pthread_mutex_lock(&e->ctl);
    BDCMateStatus s;
    int r = bdc_mate_status(e->mate, &s);
    pthread_mutex_unlock(&e->ctl);
    if (!r && s.snr_valid) { e->scan_snr_sum += s.snr_db; e->scan_snr_n++; }
    if (!r && s.rssi_valid) { e->scan_rssi_sum += s.rssi_dbm; e->scan_rssi_n++; }
}

// wait_until for the ATSC 3.0 scan steps, sampling the signal every ~100 ms meanwhile: a
// station whose L1 decodes but whose services never arrive still reports its SNR.
static int wait3(X1Engine *e, int64_t deadline, int (*done)(X1Engine *)) {
    int64_t next = 0;
    while (now_ns() < deadline) {
        if (now_ns() >= next) { scan_sample(e); next = now_ns() + 100000000LL; }
        pthread_mutex_lock(&e->m);
        int ok = done(e);
        pthread_mutex_unlock(&e->m);
        if (ok) return 1;
        usleep(20000);
    }
    return 0;
}

void x1e_scan_signal(X1Engine *e, X1ScanSignal *out) {
    *out = e->scan_sig;
    out->snr_valid = e->scan_snr_n > 0;
    out->snr_db = out->snr_valid ? e->scan_snr_sum / e->scan_snr_n : 0;
    out->rssi_valid = e->scan_rssi_n > 0;
    out->rssi_dbm = out->rssi_valid ? e->scan_rssi_sum / e->scan_rssi_n : 0;
}

// After OFDM sync: read L1-Detail and deliver every signaled PLP (up to 4).
// Auto mode waits on PLP 0, which can be a deeply interleaved PLP (4.4 s on RF16).
static int select_signaled_plps(X1Engine *e, int64_t deadline, int *plps, int *plp_count) {
    static uint8_t detail[8192];
    while (now_ns() < deadline) {
        BDCMateSignaling g;
        pthread_mutex_lock(&e->ctl);
        int r = bdc_mate_signaling(e->mate, &g, detail, sizeof detail);
        int ids[8], lls[8], bsid, n = -1;
        if (!r && g.detail_size > 0) n = l1_plps(g.basic_registers, detail, g.detail_size, ids, lls, 8, &bsid);
        if (n > 0) {
            if (n > 4) n = 4;
            r = bdc_mate_select_plps(e->mate, ids, n);
            if (n == 1) r = 0;     // A single PLP is already the auto selection.
        }
        pthread_mutex_unlock(&e->ctl);
        if (n > 0 && !r) {
            memcpy(plps, ids, sizeof(int) * (size_t)n);
            *plp_count = n;
            return 1;
        }
        usleep(30000);
    }
    return 0;
}

int x1e_scan(X1Engine *e, int hz, int *tsid, X1Program *out, int max, int *count, double *snr,
             int *plps, int *plp_count) {
    *count = 0;
    *plp_count = 0;
    *tsid = -1;
    *snr = 0;
    memset(&e->scan_sig, 0, sizeof e->scan_sig);
    e->scan_snr_sum = e->scan_rssi_sum = 0;
    e->scan_snr_n = e->scan_rssi_n = 0;
    int only3 = hz < 0;           // Bench aid: negative frequency skips ATSC 1.0.
    if (only3) hz = -hz;
    X1Tune t;
    memset(&t, 0, sizeof t);
    t.hz = hz;
    t.standard = X1_STD_ATSC1;
    t.tsid = -1;
    pthread_mutex_lock(&e->m);
    clear_output(e);
    e->sel_number = -1;
    pthread_mutex_unlock(&e->m);
    if (!only3 && !retune(e, &t) && locked(e, X1_STD_ATSC1, now_ns() + 700000000LL, snr)) {
        int64_t deadline = now_ns() + 2500000000LL;
        if (wait_until(e, now_ns() + 1200000000LL, atsc1_pat)) wait_until(e, deadline, atsc1_tables_ready);
        *count = x1e_programs(e, out, max);
        pthread_mutex_lock(&e->m);
        *tsid = e->dmx.tsid;
        pthread_mutex_unlock(&e->m);
        if (*count) return X1_STD_ATSC1;
    }
    t.standard = X1_STD_ATSC3;
    if (!retune(e, &t) && locked3(e, now_ns() + 1500000000LL, snr)) {
        select_signaled_plps(e, now_ns() + 1500000000LL, plps, plp_count);
        wait3(e, now_ns() + 2500000000LL, atsc3_slt);
        // How each service is delivered (broadcast, internet, app) comes from its SLS.
        wait3(e, now_ns() + 1600000000LL, atsc3_sls_ready);
        // L1 decoded, so the demodulator synced: keep sampling briefly if SNR never read valid.
        for (int k = 0; k < 10 && e->scan_snr_n == 0; k++) { scan_sample(e); usleep(50000); }
        pthread_mutex_lock(&e->m);
        *count = lls_programs(&e->lls, out, max, tsid);
        for (int i = 0; i < *count; i++) out[i].delivery = a3_service(e->a3, out[i].number, NULL);
        pthread_mutex_unlock(&e->m);
        return X1_STD_ATSC3;
    }
    return X1_STD_NONE;
}
