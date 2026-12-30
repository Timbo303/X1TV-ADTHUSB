// SPDX-License-Identifier: GPL-2.0-only
#include "mp4.h"
#include "engine.h"
#include "codecs.h"
#include <stdlib.h>
#include <string.h>

static uint32_t be32(const uint8_t *p) { return (uint32_t)p[0] << 24 | (uint32_t)p[1] << 16 | (uint32_t)p[2] << 8 | p[3]; }
static uint64_t be64(const uint8_t *p) { return (uint64_t)be32(p) << 32 | be32(p + 4); }
static int is(const uint8_t *p, const char *t) { return !memcmp(p, t, 4); }

int64_t mp4_time_us(int64_t t, int timescale) {
    if (timescale <= 0) return 0;
    return t / timescale * 1000000 + t % timescale * 1000000 / timescale;
}

// Box header at b[0..]: returns size (0 if truncated), sets *header.
static int64_t box(const uint8_t *b, int64_t avail, int *header) {
    if (avail < 8) return 0;
    int64_t size = be32(b);
    *header = 8;
    if (size == 1) {
        if (avail < 16) return 0;
        size = (int64_t)be64(b + 8);
        *header = 16;
    } else if (size == 0) {
        size = avail;
    }
    return size < *header ? -1 : size;
}

static void add_params(Mp4Track *t, const uint8_t *nal, int len) {
    if (len <= 0 || t->params_len + 4 + len > (int)sizeof t->params) return;
    static const uint8_t start[4] = {0, 0, 0, 1};
    memcpy(t->params + t->params_len, start, 4);
    memcpy(t->params + t->params_len + 4, nal, (size_t)len);
    t->params_len += 4 + len;
}

static void parse_hvcc(Mp4Track *t, const uint8_t *b, int n) {
    if (n < 23) return;
    t->nal_length = (b[21] & 3) + 1;
    int arrays = b[22], at = 23;
    for (int a = 0; a < arrays && at + 3 <= n; a++) {
        int count = (b[at + 1] << 8) | b[at + 2];
        at += 3;
        for (int i = 0; i < count && at + 2 <= n; i++) {
            int len = (b[at] << 8) | b[at + 1];
            if (at + 2 + len > n) return;
            add_params(t, b + at + 2, len);
            at += 2 + len;
        }
    }
}

static void parse_avcc(Mp4Track *t, const uint8_t *b, int n) {
    if (n < 7) return;
    t->nal_length = (b[4] & 3) + 1;
    int at = 5;
    for (int pass = 0; pass < 2 && at < n; pass++) {
        int count = pass ? b[at] : b[at] & 31;
        at++;
        for (int i = 0; i < count && at + 2 <= n; i++) {
            int len = (b[at] << 8) | b[at + 1];
            if (at + 2 + len > n) return;
            add_params(t, b + at + 2, len);
            at += 2 + len;
        }
    }
}

// MPEG-4 descriptor length (1-4 bytes, 7 bits each).
static int desc_len(const uint8_t *b, int n, int *at) {
    int len = 0;
    for (int i = 0; i < 4 && *at < n; i++) {
        int c = b[(*at)++];
        len = len << 7 | (c & 0x7f);
        if (!(c & 0x80)) break;
    }
    return len;
}

// esds (ISO 14496-1): the object type and DecoderSpecificInfo. Video (MPEG-4 Part 2): the
// VOS/VOL headers, put in front of sync samples. Audio: AAC's AudioSpecificConfig, or MP3.
static void parse_esds(Mp4Track *t, const uint8_t *b, int n) {
    int at = 4;                                       // full box
    if (at >= n || b[at++] != 0x03) return;
    desc_len(b, n, &at);
    if (at + 3 > n) return;
    int flags = b[at + 2];
    at += 3;
    if (flags & 0x80) at += 2;
    if (flags & 0x40) { if (at >= n) return; at += 1 + b[at]; }
    if (flags & 0x20) at += 2;
    if (at >= n || b[at++] != 0x04) return;
    int dcd = desc_len(b, n, &at), end = at + dcd;
    if (at + 13 > n) return;
    int oti = b[at];
    at += 13;
    int dsi = 0;
    if (at < n && at < end && b[at] == 0x05) { at++; dsi = desc_len(b, n, &at); }
    if (dsi < 0 || at + dsi > n) dsi = 0;
    if (t->codec == X1_CODEC_MPEG4) {
        if (dsi > 0 && dsi <= (int)sizeof t->params) { memcpy(t->params, b + at, (size_t)dsi); t->params_len = dsi; }
    } else if (oti == 0x69 || oti == 0x6b) {
        t->codec = X1_CODEC_MPA;                      // MPEG-1/2 audio (MP3): frames carry their headers
    } else if (oti == 0x40 || oti == 0x66 || oti == 0x67 || oti == 0x68) {
        t->codec = X1_CODEC_AAC;
        if (dsi > 0 && dsi <= (int)sizeof t->config) { memcpy(t->config, b + at, (size_t)dsi); t->config_len = dsi; }
    } else if (oti == 0xa9 || oti == 0xac) {
        t->codec = X1_CODEC_DTS;
    }
}

// dOps (Opus in ISO BMFF) as the OpusHead decoders take (RFC 7845: little endian).
static void parse_dops(Mp4Track *t, const uint8_t *b, int n) {
    if (n < 11) return;
    int channels = b[1], family = b[10], len = family ? 21 + channels : 19;
    if (len > (int)sizeof t->config || (family && n < 13 + channels)) return;
    uint8_t *o = t->config;
    memcpy(o, "OpusHead", 8);
    o[8] = 1; o[9] = (uint8_t)channels;
    o[10] = b[3]; o[11] = b[2];                       // pre-skip
    o[12] = b[7]; o[13] = b[6]; o[14] = b[5]; o[15] = b[4];   // input sample rate
    o[16] = b[9]; o[17] = b[8];                       // output gain
    o[18] = (uint8_t)family;
    if (family) { o[19] = b[11]; o[20] = b[12]; memcpy(o + 21, b + 13, (size_t)channels); }
    t->config_len = len;
}

// Walks a container. Children of interest are descended or parsed.
static void walk(Mp4Track *t, const uint8_t *b, int64_t n, int depth) {
    if (depth > 12) return;
    int64_t at = 0;
    while (at + 8 <= n) {
        int h;
        int64_t size = box(b + at, n - at, &h);
        if (size <= 0 || size > n - at) return;
        const uint8_t *type = b + at + 4, *body = b + at + h;
        int64_t len = size - h;
        if (is(type, "moov") || is(type, "trak") || is(type, "mdia") || is(type, "minf") || is(type, "stbl")
            || is(type, "mvex") || (is(type, "sinf") && t->scrambled)) {
            walk(t, body, len, depth + 1);
        } else if ((is(type, "encv") || is(type, "enca")) && len >= (type[3] == 'v' ? 78 : 28)) {
            // A protected entry is laid out like the clear one it stands for: read its headers.
            t->scrambled = 1;
            int skip = type[3] == 'v' ? 78 : 28;
            if (skip == 78) { t->width = (body[24] << 8) | body[25]; t->height = (body[26] << 8) | body[27]; }
            walk(t, body + skip, len - skip, depth + 1);
        } else if (is(type, "frma") && len >= 4 && t->scrambled) {
            t->codec = is(body, "hev1") || is(body, "hvc1") ? X1_CODEC_HEVC : is(body, "avc1") || is(body, "avc3") ? X1_CODEC_AVC
                     : is(body, "ac-4") ? X1_CODEC_AC4 : is(body, "ec-3") ? X1_CODEC_EAC3 : is(body, "ac-3") ? X1_CODEC_AC3
                     : is(body, "mp4a") ? X1_CODEC_AAC : 0;
        } else if (is(type, "mdhd") && len >= 24) {
            t->timescale = (int)be32(body + (body[0] == 1 ? 20 : 12));
        } else if (is(type, "trex") && len >= 24) {
            t->trex_duration = be32(body + 12);
            t->trex_size = be32(body + 16);
            t->trex_flags = be32(body + 20);
        } else if (is(type, "stsd") && len >= 8) {
            walk(t, body + 8, len - 8, depth + 1);
        } else if ((is(type, "hev1") || is(type, "hvc1") || is(type, "avc1") || is(type, "avc3")) && len >= 78) {
            memcpy(t->fourcc, type, 4);
            t->codec = type[0] == 'h' ? X1_CODEC_HEVC : X1_CODEC_AVC;
            t->width = (body[24] << 8) | body[25];
            t->height = (body[26] << 8) | body[27];
            walk(t, body + 78, len - 78, depth + 1);
        } else if ((is(type, "av01") || is(type, "vp09") || is(type, "mp4v")) && len >= 78) {
            memcpy(t->fourcc, type, 4);
            t->codec = type[0] == 'a' ? X1_CODEC_AV1 : type[0] == 'v' ? X1_CODEC_VP9 : X1_CODEC_MPEG4;
            t->width = (body[24] << 8) | body[25];
            t->height = (body[26] << 8) | body[27];
            walk(t, body + 78, len - 78, depth + 1);
        } else if (is(type, "av1C") && len > 4) {
            // configOBUs (the sequence header) after the 4-byte record, as decoders take them in-band.
            int n = (int)len - 4;
            if (n <= (int)sizeof t->params) { memcpy(t->params, body + 4, (size_t)n); t->params_len = n; }
        } else if (is(type, "esds")) {
            parse_esds(t, body, (int)len);
        } else if (is(type, "dOps")) {
            parse_dops(t, body, (int)len);
        } else if (is(type, "dfLa") && len > 4 && len - 4 + 4 <= (int64_t)sizeof t->config) {
            memcpy(t->config, "fLaC", 4);             // the stream marker, then its metadata blocks
            memcpy(t->config + 4, body + 4, (size_t)(len - 4));
            t->config_len = (int)len;
        } else if (is(type, "alac") && t->in_alac && len >= 28) {
            memcpy(t->config, body + 4, 24);          // ALACSpecificConfig (the "magic cookie")
            t->config_len = 24;
        } else if ((is(type, "Opus") || is(type, "fLaC") || is(type, "alac") || is(type, "dtsc") || is(type, "dtsh")
                    || is(type, "dtsl") || is(type, "dtse") || is(type, "mha1") || is(type, "mhm1")) && len >= 28) {
            memcpy(t->fourcc, type, 4);
            t->codec = type[0] == 'O' ? X1_CODEC_OPUS : type[0] == 'f' ? X1_CODEC_FLAC : type[0] == 'a' ? X1_CODEC_ALAC
                     : type[0] == 'd' ? X1_CODEC_DTS : X1_CODEC_MPEGH;
            t->channels = (body[16] << 8) | body[17];
            t->sample_rate = (body[24] << 8) | body[25];
            t->in_alac = t->codec == X1_CODEC_ALAC;
            walk(t, body + 28, len - 28, depth + 1);
            t->in_alac = 0;
        } else if (is(type, "stpp") && len >= 8) {    // XMLSubtitleSampleEntry: IMSC1 / TTML documents
            memcpy(t->fourcc, type, 4);
            t->codec = X1_CODEC_IMSC;
        } else if (is(type, "hvcC")) {
            parse_hvcc(t, body, (int)len);
        } else if (is(type, "avcC")) {
            parse_avcc(t, body, (int)len);
        } else if ((is(type, "ac-4") || is(type, "ec-3") || is(type, "ac-3") || is(type, "mp4a")) && len >= 28) {
            memcpy(t->fourcc, type, 4);
            t->codec = is(type, "ac-4") ? X1_CODEC_AC4 : is(type, "ec-3") ? X1_CODEC_EAC3
                     : is(type, "ac-3") ? X1_CODEC_AC3 : X1_CODEC_AAC;
            t->channels = (body[16] << 8) | body[17];
            t->sample_rate = (body[24] << 8) | body[25];
            if (is(type, "mp4a")) walk(t, body + 28, len - 28, depth + 1);   // esds: AAC config, or MP3
            if (is(type, "ac-4")) walk(t, body + 28, len - 28, depth + 1);   // dac4: its presentations
        } else if (is(type, "dac4") && (t->codec == X1_CODEC_AC4 || t->scrambled) && len <= (int64_t)sizeof t->config) {
            // ETSI TS 103 190-2 E.6 ac4_dsi_v1: only read for its channel layout (passthrough needs none).
            memcpy(t->config, body, (size_t)len);
            t->config_len = (int)len;
        }
        at += size;
    }
}

int mp4_init(Mp4Track *t, const uint8_t *b, int n) {
    int64_t at = 0;
    while (at + 8 <= n) {
        int h;
        int64_t size = box(b + at, n - at, &h);
        if (size <= 0 || size > n - at) return 0;   // Not all here yet.
        if (is(b + at + 4, "moov")) {
            memset(t, 0, sizeof *t);
            walk(t, b + at, size, 0);
            if ((t->codec == X1_CODEC_HEVC || t->codec == X1_CODEC_AVC) && !t->nal_length) return 0;
            // Decoders that can't start without their configuration.
            if ((t->codec == X1_CODEC_OPUS || t->codec == X1_CODEC_FLAC || t->codec == X1_CODEC_ALAC) && !t->config_len) return 0;
            t->ok = t->codec && t->timescale > 0;
            return t->ok;
        }
        at += size;
    }
    return 0;
}


void mp4_frag_reset(Mp4Frag *f) {
    f->len = 0;
    f->scan = 0;
    f->count = f->next = 0;
    f->nholes = f->damaged = 0;
}

void mp4_frag_free(Mp4Frag *f) {
    free(f->buf);
    free(f->samples);
    memset(f, 0, sizeof *f);
}

static int push_sample(Mp4Frag *f, const Mp4Sample *s) {
    if (f->count == f->samples_cap) {
        int cap = f->samples_cap ? f->samples_cap * 2 : 256;
        Mp4Sample *n = realloc(f->samples, sizeof *n * (size_t)cap);
        if (!n) return 0;
        f->samples = n;
        f->samples_cap = cap;
    }
    f->samples[f->count++] = *s;
    return 1;
}

static int parse_traf(Mp4Frag *f, const Mp4Track *t, const uint8_t *b, int64_t n, int64_t moof_at) {
    uint32_t def_duration = t->trex_duration, def_size = t->trex_size, def_flags = t->trex_flags;
    int64_t base = moof_at, dts = f->next_dts;
    for (int64_t at = 0; at < n;) {
        int h;
        int64_t size = box(b + at, n - at, &h);
        if (size <= 0 || size > n - at) return 0;
        const uint8_t *type = b + at + 4, *body = b + at + h;
        if (is(type, "tfhd") && size - h >= 8) {
            uint32_t fl = be32(body) & 0xffffff;
            int p = 8;
            int fields = !!(fl & 2) + !!(fl & 8) + !!(fl & 16) + !!(fl & 32);
            if (p + (fl & 1 ? 8 : 0) + 4 * fields > size - h) return 0;
            if (fl & 0x01) { base = (int64_t)be64(body + p); p += 8; if (base < 0 || base > INT32_MAX) return 0; }
            if (fl & 0x02) p += 4;
            if (fl & 0x08) { def_duration = be32(body + p); p += 4; }
            if (fl & 0x10) { def_size = be32(body + p); p += 4; }
            if (fl & 0x20) { def_flags = be32(body + p); p += 4; }
        } else if (is(type, "tfdt") && size - h >= 8) {
            if (body[0] && size - h < 12) return 0;
            dts = body[0] == 1 ? (int64_t)be64(body + 4) : be32(body + 4);
            if (dts < 0 || dts > INT64_MAX / 2 || (dts + UINT32_MAX) / t->timescale >= INT64_MAX / 1000000) return 0;
        } else if (is(type, "trun") && size - h >= 8) {
            uint32_t fl = be32(body) & 0xffffff;
            if (body[0] > 1) return 0;
            uint32_t count = be32(body + 4);
            int p = 8;
            if (count > 65536 || f->count > 65536 - (int)count ||
                p + 4 * (!!(fl & 1) + !!(fl & 4)) > size - h) return 0;
            int64_t offset = base;
            if (fl & 0x001) { offset = base + (int32_t)be32(body + p); p += 4; }
            uint32_t first_flags = def_flags;
            int has_first = fl & 0x004;
            if (has_first) { first_flags = be32(body + p); p += 4; }
            int per = ((fl & 0x100) ? 4 : 0) + ((fl & 0x200) ? 4 : 0) + ((fl & 0x400) ? 4 : 0) + ((fl & 0x800) ? 4 : 0);
            if (p + (int64_t)per * count > size - h) return 0;
            for (uint32_t i = 0; i < count; i++) {
                Mp4Sample s = {def_size, i == 0 && has_first ? first_flags : def_flags, offset, dts, 0};
                uint32_t duration = def_duration;
                if (fl & 0x100) { duration = be32(body + p); p += 4; }
                if (fl & 0x200) { s.size = be32(body + p); p += 4; }
                if (fl & 0x400) { s.flags = be32(body + p); p += 4; if (i == 0 && has_first) s.flags = first_flags; }
                if (fl & 0x800) { s.cto = (int32_t)be32(body + p); p += 4; }
                if (offset < 0 || offset > (32 << 20) || s.size > (16 << 20) ||
                    dts > INT64_MAX / 2 || (dts + UINT32_MAX) / t->timescale >= INT64_MAX / 1000000 || !push_sample(f, &s)) return 0;
                offset += s.size;
                dts += duration;
            }
        }
        at += size;
    }
    f->next_dts = dts;
    return 1;
}

static int parse_moof(Mp4Frag *f, const Mp4Track *t, int64_t at, int64_t size, int header) {
    const uint8_t *b = f->buf + at + header;
    int64_t n = size - header;
    for (int64_t p = 0; p < n;) {
        int h;
        int64_t s = box(b + p, n - p, &h);
        if (s <= 0 || s > n - p) return 0;
        if (is(b + p + 4, "traf") && !parse_traf(f, t, b + p + h, s - h, at)) return 0;
        p += s;
    }
    return 1;
}

static void emit_sample(Mp4Frag *f, const Mp4Track *t, const Mp4Sample *s, Mp4SampleFn fn, void *ctx) {
    const uint8_t *data = f->buf + s->offset;
    int64_t pts = mp4_time_us(s->dts + s->cto, t->timescale);
    int key = !(s->flags & 0x10000);
    f->sample_size = s->size;
    if (t->codec == X1_CODEC_HEVC || t->codec == X1_CODEC_AVC) {
        if (t->codec == X1_CODEC_HEVC && key) {
            // Sync samples: IRAP NAL types 16..23. Some encoders flag every sample.
            key = 0;
            for (int64_t p = 0; p + t->nal_length < s->size;) {
                uint32_t len = 0;
                for (int i = 0; i < t->nal_length; i++) len = len << 8 | data[p + i];
                int type = (data[p + t->nal_length] >> 1) & 63;
                if (type < 32) { key = type >= 16 && type <= 23; break; }   // First VCL NAL decides.
                p += t->nal_length + (int64_t)len;
            }
        }
        int cap = (int)s->size + (key ? t->params_len : 0) + 64 * 4;
        uint8_t *out = malloc((size_t)cap);
        if (!out) return;
        int n = 0;
        if (key) { memcpy(out, t->params, (size_t)t->params_len); n = t->params_len; }
        for (int64_t p = 0; p + t->nal_length <= s->size;) {
            uint32_t len = 0;
            for (int i = 0; i < t->nal_length; i++) len = len << 8 | data[p + i];
            p += t->nal_length;
            if (len > s->size - p) break;
            if (n + 4 + (int)len > cap) {
                uint8_t *grown = realloc(out, (size_t)(cap = n + 4 + (int)len + 1024));
                if (!grown) break;
                out = grown;
            }
            out[n] = out[n + 1] = out[n + 2] = 0;
            out[n + 3] = 1;
            memcpy(out + n + 4, data + p, len);
            n += 4 + (int)len;
            p += len;
        }
        fn(ctx, out, n, pts, key);
        free(out);
    } else if (t->codec == X1_CODEC_AC4) {
        // ETSI TS 103 190-1 Annex G: sync frame for decoders and passthrough. The dac4, when
        // present, rides in front (X1C_CONFIG_MAGIC) for the player's channel label.
        int head = t->config_len ? 6 + t->config_len : 0;
        uint8_t *out = malloc((size_t)head + s->size + 7);
        if (!out) return;
        uint8_t *f = out + head;
        f[0] = 0xac; f[1] = 0x40; f[2] = 0xff; f[3] = 0xff;
        f[4] = (uint8_t)(s->size >> 16); f[5] = (uint8_t)(s->size >> 8); f[6] = (uint8_t)s->size;
        memcpy(f + 7, data, s->size);
        if (head) { memcpy(out, X1C_CONFIG_MAGIC, 4); out[4] = (uint8_t)(t->config_len >> 8); out[5] = (uint8_t)t->config_len;
                    memcpy(out + 6, t->config, (size_t)t->config_len); }
        fn(ctx, out, head + (int)s->size + 7, pts, 1);
        free(out);
    } else if ((t->codec == X1_CODEC_AV1 || t->codec == X1_CODEC_MPEG4) && key && t->params_len) {
        // The sequence headers in front, like HEVC's parameter sets, so a decoder can start here.
        uint8_t *out = malloc((size_t)t->params_len + s->size);
        if (!out) return;
        memcpy(out, t->params, (size_t)t->params_len);
        memcpy(out + t->params_len, data, s->size);
        fn(ctx, out, t->params_len + (int)s->size, pts, 1);
        free(out);
    } else if (!x1c_is_video(t->codec) && t->config_len) {
        uint8_t *out = malloc((size_t)(6 + t->config_len) + s->size);
        if (!out) return;
        int n = x1c_wrap(t->config, t->config_len, data, (int)s->size, out);
        fn(ctx, out, n, pts, 1);
        free(out);
    } else {
        fn(ctx, data, (int)s->size, pts, x1c_is_video(t->codec) ? key : 1);
    }
}

static int grow(Mp4Frag *f, int n) {
    if (n < 0 || n > (32 << 20) - f->len) return 0;
    if (f->len + n <= f->cap) return 1;
    int cap = f->cap ? f->cap : 1 << 20;
    while (cap < f->len + n) cap *= 2;
    uint8_t *b = realloc(f->buf, (size_t)cap);
    if (!b) return 0;
    f->buf = b;
    f->cap = cap;
    return 1;
}

int mp4_frag_gap(Mp4Frag *f, int n) {
    if (n <= 0) return 1;
    // Only bytes the parser has already stepped over (sample data inside an mdat whose
    // header arrived) can be lost harmlessly: the next box header must lie past the hole.
    if (f->nholes >= 16 || n > (16 << 20) || f->scan < (int64_t)f->len + n || !grow(f, n)) return 0;
    memset(f->buf + f->len, 0, (size_t)n);
    f->holes[f->nholes][0] = f->len;
    f->holes[f->nholes][1] = f->len + n;
    f->nholes++;
    f->len += n;
    return 1;
}

static int damaged(const Mp4Frag *f, const Mp4Sample *s) {
    for (int i = 0; i < f->nholes; i++)
        if (s->offset < f->holes[i][1] && s->offset + (int64_t)s->size > f->holes[i][0]) return 1;
    return 0;
}

void mp4_frag_feed(Mp4Frag *f, const Mp4Track *t, const uint8_t *data, int n, Mp4SampleFn fn, void *ctx) {
    if (!t->ok || t->timescale <= 0 || n < 0) return;
    if (n > 0) {
        if (!grow(f, n)) return;
        memcpy(f->buf + f->len, data, (size_t)n);
        f->len += n;
    }
    for (;;) {
        // Emit samples whose bytes have all arrived; skip the ones a hole cut into.
        while (f->next < f->count) {
            Mp4Sample *s = &f->samples[f->next];
            if (s->offset + s->size > f->len) return;
            if (damaged(f, s)) f->damaged++;
            else if (t->ok) emit_sample(f, t, s, fn, ctx);
            f->next++;
        }
        // Next box: a moof fills the sample table; anything else is skipped once whole.
        int h;
        if (f->scan < 0 || f->scan > f->len - 8) return;
        int64_t size = box(f->buf + f->scan, f->len - f->scan, &h);
        if (size > (32 << 20) - f->scan) return;
        if (size <= 0) return;
        if (is(f->buf + f->scan + 4, "mdat")) {
            f->scan += size;           // Samples inside are emitted by offset above.
            continue;
        }
        if (f->scan + size > f->len) return;
        if (is(f->buf + f->scan + 4, "moof")) {
            f->count = f->next = 0;
            // Only publish the sample table once all traf entries validate.
            int64_t previous_dts = f->next_dts;
            if (!parse_moof(f, t, f->scan, size, h)) {
                f->count = 0;
                f->next_dts = previous_dts;
                f->damaged++;
            }
        }
        f->scan += size;
    }
}
