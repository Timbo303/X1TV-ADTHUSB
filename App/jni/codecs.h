// SPDX-License-Identifier: GPL-2.0-only
// Every codec the box can decode, as broadcasts may carry it: MPEG-TS stream types and
// descriptors (ATSC 1.0, and DVB-style private streams), keyframes, AV1-in-TS start codes,
// and audio framing (MPEG audio, ADTS and LATM AAC, AC-3/E-AC-3, AC-4, DTS, Opus).
// Header only (like bitrate.h): engine.c and mp4.c include it, and builds that copy App/jni
// need no new source file.
#ifndef X1_CODECS_H
#define X1_CODECS_H
#include <stdint.h>
#include <string.h>
#include "engine.h"

#define X1C_UNUSED __attribute__((unused))

// Stream types resolved from descriptors (private PES 0x06 and friends) are stored as
// X1C_PRIVATE | codec, so channel lists keep them like any MPEG stream type.
#define X1C_PRIVATE 0x100

// A unit whose decoder needs out-of-band configuration (Opus head, FLAC STREAMINFO, ALAC
// cookie, AAC AudioSpecificConfig without ADTS) starts with "X1CF", a 16-bit length and the
// configuration; the player strips it. Self-describing streams are passed as they are.
#define X1C_CONFIG_MAGIC "X1CF"

static X1C_UNUSED int x1c_is_video(int codec) {
    switch (codec) {
    case X1_CODEC_MPEG2: case X1_CODEC_AVC: case X1_CODEC_HEVC: case X1_CODEC_MPEG4: case X1_CODEC_AV1:
    case X1_CODEC_VP9: case X1_CODEC_VC1: case X1_CODEC_AVS: case X1_CODEC_AVS2: return 1;
    default: return 0;
    }
}

static X1C_UNUSED int x1c_codec_for(int stream_type, int video) {
    int c;
    if (stream_type & X1C_PRIVATE) c = stream_type & 0xff;
    else switch (stream_type) {
    case 0x01: case 0x02: c = X1_CODEC_MPEG2; break;      // MPEG-1 video decodes on the MPEG-1/2 decoder
    case 0x10: c = X1_CODEC_MPEG4; break;                   // MPEG-4 Part 2 visual
    case 0x1b: c = X1_CODEC_AVC; break;
    case 0x24: c = X1_CODEC_HEVC; break;
    case 0xea: c = X1_CODEC_VC1; break;                     // SMPTE RP 227
    case 0x42: c = X1_CODEC_AVS; break;
    case 0xd2: c = X1_CODEC_AVS2; break;
    case 0x03: case 0x04: c = X1_CODEC_MPA; break;          // MPEG-1/2 audio layers I-III
    case 0x0f: case 0x11: c = X1_CODEC_AAC; break;          // ADTS, LATM/LOAS
    case 0x81: c = X1_CODEC_AC3; break;
    case 0x87: c = X1_CODEC_EAC3; break;
    default: return 0;
    }
    return x1c_is_video(c) == video ? c : 0;
}

static X1C_UNUSED int x1c_fourcc(const uint8_t *b, const char *s) { return !memcmp(b, s, 4); }

// An elementary stream's type, with private streams (0x06, and 0x80+ user private) resolved
// by their descriptors (DVB EN 300 468, ATSC A/52, ETSI TS 103 190, AOM AV1-in-TS, Opus-in-TS).
// *opus_cc: the Opus channel_config_code, when one is given.
static X1C_UNUSED int x1c_es_type(int type, const uint8_t *d, int len, int *opus_cc) {
    if (type != 0x06 && type != 0x80 && type != 0xea && type != 0x82 && type != 0x83 && type != 0x84 && type != 0x85
            && type != 0x88 && type != 0x89) return type;
    int found = 0;
    for (int i = 0; i + 2 <= len;) {
        int tag = d[i], l = d[i + 1];
        const uint8_t *b = d + i + 2;
        if (i + 2 + l > len) break;
        if (tag == 0x05 && l >= 4) {                          // registration
            if (x1c_fourcc(b, "AC-3")) found = X1_CODEC_AC3;
            else if (x1c_fourcc(b, "EAC3")) found = X1_CODEC_EAC3;
            else if (x1c_fourcc(b, "AC-4")) found = X1_CODEC_AC4;
            else if (x1c_fourcc(b, "DTS1") || x1c_fourcc(b, "DTS2") || x1c_fourcc(b, "DTS3")) found = X1_CODEC_DTS;
            else if (x1c_fourcc(b, "Opus")) found = X1_CODEC_OPUS;
            else if (x1c_fourcc(b, "AV01")) found = X1_CODEC_AV1;
            else if (x1c_fourcc(b, "VC-1")) found = X1_CODEC_VC1;
            else if (x1c_fourcc(b, "HEVC")) found = X1_CODEC_HEVC;
        } else if (tag == 0x6a && !found) found = X1_CODEC_AC3;      // DVB AC-3
        else if (tag == 0x7a && !found) found = X1_CODEC_EAC3;      // DVB enhanced AC-3
        else if (tag == 0x7b && !found) found = X1_CODEC_DTS;       // DVB DTS
        else if (tag == 0x7f && l >= 1) {                           // DVB extension descriptor
            if (b[0] == 0x15 && !found) found = X1_CODEC_AC4;
            else if (b[0] == 0x0e && !found) found = X1_CODEC_DTS;  // DTS-HD
            else if (b[0] == 0x80 && l >= 2) { if (opus_cc) *opus_cc = b[1]; if (!found) found = X1_CODEC_OPUS; }
        }
        i += 2 + l;
    }
    if (found) return X1C_PRIVATE | found;
    return type == 0xea ? 0xea : type == 0x06 ? 0x06 : type;   // 0xea alone: VC-1 (x1c_codec_for)
}

// ------------------------------------------------------------- Video ----

// The unit can start a decoder: it carries the sequence-level headers.
static X1C_UNUSED int x1c_video_key(int codec, const uint8_t *b, int n) {
    if (codec == X1_CODEC_AV1) {                 // Low-overhead OBUs (after x1c_av1_ts)
        for (int at = 0; at < n;) {
            int h = b[at], type = (h >> 3) & 15, ext = (h >> 2) & 1, has = (h >> 1) & 1;
            if (type == 1) return 1;             // OBU_SEQUENCE_HEADER
            if (!has) return 0;
            int p = at + 1 + ext;
            uint64_t size = 0;
            for (int i = 0; i < 8 && p < n; i++) { size |= (uint64_t)(b[p] & 0x7f) << (7 * i); if (!(b[p++] & 0x80)) break; }
            if (size > (uint64_t)(n - p)) return 0;
            at = p + (int)size;
        }
        return 0;
    }
    if (codec == X1_CODEC_VP9)                   // frame marker; profile 0-2: show_existing_frame 0, frame_type 0 (key)
        return n > 0 && (b[0] & 0xc0) == 0x80 && ((b[0] >> 4) & 3) != 3 && !((b[0] >> 3) & 1) && !((b[0] >> 2) & 1);
    for (int i = 0; i + 4 < n; i++) {
        if (b[i] || b[i + 1] || b[i + 2] != 1) continue;
        uint8_t c = b[i + 3];
        switch (codec) {
        case X1_CODEC_MPEG2: if (c == 0xb3) return 1; if (c == 0x00) return 0; break;   // picture before a sequence header
        case X1_CODEC_AVC: if ((c & 31) == 7 || (c & 31) == 5) return 1; break;
        case X1_CODEC_HEVC: { int t = (c >> 1) & 63; if (t == 32 || t == 19 || t == 20) return 1; break; }
        case X1_CODEC_MPEG4:                        // VOS/VOL headers, or an I-VOP
            if (c == 0xb0 || (c >= 0x20 && c <= 0x2f)) return 1;
            if (c == 0xb6) return i + 4 < n && (b[i + 4] >> 6) == 0;
            break;
        case X1_CODEC_VC1: if (c == 0x0f) return 1; if (c == 0x0d) return 0; break;   // sequence header / frame
        case X1_CODEC_AVS: case X1_CODEC_AVS2: if (c == 0xb0) return 1; if (c == 0xb6) return 0; break;
        }
    }
    return 0;
}

// MPEG-4 Part 2: the VOS..VOL headers at the front of a unit (before its first VOP), so they
// can be put in front of later I-VOPs when the broadcast sends them only now and then.
static X1C_UNUSED int x1c_mpeg4_config(const uint8_t *b, int n) {
    int seen = 0;
    for (int i = 0; i + 4 < n; i++) {
        if (b[i] || b[i + 1] || b[i + 2] != 1) continue;
        if (b[i + 3] == 0xb6 || b[i + 3] == 0xb3) return seen ? i : 0;   // VOP or GOV: headers end here
        if (b[i + 3] >= 0x20 && b[i + 3] <= 0x2f) seen = 1;
    }
    return 0;
}

static X1C_UNUSED int x1c_leb128(uint8_t *o, uint64_t v) {
    int n = 0;
    do { uint8_t c = v & 0x7f; v >>= 7; o[n++] = c | (v ? 0x80 : 0); } while (v);
    return n;
}

// AV1 in MPEG-2 TS (AOM): each OBU follows a 00 00 01 start code, with emulation prevention
// bytes, and may leave out its size. Decoders take the low-overhead format: sizes in, no start
// codes, no emulation prevention. Returns the bytes written to out (cap >= n + 16 * OBUs).
// Some muxers put low-overhead OBUs (each with its size) straight into the PES, no start codes.
// True when the whole payload is such a chain, starting with a temporal delimiter.
static X1C_UNUSED int x1c_av1_plain(const uint8_t *in, int n) {
    if (n < 2 || in[0] != 0x12 || in[1] != 0) return 0;          // temporal delimiter, size 0
    int i = 0;
    while (i < n) {
        int h = in[i];
        if ((h & 0x81) || !(h & 2)) return 0;                      // forbidden/reserved bit, or no size
        int p = i + 1 + ((h >> 2) & 1), k = 0;
        uint64_t size = 0;
        for (;;) {
            if (p >= n || k >= 8) return 0;
            uint8_t c = in[p++];
            size |= (uint64_t)(c & 0x7f) << (7 * k++);
            if (!(c & 0x80)) break;
        }
        if (size > (uint64_t)(n - p)) return 0;
        i = p + (int)size;
    }
    return i == n;
}

static X1C_UNUSED int x1c_av1_ts(const uint8_t *in, int n, uint8_t *out, int cap) {
    int o = 0, i = 0;
    if (x1c_av1_plain(in, n)) {
        if (n > cap) return 0;
        memcpy(out, in, (size_t)n);
        return n;
    }
    while (i + 3 <= n && !(in[i] == 0 && in[i + 1] == 0 && in[i + 2] == 1)) i++;
    while (i + 3 <= n) {
        int start = i + 3, end = start;
        while (end + 3 <= n && !(in[end] == 0 && in[end + 1] == 0 && in[end + 2] == 1)) end++;
        if (end + 3 > n) end = n;
        // Unescape into out (past room for a header and size), then frame it.
        uint8_t tmp_hdr[2];
        int len = 0, zeros = 0;
        int body = o + 12;                      // leave room for header + leb128
        if (body + (end - start) > cap) return o;
        for (int k = start; k < end; k++) {
            uint8_t c = in[k];
            if (zeros >= 2 && c == 3) { zeros = 0; continue; }
            out[body + len++] = c;
            zeros = c == 0 ? zeros + 1 : 0;
        }
        if (len >= 1) {
            int h = out[body], ext = (h >> 2) & 1, has = (h >> 1) & 1, head = 1 + ext;
            if (len < head) break;
            memcpy(tmp_hdr, out + body, (size_t)head);
            if (has) {
                // Its own size says where it ends (zero bytes after it are stuffing).
                int p = head, k = 0;
                uint64_t size = 0;
                while (p < len && k < 8) { size |= (uint64_t)(out[body + p] & 0x7f) << (7 * k++); if (!(out[body + p++] & 0x80)) break; }
                if (size <= (uint64_t)(len - p)) len = p + (int)size;
                memmove(out + o, out + body, (size_t)len);
                o += len;
            } else {
                while (len > head && out[body + len - 1] == 0) len--;   // stuffing before the next start code
                uint8_t size[10];
                int sl = x1c_leb128(size, (uint64_t)(len - head));
                tmp_hdr[0] = (uint8_t)(h | 2);
                memmove(out + o + head + sl, out + body + head, (size_t)(len - head));
                memcpy(out + o, tmp_hdr, (size_t)head);
                memcpy(out + o + head, size, (size_t)sl);
                o += head + sl + (len - head);
            }
        }
        i = end;
    }
    return o;
}

// ------------------------------------------------------------- Audio ----

static const int x1c_aac_rates[16] = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
                                      16000, 12000, 11025, 8000, 7350, 0, 0, 0};

static X1C_UNUSED int x1c_mpa_frame(const uint8_t *b, int n, int *samples, int *rate) {
    if (n < 4 || b[0] != 0xff || (b[1] & 0xe0) != 0xe0) return 0;
    int version = (b[1] >> 3) & 3, layer = (b[1] >> 1) & 3, bri = b[2] >> 4, sri = (b[2] >> 2) & 3, pad = (b[2] >> 1) & 1;
    if (version == 1 || layer == 0 || bri == 0 || bri == 15 || sri == 3) return 0;
    static const int base[3] = {44100, 48000, 32000};
    int r = base[sri] >> (version == 3 ? 0 : version == 2 ? 1 : 2);   // 3: MPEG-1, 2: MPEG-2, 0: MPEG-2.5
    static const short l1[15] = {0,32,64,96,128,160,192,224,256,288,320,352,384,416,448};
    static const short l2[15] = {0,32,48,56,64,80,96,112,128,160,192,224,256,320,384};
    static const short l3[15] = {0,32,40,48,56,64,80,96,112,128,160,192,224,256,320};
    static const short lsf1[15] = {0,32,48,56,64,80,96,112,128,144,160,176,192,224,256};
    static const short lsf23[15] = {0,8,16,24,32,40,48,56,64,80,96,112,128,144,160};
    int mpeg1 = version == 3, kbps = layer == 3 ? (mpeg1 ? l1[bri] : lsf1[bri])
                                 : layer == 2 ? (mpeg1 ? l2[bri] : lsf23[bri]) : (mpeg1 ? l3[bri] : lsf23[bri]);
    int bytes, s;
    if (layer == 3) { s = 384; bytes = (12 * kbps * 1000 / r + pad) * 4; }
    else if (layer == 2 || mpeg1) { s = 1152; bytes = 144 * kbps * 1000 / r + pad; }
    else { s = 576; bytes = 72 * kbps * 1000 / r + pad; }
    *samples = s;
    *rate = r;
    return bytes;
}

static X1C_UNUSED int x1c_dts_frame(const uint8_t *b, int n, int *samples, int *rate) {
    // Core (big-endian 14/16-bit word sync 7FFE8001), optionally followed by an
    // extension substream (DTS-HD: 64582025); both go out as one frame.
    if (n < 15) return 0;
    if (b[0] != 0x7f || b[1] != 0xfe || b[2] != 0x80 || b[3] != 0x01) return 0;
    int nblks = ((b[4] & 1) << 6) | (b[5] >> 2);
    int fsize = (((b[5] & 3) << 12) | (b[6] << 4) | (b[7] >> 4)) + 1;
    int sfreq = (b[8] >> 2) & 15;
    static const int rates[16] = {0, 8000, 16000, 32000, 0, 0, 11025, 22050, 44100, 0, 0, 12000, 24000, 48000, 0, 0};
    if (fsize < 96 || !rates[sfreq] || nblks < 5) return 0;
    *samples = (nblks + 1) * 32;
    *rate = rates[sfreq];
    int total = fsize;
    if (n >= fsize + 12 && b[fsize] == 0x64 && b[fsize + 1] == 0x58 && b[fsize + 2] == 0x20 && b[fsize + 3] == 0x25) {
        // UserDefinedBits(8), nExtSSIndex(2), bHeaderSizeType(1), header size, frame size - 1.
        uint64_t bits = 0;
        for (int i = 0; i < 6; i++) bits = bits << 8 | b[fsize + 4 + i];
        int big = (int)((bits >> 37) & 1), hs = big ? 12 : 8, fs = big ? 20 : 16;
        uint32_t ext = (uint32_t)((bits >> (37 - hs - fs)) & ((1u << fs) - 1)) + 1;
        if (ext > 16 && ext <= (uint32_t)(n - fsize)) total += (int)ext;
    }
    return total;
}

// AC-4 sync frame (ETSI TS 103 190-1 Annex G): AC40 (no CRC) or AC41 (CRC).
static X1C_UNUSED int x1c_ac4_frame(const uint8_t *b, int n, int *samples, int *rate) {
    if (n < 7 || b[0] != 0xac || (b[1] != 0x40 && b[1] != 0x41)) return 0;
    int size = (b[2] << 8) | b[3], head = 4;
    if (size == 0xffff) { size = (b[4] << 16) | (b[5] << 8) | b[6]; head = 7; }
    *samples = 1602;                             // 29.97 frames/s at 48 kHz, as US broadcasts run
    *rate = 48000;
    return head + size + (b[1] == 0x41 ? 2 : 0);
}

// Opus packet duration in 48 kHz samples (RFC 6716 3.1), 0 if malformed.
static X1C_UNUSED int x1c_opus_samples(const uint8_t *p, int n) {
    if (n < 1) return 0;
    int config = p[0] >> 3, code = p[0] & 3, frame;
    if (config < 12) frame = (int[]){480, 960, 1920, 2880}[config & 3];
    else if (config < 16) frame = (config & 1) ? 960 : 480;
    else frame = (int[]){120, 240, 480, 960}[config & 3];
    int count = code == 0 ? 1 : code < 3 ? 2 : n >= 2 ? (p[1] & 63) : 0;
    return frame * count;
}

// Opus in MPEG-TS: each access unit has a control header (0x7FE0 | flags, size, trims).
// Returns the whole unit's bytes and sets the Opus packet inside it.
static X1C_UNUSED int x1c_opus_ts(const uint8_t *b, int n, int *payload, int *payload_len) {
    if (n < 3 || b[0] != 0x7f || (b[1] & 0xe0) != 0xe0) return 0;
    int start_trim = (b[1] >> 4) & 1, end_trim = (b[1] >> 3) & 1, ext = (b[1] >> 2) & 1;
    int at = 2, size = 0;
    while (at < n) { size += b[at]; if (b[at++] != 0xff) break; }
    if (start_trim) at += 2;
    if (end_trim) at += 2;
    if (ext) { if (at >= n) return 0; at += 1 + b[at]; }
    if (at > n || size <= 0) return 0;
    *payload = at;
    *payload_len = size;
    return at + size;
}

// OpusHead (RFC 7845) for an Opus-in-TS channel_config_code (0x00 dual mono, 0x01..0x08).
static X1C_UNUSED int x1c_opus_head(int code, uint8_t *o) {
    static const uint8_t streams[9][2] = {{2,0},{1,0},{1,1},{2,1},{2,2},{3,2},{4,2},{4,3},{5,3}};
    static const uint8_t maps[9][8] = {{0,1},{0},{0,1},{0,2,1},{0,1,2,3},{0,4,1,2,3},{0,4,1,2,3,5},{0,4,1,2,3,5,6},{0,6,1,2,3,4,5,7}};
    if (code < 0 || code > 8) code = 2;
    int channels = code == 0 ? 2 : code, family = code == 0 ? 255 : channels > 2 ? 1 : 0;
    memcpy(o, "OpusHead", 8);
    o[8] = 1; o[9] = (uint8_t)channels;
    o[10] = o[11] = 0;                                          // pre-skip
    o[12] = 0x80; o[13] = 0xbb; o[14] = 0; o[15] = 0;           // 48000, little endian
    o[16] = o[17] = 0;                                          // output gain
    o[18] = (uint8_t)family;
    if (!family) return 19;
    o[19] = streams[code][0]; o[20] = streams[code][1];
    memcpy(o + 21, maps[code], (size_t)channels);
    return 21 + channels;
}

// LATM/LOAS AAC (ISO 14496-3 1.7): the AudioSpecificConfig and raw frames inside it.
typedef struct { const uint8_t *b; int n, pos; } X1Bits;
static X1C_UNUSED uint32_t x1c_bits(X1Bits *r, int count) {
    uint32_t v = 0;
    for (int i = 0; i < count; i++) {
        int byte = r->pos >> 3;
        v = v << 1 | (byte < r->n ? (r->b[byte] >> (7 - (r->pos & 7))) & 1 : 0);
        r->pos++;
    }
    return v;
}

static X1C_UNUSED int x1c_aot(X1Bits *r) { int t = (int)x1c_bits(r, 5); return t == 31 ? 32 + (int)x1c_bits(r, 6) : t; }

// Steps over an AudioSpecificConfig; 0 if it has parts not followed here.
static X1C_UNUSED int x1c_asc_skip(X1Bits *r) {
    int aot = x1c_aot(r);
    if (x1c_bits(r, 4) == 15) x1c_bits(r, 24);
    int channels = (int)x1c_bits(r, 4);
    if (aot == 5 || aot == 29) {
        if (x1c_bits(r, 4) == 15) x1c_bits(r, 24);
        aot = x1c_aot(r);
    }
    switch (aot) {
    case 1: case 2: case 3: case 4: case 6: case 7: case 17: case 19: case 20: case 21: case 22: case 23: {
        x1c_bits(r, 1);                                         // frameLengthFlag
        if (x1c_bits(r, 1)) x1c_bits(r, 14);                    // dependsOnCoreCoder
        int ext = (int)x1c_bits(r, 1);
        if (!channels) return 0;                                // program_config_element: not followed
        if (aot == 6 || aot == 20) x1c_bits(r, 3);
        if (ext) {
            if (aot == 22) x1c_bits(r, 16);
            if (aot == 17 || aot == 19 || aot == 20 || aot == 23) x1c_bits(r, 3);
            x1c_bits(r, 1);
        }
        return 1;
    }
    default: return 0;
    }
}

static X1C_UNUSED void x1c_copy_bits(X1Bits *r, int count, uint8_t *o) {
    memset(o, 0, (size_t)((count + 7) / 8));
    for (int i = 0; i < count; i++) if (x1c_bits(r, 1)) o[i >> 3] |= (uint8_t)(0x80 >> (i & 7));
}

static X1C_UNUSED uint32_t x1c_latm_value(X1Bits *r) {
    int bytes = (int)x1c_bits(r, 2) + 1;
    return x1c_bits(r, 8 * bytes);
}

typedef struct {
    uint8_t asc[64];
    int asc_len, ok, mux_version;
} X1Latm;

// One LOAS frame (sync 0x2B7 + 13-bit length). Returns its bytes, or 0 if not a frame here.
static X1C_UNUSED int x1c_loas_frame(const uint8_t *b, int n) {
    if (n < 3 || b[0] != 0x56 || (b[1] & 0xe0) != 0xe0) return 0;
    return 3 + (((b[1] & 0x1f) << 8) | b[2]);
}

// Unpacks an AudioMuxElement: calls out for each raw AAC frame. Handles the broadcast layout
// (one program, one layer, frameLengthType 0); anything else is skipped.
typedef void (*X1LatmOut)(void *ctx, const uint8_t *frame, int n);
static X1C_UNUSED void x1c_latm(X1Latm *st, const uint8_t *b, int n, X1LatmOut fn, void *ctx) {
    X1Bits r = {b + 3, n - 3, 0};
    if (!x1c_bits(&r, 1)) {                                     // !useSameStreamMux: StreamMuxConfig
        int version = (int)x1c_bits(&r, 1), version_a = version ? (int)x1c_bits(&r, 1) : 0;
        if (version_a) { st->ok = 0; return; }
        if (version) x1c_latm_value(&r);
        int same_framing = (int)x1c_bits(&r, 1);
        x1c_bits(&r, 6);                                        // numSubFrames (frames come one per element here)
        if (x1c_bits(&r, 4) != 0 || x1c_bits(&r, 3) != 0 || !same_framing) { st->ok = 0; return; }
        int asc_bits;
        if (version) {
            asc_bits = (int)x1c_latm_value(&r);
            if (asc_bits <= 0 || asc_bits > 8 * (int)sizeof st->asc) { st->ok = 0; return; }
        } else {
            X1Bits probe = r;
            if (!x1c_asc_skip(&probe)) { st->ok = 0; return; }
            asc_bits = probe.pos - r.pos;
        }
        x1c_copy_bits(&r, asc_bits, st->asc);
        st->asc_len = (asc_bits + 7) / 8;
        if (x1c_bits(&r, 3) != 0) { st->ok = 0; return; }   // frameLengthType 0 only
        x1c_bits(&r, 8);                                        // latmBufferFullness
        if (x1c_bits(&r, 1)) {                                  // otherDataPresent
            if (version) x1c_latm_value(&r);
            else { int esc; do { esc = (int)x1c_bits(&r, 1); x1c_bits(&r, 8); } while (esc); }
        }
        if (x1c_bits(&r, 1)) x1c_bits(&r, 8);                   // crc
        st->ok = 1;
        st->mux_version = version;
    }
    if (!st->ok) return;
    int len = 0, t;
    do { t = (int)x1c_bits(&r, 8); len += t; } while (t == 255 && r.pos < 8 * r.n);
    if (len <= 0 || r.pos + 8 * len > 8 * r.n) return;
    uint8_t frame[8192];
    if (len > (int)sizeof frame) return;
    x1c_copy_bits(&r, 8 * len, frame);
    if (fn) fn(ctx, frame, len);
}

// Puts a configuration in front of a unit (see X1C_CONFIG_MAGIC). out: cap >= 6 + cfg + n.
static X1C_UNUSED int x1c_wrap(const uint8_t *cfg, int cfg_len, const uint8_t *data, int n, uint8_t *out) {
    memcpy(out, X1C_CONFIG_MAGIC, 4);
    out[4] = (uint8_t)(cfg_len >> 8);
    out[5] = (uint8_t)cfg_len;
    memcpy(out + 6, cfg, (size_t)cfg_len);
    memcpy(out + 6 + cfg_len, data, (size_t)n);
    return 6 + cfg_len + n;
}
#endif
