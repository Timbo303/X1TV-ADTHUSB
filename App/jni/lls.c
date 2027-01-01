// SPDX-License-Identifier: GPL-2.0-only
// ALP-div-TS framing follows Broadcast Data Capacity/HDTVMateALP.swift.
#include "lls.h"
#include <stdlib.h>
#include <string.h>
#include <zlib.h>

void lls_reset(LlsScan *s) {
    s->pending_len = s->synced = s->alp_len = s->active = 0;
    s->slt_found = s->slt_len = 0;
    s->slt[0] = 0;
}

static int inflate_gzip(const uint8_t *in, int size, char *out, int cap) {
    z_stream z;
    memset(&z, 0, sizeof z);
    if (inflateInit2(&z, 16 + MAX_WBITS) != Z_OK) return -1;
    z.next_in = (Bytef *)in;
    z.avail_in = (uInt)size;
    z.next_out = (Bytef *)out;
    z.avail_out = (uInt)(cap - 1);
    int r = inflate(&z, Z_FINISH);
    int n = (int)z.total_out;
    inflateEnd(&z);
    if (r != Z_STREAM_END) return -1;
    out[n] = 0;
    return n;
}

static void one_table(LlsScan *s, int id, int version, const uint8_t *body, int n) {
    static char text[65536];
    int len = inflate_gzip(body, n, text, sizeof text);
    if (len <= 0) return;
    if (id == 0x01) {
        if (len != s->slt_len || memcmp(text, s->slt, (size_t)len)) {
            memcpy(s->slt, text, (size_t)len + 1);
            s->slt_len = len;
            s->slt_version++;
        }
        s->slt_found = 1;
    }
    if (s->table) s->table(s->ctx, id, version, text, len);
}

static void lls_table(LlsScan *s, const uint8_t *u, int n) {
    if (n < 5) return;
    if (u[0] == 0xfe) {                 // SignedMultiTable (signature not verified)
        int count = u[4], at = 5;
        for (int i = 0; i < count && at + 4 <= n; i++) {
            int id = u[at], version = u[at + 1], len = (u[at + 2] << 8) | u[at + 3];
            if (at + 4 + len > n) break;
            one_table(s, id, version, u + at + 4, len);
            at += 4 + len;
        }
    } else {
        one_table(s, u[0], u[3], u + 4, n - 4);
    }
}

static void ip_packet(LlsScan *s, const uint8_t *ip, int n) {
    if (n < 28 || ip[0] >> 4 != 4 || ip[9] != 17) return;
    int ihl = (ip[0] & 15) * 4;
    if (n < ihl + 8) return;
    int port = (ip[ihl + 2] << 8) | ip[ihl + 3];
    if (ip[16] == 224 && ip[17] == 0 && ip[18] == 23 && ip[19] == 60 && port == 4937)
        lls_table(s, ip + ihl + 8, n - ihl - 8);
    else if (s->udp)
        s->udp(s->ctx, ip, n);
}

static void drain(LlsScan *s) {
    while (s->alp_len >= 2) {
        const uint8_t *b = s->alp;
        int type = b[0] >> 5, pc = b[0] & 0x10, mode = b[0] & 0x08;
        int length = ((b[0] & 7) << 8) | b[1], header = 2;
        if (pc || mode) {
            if (s->alp_len < 3) return;
            int extra = b[2];
            header = 3;
            if (!pc) length |= (extra >> 3) << 11;
            if (pc && mode) {
                length |= (extra >> 4) << 11;
                header += (((extra >> 1) & 7) + 1) * 12 / 8 + ((((extra >> 1) & 7) + 1) * 12 % 8 ? 1 : 0);
                if (extra & 1) header += 1;
            } else {
                if (extra & 2) header += 1;
                if (extra & 1) {
                    if (s->alp_len < header + 2) return;
                    header += 2 + b[header + 1] + 1;
                }
            }
        }
        if (type == 4) header += 5;
        if (type == 6) header += 2;
        int total = header + length;
        if (total > (int)sizeof s->alp - 64) { s->active = 0; s->alp_len = 0; return; }
        if (s->alp_len < total) return;
        if (type == 0 && !pc) ip_packet(s, b + header, length);
        memmove(s->alp, s->alp + total, (size_t)(s->alp_len - total));
        s->alp_len -= total;
    }
}

static void append(LlsScan *s, const uint8_t *d, int n) {
    if (s->alp_len + n > (int)sizeof s->alp - 64) { s->active = 0; s->alp_len = 0; return; }
    memcpy(s->alp + s->alp_len, d, (size_t)n);
    s->alp_len += n;
    drain(s);
}

static void wrapper(LlsScan *s, const uint8_t *p) {
    if (p[1] & 0x80) { s->active = 0; s->alp_len = 0; return; }
    int pid = ((p[1] & 31) << 8) | p[2];
    if (pid == 8191) return;
    if (p[1] & 0x40) {
        int pointer = p[3];
        if (pointer > 184) { s->active = 0; s->alp_len = 0; return; }
        if (s->active) append(s, p + 4, pointer);
        s->alp_len = 0;
        s->active = 1;
        append(s, p + 4 + pointer, 184 - pointer);
    } else if (s->active) {
        append(s, p + 3, 185);
    }
}

void lls_feed(LlsScan *s, const uint8_t *d, int n) {
    while (n > 0) {
        int take = (int)sizeof s->pending - s->pending_len;
        if (take > n) take = n;
        memcpy(s->pending + s->pending_len, d, (size_t)take);
        s->pending_len += take;
        d += take;
        n -= take;
        int at = 0;
        while (s->pending_len - at >= 188) {
            if (!s->synced) {
                if (s->pending_len - at < 376) break;
                if (s->pending[at] != 0x47 || s->pending[at + 188] != 0x47) { at++; s->active = 0; continue; }
                s->synced = 1;
            }
            if (s->pending[at] != 0x47) { s->synced = 0; s->active = 0; continue; }
            wrapper(s, s->pending + at);
            at += 188;
        }
        memmove(s->pending, s->pending + at, (size_t)(s->pending_len - at));
        s->pending_len -= at;
    }
}

void lls_alp_feed(LlsScan *s, const uint8_t *d, int n) {
    s->active = 1;
    while (n > 0) {
        int space = (int)sizeof s->alp - 128 - s->alp_len;
        if (space <= 0) { s->alp_len = 0; space = (int)sizeof s->alp - 128; }
        int take = n < space ? n : space;
        append(s, d, take);
        d += take;
        n -= take;
    }
}


static const char *attr(const char *tag, const char *end, const char *name, char *out, int cap) {
    size_t len = strlen(name);
    for (const char *p = tag; p && p < end; p++) {
        p = strstr(p, name);
        if (!p || p >= end) return NULL;
        if ((p == tag || p[-1] == ' ' || p[-1] == '\n' || p[-1] == '\t') && p[len] == '=' && p[len + 1] == '"') {
            const char *v = p + len + 2, *q = strchr(v, '"');
            if (!q || q > end) return NULL;
            int n = (int)(q - v) < cap - 1 ? (int)(q - v) : cap - 1;
            memcpy(out, v, (size_t)n);
            out[n] = 0;
            return out;
        }
    }
    return NULL;
}

int lls_programs(LlsScan *s, X1Program *out, int max, int *bsid) {
    *bsid = -1;
    if (!s->slt_found) return 0;
    char v[64];
    const char *slt = strstr(s->slt, "<SLT");
    if (slt) {
        const char *end = strchr(slt, '>');
        if (end && attr(slt, end, "bsid", v, sizeof v)) *bsid = atoi(v);
    }
    int n = 0;
    for (const char *p = s->slt; (p = strstr(p, "<Service")) && n < max; p++) {
        if (p[8] != ' ' && p[8] != '\n' && p[8] != '\t') continue;
        const char *end = strchr(p, '>');
        if (!end) break;
        X1Program *x = &out[n];
        memset(x, 0, sizeof *x);
        if (attr(p, end, "serviceId", v, sizeof v)) x->number = atoi(v);
        if (attr(p, end, "majorChannelNo", v, sizeof v)) x->major = atoi(v);
        if (attr(p, end, "minorChannelNo", v, sizeof v)) x->minor = atoi(v);
        if (attr(p, end, "serviceCategory", v, sizeof v)) x->service_type = atoi(v);
        if (attr(p, end, "hidden", v, sizeof v)) x->hidden = !strcmp(v, "true");
        if (attr(p, end, "protected", v, sizeof v))
            x->access_controlled = !strcmp(v, "true") || !strcmp(v, "1");
        attr(p, end, "shortServiceName", x->name, sizeof x->name);
        if (x->number) n++;
        p = end;
    }
    return n;
}
