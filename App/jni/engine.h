// SPDX-License-Identifier: GPL-2.0-only
// X1 TV engine: tuner control, USB streaming, ATSC 1.0 demux with per-program
// keyframe caches (instant same-multiplex channel changes) and access-unit
// queues for the Java player.
#ifndef X1_ENGINE_H
#define X1_ENGINE_H
#include <stdint.h>
#include "../../HDTVMate/hdtvmate.h"

enum { X1_VIDEO = 0, X1_AUDIO = 1 };
// Multiview: views 1..X1_MAX_VIEWS deliver more programs of the tuned multiplex.
#define X1_MAX_VIEWS 8
#define X1_OUTPUTS (2 * (X1_MAX_VIEWS + 1))
enum { X1_CODEC_NONE, X1_CODEC_MPEG2, X1_CODEC_AVC, X1_CODEC_HEVC,
       X1_CODEC_AC3, X1_CODEC_EAC3, X1_CODEC_AC4, X1_CODEC_AAC, X1_CODEC_MPA,
       // Everything else the box decodes (codecs.h). MPA: MPEG-1/2 audio layers I-III.
       X1_CODEC_MPEG4, X1_CODEC_AV1, X1_CODEC_VP9, X1_CODEC_VC1, X1_CODEC_AVS, X1_CODEC_AVS2,
       X1_CODEC_DTS, X1_CODEC_OPUS, X1_CODEC_FLAC, X1_CODEC_ALAC,
       X1_CODEC_MPEGH,     // MPEG-H 3D Audio: recognized for labels; the box has no decoder
       X1_CODEC_IMSC };    // IMSC1 (TTML) captions: whole documents, for the app to draw
enum { X1_FLAG_KEY = 1, X1_FLAG_START = 2, X1_FLAG_TRACK = 8, X1_FLAG_DAMAGED = 16 };   // START: first unit of a new channel; TRACK: audio restarts on another track; DAMAGED: packets were lost in the last 2 s
enum { X1_STD_NONE = 0, X1_STD_ATSC1 = 1, X1_STD_ATSC3 = 3 };

typedef struct {
    int64_t pts_us;
    int codec, flags, size;
    uint32_t serial;      // Channel-change serial; changes with every selection.
    int64_t backlog_us;   // x1e_read: how far the newest queued unit is ahead of this one.
} X1Frame;

typedef struct {
    int number;                    // MPEG program number / ATSC 3.0 service id
    int major, minor;
    int vpid, vtype, apid, atype;  // MPEG stream types (0 = none)
    int hidden, access_controlled, service_type;
    int delivery;                  // ATSC 3.0: A3_* flags from the service's SLS (route.h)
    char name[32];                 // UTF-8 short name
} X1Program;

// What the caller already knows about a channel (from a scan). Lets the
// demux start on the known PIDs before PAT/PMT arrive, and reject residue
// from the previous multiplex by transport stream id.
typedef struct {
    int hz, standard, tsid;        // tsid -1 = unknown (ATSC 3.0: BSID)
    int plps[4], plp_count;        // ATSC 3.0: the PLPs to deliver (0 = auto)
    X1Program program;             // number 0 = first program found
} X1Tune;

typedef struct {
    uint32_t serial;
    int standard, locked, snr_valid, rssi_valid;
    double snr_db, rssi_dbm;
    int tsid, program_count;
    // Milliseconds from the selection request (0 = not yet / not applicable).
    int ms_to_tuned, ms_to_first_video, ms_to_first_audio;
    int same_multiplex;            // Served from the keyframe cache, no retune.
    int width, height;             // Reserved for the player; 0 here.
    uint64_t bytes, continuity_errors;
    int64_t sample_ns;
    double ts_bps;
    uint32_t ips[3];              // Video, audio, SLS (network order as a number)
    int ports[3];
    // Symbol quality, percent of error-free data after FEC: ATSC 1.0 from the RS
    // transport error flag, ATSC 3.0 from the demodulator's BCH packet error rate.
    int sq_valid;
    double sq;
    // Live bitrates, bits per second over the last 1 s window (bitrate.h): all, payload (ATSC 1.0:
    // not null packets), video, audio, signaling. rate_clock 0: none yet, 1: PCR timed, 2: arrival timed.
    double rate_bps[5], rate_seconds;
    int rate_clock;
    // Media bitrates, bits/s per 1 s of presentation time (bitrate.h X1MediaRate); -1 = not yet.
    double media_bps[2];
} X1Status;

typedef struct X1Engine X1Engine;

X1Engine *x1e_open(int usb_fd, char *error, int error_size);
void x1e_close(X1Engine *);
// Asynchronous. Returns the new serial. Same frequency and standard as the
// current tune: switches program inside the multiplex without retuning.
uint32_t x1e_select(X1Engine *, const X1Tune *);
void x1e_stop(X1Engine *);
// Multiview: view 1..X1_MAX_VIEWS delivers another program of the tuned
// multiplex beside the main selection, from the same keyframe caches. Read it
// with x1e_read(kind = X1_VIDEO or X1_AUDIO + 2 * view). number 0 turns the
// view off. Known PIDs start an ATSC 1.0 program before its PMT arrives.
// Audio is queued only while audio is set. Returns the view's serial, which
// changes when its program does. Views survive retunes; the caller keeps
// them on the multiplex it selects.
uint32_t x1e_view(X1Engine *, int view, const X1Program *program, int audio);
// Blocks up to timeout_ms. Returns bytes written to data, 0 on timeout,
// negative if the unit was larger than capacity (frame->size holds the need).
int x1e_read(X1Engine *, int kind, uint8_t *data, int capacity, X1Frame *frame, int timeout_ms);
int x1e_status(X1Engine *, X1Status *, int read_signal);
typedef struct {
    int valid, signaling;
    BDCMateStatus status;
    BDCMateSignaling l1;
    uint8_t detail[8192];
} X1Monitor;
int x1e_monitor(X1Engine *, X1Status *, int read_signal, X1Monitor *);
int x1e_broadband(X1Engine *, uint32_t serial, int service, int kind,
                   const uint8_t *init, int init_n, const uint8_t *segment, int n);
int x1e_programs(X1Engine *, X1Program *out, int max);
// The selected program's audio tracks and caption services, as text lines (see engine.c), into out.
int x1e_tracks(X1Engine *, char *out, int cap);
// Plays another audio track of the selected program: its PID (ATSC 3.0: its route's TSI), or 0
// for the broadcast's first.
int x1e_select_audio(X1Engine *, int pid);
// ATSC 3.0 captions: deliver this caption route (TSI) of the selected service, 0 = none.
void x1e_text(X1Engine *, int tsi);
// ATSC 1.0: per-PID statistics of the tuned multiplex as text (engine.c), for the multiplex view.
int x1e_pids(X1Engine *, char *out, int cap);
// An ATSC 3.0 service's media headers on the tuned multiplex (route.h a3_headers), for labels.
int x1e_headers(X1Engine *, int service, int kind, int *codec, uint8_t *out, int cap);
// One caption document (IMSC1 sample) of that route: its bytes; pts in us, the serial it belongs to.
int x1e_read_text(X1Engine *, uint8_t *data, int cap, int64_t *pts_us, uint32_t *serial, int timeout_ms);
// Synchronous scan of one RF frequency. Returns the detected standard (0 = none).
// ATSC 3.0 results also report the signaled PLP ids (up to 4).
int x1e_scan(X1Engine *, int hz, int *tsid, X1Program *out, int max, int *count, double *snr_db,
             int *plps, int *plp_count);
// What the last x1e_scan saw of ATSC 3.0 on its RF, so a broadcast too weak to list
// can still be reported: a detected bootstrap, decoded L1-Basic, and the mean SNR
// (valid only once the OFDM demodulator syncs) and signal strength over the attempt.
typedef struct {
    int bootstrap, l1_basic, snr_valid, rssi_valid;
    double snr_db, rssi_dbm;
} X1ScanSignal;
void x1e_scan_signal(X1Engine *, X1ScanSignal *);
void x1e_mark_presented(X1Engine *, uint32_t serial, int kind);
// Next guide/signaling file (ESG, SLS, PSIP EIT/ETT JSON, LLS tables), or 0.
// The caller frees *data.
int x1e_next_object(X1Engine *, int *service, int *hz, char *name, int name_cap, char *type, int type_cap, uint8_t **data);
int x1e_service_flags(X1Engine *, int service);
// Recording (one at a time) of a program on the tuned multiplex: standard X1_STD_ATSC1 or
// X1_STD_ATSC3 and its program number / service id; 0 stops. Read what's recorded with
// x1e_record_read: returns bytes (0 = nothing yet, negative = needs that many bytes); type is
// 8 for a batch of transport packets, else kind (0 video, 1 audio) | 0x10 for an init segment
// | 0x20 when lost bytes were zero-filled. toi: the segment's ROUTE object id.
int x1e_record(X1Engine *, int standard, int number);
int x1e_record_read(X1Engine *, uint8_t *data, int cap, int *type, uint32_t *toi, uint64_t *dropped, int timeout_ms);
// Independent taps of the same kind: 0 is x1e_record's (the DVR); the others stream to the LAN.
#define X1_REC_TAPS 4
int x1e_record_tap(X1Engine *, int tap, int standard, int number);
int x1e_record_tap_read(X1Engine *, int tap, uint8_t *data, int cap, int *type, uint32_t *toi, uint64_t *dropped, int timeout_ms);
#endif
