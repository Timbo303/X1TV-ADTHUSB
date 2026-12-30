// SPDX-License-Identifier: GPL-2.0-only
// Fragmented MP4 (CMAF) for ATSC 3.0 ROUTE/DASH: init segments and
// progressive parsing of media segments as their bytes arrive.
#ifndef X1_MP4_H
#define X1_MP4_H
#include <stdint.h>

typedef struct {
    int ok, codec, timescale, nal_length, width, height, channels;
    uint8_t params[4096];          // HEVC/AVC VPS/SPS/PPS in Annex B
    int params_len;
    uint32_t trex_duration, trex_size, trex_flags;
    char fourcc[5];
    // AV1 and MPEG-4 Part 2: their sequence headers (av1C configOBUs, esds) also go in params,
    // in front of sync samples. Audio whose decoder needs a configuration (AAC's
    // AudioSpecificConfig, OpusHead, FLAC STREAMINFO, ALAC cookie) has it here: it goes in front
    // of each sample (codecs.h X1C_CONFIG_MAGIC).
    uint8_t config[512];
    int config_len, sample_rate, in_alac;
    // A protected (encrypted) sample entry: codec is its original format, from frma. Its headers
    // are read for labels only: this app never parses or plays its media.
    int scrambled;
} Mp4Track;

typedef struct {
    uint32_t size, flags;
    int64_t offset, dts;           // offset within the object
    int32_t cto;
} Mp4Sample;

typedef struct {
    uint8_t *buf;
    int len, cap;
    int64_t scan;                  // next top-level box to examine
    Mp4Sample *samples;
    int count, next, samples_cap;
    int64_t next_dts;              // continues across moofs without tfdt
    int64_t holes[16][2];          // zero-filled byte ranges [from, to): bytes lost on air
    int nholes, damaged;           // damaged: samples skipped because they overlap a hole
    int64_t sample_size;           // the sample being delivered, as carried (before added framing)
} Mp4Frag;

typedef void (*Mp4SampleFn)(void *ctx, const uint8_t *data, int size, int64_t pts_us, int key);

// Parses an init segment (ftyp+moov). Returns 1 once complete and understood.
int mp4_init(Mp4Track *t, const uint8_t *b, int n);
void mp4_frag_reset(Mp4Frag *f);
void mp4_frag_free(Mp4Frag *f);
// Appends the next contiguous bytes of a media segment and emits every
// sample that is now complete. Video samples are converted to Annex B, with
// the parameter sets in front of sync samples. AC-4 gets its sync header.
// Samples overlapping a hole (see mp4_frag_gap) are skipped.
void mp4_frag_feed(Mp4Frag *f, const Mp4Track *t, const uint8_t *data, int n, Mp4SampleFn fn, void *ctx);
// n bytes of the segment were lost: zero-fill them and keep going, so every sample whose
// bytes all arrive still plays. Returns 0 when the segment can't be salvaged (the hole
// reaches box headers not yet parsed, such as the moof, or too many holes).
int mp4_frag_gap(Mp4Frag *f, int n);
int64_t mp4_time_us(int64_t t, int timescale);
#endif
