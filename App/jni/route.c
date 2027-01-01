// SPDX-License-Identifier: GPL-2.0-only
// LCT parsing follows Broadcast Data Capacity/ATSC3RoutePipeline.swift.
#include "route.h"
#include "engine.h"
#include "mp4.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <time.h>
#include <zlib.h>
#include <android/log.h>

#define HEADERS_CODEC(t) ((t).codec)

#define MAX_SERVICES 24
#define MAX_OBJECTS 48
#define MAX_FDT 768
#define MAX_SEEN 1024
#define MAX_RANGES 32
#define MAX_OBJECT_BYTES (8 << 20)

typedef struct {
    uint32_t ip;
    int port, tsi;
    uint32_t init_toi;
    int configured, have_init;
    Mp4Track track;
    uint8_t *init;
    int init_len, init_cap;
    Mp4Frag frag;
    uint32_t toi;
    int active;
    uint32_t expect;
    char rep[48];
} Media;

typedef struct { uint32_t ip; int port, tsi; } Flow;

#define MAX_ROUTES 12

typedef struct {
    int id, category, is_protected, hidden, flags;
    uint32_t sls_ip;
    int sls_port;
    Media video, audio, text;
    Flow realtime[12];             // Other real-time LCT channels (more audio, captions): not files.
    int realtime_count;
    // Every audio and caption route the S-TSID lists, and what the MPD says about each.
    struct { uint32_t ip; int port, tsi; uint32_t init; int text; char rep[48]; } routes[MAX_ROUTES];
    int route_count, audio_pick, text_pick;   // picks: TSIs the viewer chose (0 = first / none)
    struct { char rep[48], lang[4]; int kind, codec, text; } reps[MAX_ROUTES];
    int rep_count;
} Service;

typedef struct {
    uint32_t ip, toi;
    int port, tsi, used, closed;
    int64_t length;               // -1 unknown
    uint8_t *buf;
    int cap, extent;
    int ranges[MAX_RANGES][2], nranges;
    uint64_t touched;
} Object;

typedef struct {
    uint32_t ip, toi;
    int port, tsi, gzip, service;
    int64_t length;
    char name[96], type[80];
} FdtEntry;

typedef struct { uint32_t key, crc; time_t last_sent; } Seen;

// What a multiplex's services looked like when we left it: S-TSID media mappings and
// parsed init segments. Restored on return so media starts at the first segment
// boundary instead of after the SLS and init-segment carousels (~2-3 s on RF 16).
#define MAX_MEMOS 6
typedef struct {
    int hz, count;
    uint64_t used;
    Service services[MAX_SERVICES];
} Memo;

struct A3 {
    A3Callbacks cb;
    int hz;
    Service services[MAX_SERVICES];
    int service_count, focus, record_service;
    int record_ids[8], record_count;   // a3_record_services: several services' raw objects
    int64_t sample_size;           // the sample a callback is delivering, as carried
    Memo memos[MAX_MEMOS];
    Object objects[MAX_OBJECTS];
    FdtEntry fdt[MAX_FDT];
    int fdt_count, fdt_next;
    Seen seen[MAX_SEEN];
    int seen_count, seen_next;
    uint64_t clock;
};

// ------------------------------------------------------------ helpers ----

static uint32_t be32(const uint8_t *p) { return (uint32_t)p[0] << 24 | (uint32_t)p[1] << 16 | (uint32_t)p[2] << 8 | p[3]; }

static uint32_t parse_ip(const char *s) {
    unsigned a, b, c, d;
    if (sscanf(s, "%u.%u.%u.%u", &a, &b, &c, &d) != 4) return 0;
    if ((a | b | c | d) > 255) return 0;
    return a << 24 | b << 16 | c << 8 | d;
}

// Finds <Name or <prefix:Name starting at p (before end). Returns '<' position.
static const char *find_tag(const char *p, const char *end, const char *name) {
    size_t n = strlen(name);
    for (; p && p < end; p++) {
        p = memchr(p, '<', (size_t)(end - p));
        if (!p) return NULL;
        const char *q = p + 1;
        if (*q == '/' || *q == '?' || *q == '!') continue;
        const char *colon = q;
        while (colon < end && *colon != ':' && *colon != ' ' && *colon != '>' && *colon != '/') colon++;
        if (colon < end && *colon == ':') q = colon + 1;
        if ((size_t)(end - q) > n && !memcmp(q, name, n) && (q[n] == ' ' || q[n] == '>' || q[n] == '/' || q[n] == '\n'
            || q[n] == '\t' || q[n] == '\r')) return p;
    }
    return NULL;
}

static const char *tag_end(const char *p, const char *end) {
    const char *q = p ? memchr(p, '>', (size_t)(end - p)) : NULL;
    return q ? q : end;
}

// Attribute value (namespace prefix on the attribute is ignored).
static int attr(const char *tag, const char *end, const char *name, char *out, int cap) {
    size_t n = strlen(name);
    for (const char *p = tag; p + n + 2 < end; p++) {
        if (memcmp(p, name, n) || p[n] != '=' || (p[n + 1] != '"' && p[n + 1] != '\'')) continue;
        char before = p == tag ? ' ' : p[-1];
        if (before != ' ' && before != ':' && before != '\n' && before != '\t' && before != '\r') continue;
        char quote = p[n + 1];
        const char *v = p + n + 2, *q = memchr(v, quote, (size_t)(end - v));
        if (!q) return 0;
        int len = (int)(q - v) < cap - 1 ? (int)(q - v) : cap - 1;
        memcpy(out, v, (size_t)len);
        out[len] = 0;
        return 1;
    }
    return 0;
}

static uint8_t *gunzip(const uint8_t *in, int size, int *out_size) {
    z_stream z;
    memset(&z, 0, sizeof z);
    if (inflateInit2(&z, 32 + MAX_WBITS) != Z_OK) return NULL;
    int cap = size * 8 + 4096;
    uint8_t *out = malloc((size_t)cap + 1);
    z.next_in = (Bytef *)in;
    z.avail_in = (uInt)size;
    int r = Z_OK;
    while (out && r == Z_OK) {
        if ((int)z.total_out == cap) {
            if (cap >= MAX_OBJECT_BYTES * 4) break;
            uint8_t *grown = realloc(out, (size_t)(cap *= 2) + 1);
            if (!grown) { free(out); out = NULL; break; }
            out = grown;
        }
        z.next_out = out + z.total_out;
        z.avail_out = (uInt)(cap - (int)z.total_out);
        r = inflate(&z, Z_NO_FLUSH);
    }
    *out_size = (int)z.total_out;
    inflateEnd(&z);
    if (r != Z_STREAM_END || !out) { free(out); return NULL; }
    out[*out_size] = 0;
    return out;
}

static uint32_t hash(const char *s) {
    uint32_t h = 2166136261u;
    for (; *s; s++) h = (h ^ (uint8_t)*s) * 16777619u;
    return h;
}

// Forwards an object to the app if its content differs from the last copy.
static void deliver(A3 *a, int service, const char *name, const char *type, const uint8_t *d, int n) {
    if (!a->cb.object || n <= 0) return;
    uint32_t key = hash(name) ^ (uint32_t)a->hz, crc = (uint32_t)crc32(0, d, (uInt)n);
    // Refresh the RF heartbeat for an unchanged live DASH timeline. Other
    // guide files are still delivered only once per change.
    struct timespec now = {0};
    if (strstr(type,"dash+xml")) clock_gettime(CLOCK_MONOTONIC, &now);
    for (int i = 0; i < a->seen_count; i++) {
        if (a->seen[i].key != key) continue;
        if (a->seen[i].crc == crc && (!now.tv_sec || now.tv_sec - a->seen[i].last_sent < 8)) return;
        a->seen[i].last_sent = now.tv_sec;
        a->seen[i].crc = crc;
        a->cb.object(a->cb.ctx, service, name, type, d, n);
        return;
    }
    Seen *s = a->seen_count < MAX_SEEN ? &a->seen[a->seen_count++] : &a->seen[a->seen_next++ % MAX_SEEN];
    s->key = key;
    s->last_sent = now.tv_sec;
    s->crc = crc;
    a->cb.object(a->cb.ctx, service, name, type, d, n);
}

// ---------------------------------------------------------- services ----

static Service *service_for_flow(A3 *a, uint32_t ip, int port) {
    for (int i = 0; i < a->service_count; i++)
        if (a->services[i].sls_ip == ip && a->services[i].sls_port == port) return &a->services[i];
    return NULL;
}

static void media_free(Media *m) {
    free(m->init);
    mp4_frag_free(&m->frag);
    memset(m, 0, sizeof *m);
}

void a3_slt(A3 *a, const char *slt) {
    const char *end = slt + strlen(slt);
    char v[96];
    for (const char *p = slt; (p = find_tag(p, end, "Service")); p++) {
        const char *te = tag_end(p, end);
        if (!attr(p, te, "serviceId", v, sizeof v)) continue;
        int id = atoi(v);
        Service *s = NULL;
        for (int i = 0; i < a->service_count; i++) if (a->services[i].id == id) s = &a->services[i];
        if (!s) {
            if (a->service_count == MAX_SERVICES) break;
            s = &a->services[a->service_count++];
            memset(s, 0, sizeof *s);
            s->id = id;
        }
        s->category = attr(p, te, "serviceCategory", v, sizeof v) ? atoi(v) : 0;
        s->is_protected = attr(p, te, "protected", v, sizeof v) && (!strcmp(v, "true") || !strcmp(v, "1"));
        s->hidden = attr(p, te, "hidden", v, sizeof v) && !strcmp(v, "true");
        const char *close = strstr(te, "</");
        const char *next = find_tag(te, end, "Service");
        const char *limit = next ? next : end;
        (void)close;
        const char *bss = find_tag(te, limit, "BroadcastSvcSignaling");
        if (bss) {
            const char *be = tag_end(bss, end);
            if (attr(bss, be, "slsDestinationIpAddress", v, sizeof v)) s->sls_ip = parse_ip(v);
            if (attr(bss, be, "slsDestinationUdpPort", v, sizeof v)) s->sls_port = atoi(v);
        }
    }
}

// ------------------------------------------------------------- FDT ----

static FdtEntry *fdt_find(A3 *a, uint32_t ip, int port, int tsi, uint32_t toi) {
    for (int i = 0; i < a->fdt_count; i++) {
        FdtEntry *f = &a->fdt[i];
        if (f->toi == toi && f->tsi == tsi && f->port == port && f->ip == ip) return f;
    }
    return NULL;
}

// <File TOI=.. Content-Location=.. Transfer-Length=.. Content-Type=.. Content-Encoding=..>
static void fdt_files(A3 *a, const char *xml, const char *end, uint32_t ip, int port, int tsi, int service) {
    char v[128];
    for (const char *p = xml; (p = find_tag(p, end, "File")); p++) {
        const char *te = tag_end(p, end);
        if (!attr(p, te, "TOI", v, sizeof v)) continue;
        uint32_t toi = (uint32_t)strtoul(v, NULL, 10);
        FdtEntry *f = fdt_find(a, ip, port, tsi, toi);
        if (!f) {
            f = a->fdt_count < MAX_FDT ? &a->fdt[a->fdt_count++] : &a->fdt[a->fdt_next++ % MAX_FDT];
            memset(f, 0, sizeof *f);
            f->ip = ip; f->port = port; f->tsi = tsi; f->toi = toi;
        }
        f->service = service;
        f->length = -1;
        if (attr(p, te, "Transfer-Length", v, sizeof v) || attr(p, te, "Content-Length", v, sizeof v))
            f->length = strtoll(v, NULL, 10);
        attr(p, te, "Content-Location", f->name, sizeof f->name);
        attr(p, te, "Content-Type", f->type, sizeof f->type);
        f->gzip = attr(p, te, "Content-Encoding", v, sizeof v) && strstr(v, "gzip");
        // Media init segments: the S-TSID names them; remember for the media flows.
        p = te;
    }
}

// -------------------------------------------------------------- SLS ----

static void media_config(Service *s, Media *m, uint32_t ip, int port, int tsi, uint32_t init, const char *rep) {
    if (m->ip != ip || m->port != port || m->tsi != tsi || m->init_toi != init) {
        media_free(m);
        m->ip = ip; m->port = port; m->tsi = tsi; m->init_toi = init;
    }
    snprintf(m->rep, sizeof m->rep, "%s", rep);
    m->configured = 1;
    s->flags |= A3_BROADCAST_MEDIA;
}

// Audio: the viewer's route if the S-TSID still has it, else the first. Text: only when asked.
static void apply_routes(Service *s) {
    int audio = -1, text = -1;
    for (int k = 0; k < s->route_count; k++) {
        if (s->routes[k].text) { if (s->text_pick && s->routes[k].tsi == s->text_pick) text = k; continue; }
        if (audio < 0) audio = k;                                   // the first audio route
        if (s->audio_pick && s->routes[k].tsi == s->audio_pick) audio = k;
    }
    if (audio >= 0 && s->audio_pick && s->routes[audio].tsi != s->audio_pick) s->audio_pick = 0;   // gone: the first
    if (audio >= 0) media_config(s, &s->audio, s->routes[audio].ip, s->routes[audio].port, s->routes[audio].tsi,
                                 s->routes[audio].init, s->routes[audio].rep);
    if (text >= 0) {
        media_config(s, &s->text, s->routes[text].ip, s->routes[text].port, s->routes[text].tsi,
                     s->routes[text].init, s->routes[text].rep);
    } else if (s->text.configured) media_free(&s->text);
}

static int codec_named(const char *c) {
    return !strncmp(c, "ac-4", 4) ? X1_CODEC_AC4 : !strncmp(c, "ec-3", 4) ? X1_CODEC_EAC3 : !strncmp(c, "ac-3", 4) ? X1_CODEC_AC3
         : !strncmp(c, "mp4a", 4) ? X1_CODEC_AAC : !strncasecmp(c, "opus", 4) ? X1_CODEC_OPUS : !strncmp(c, "fLaC", 4) ? X1_CODEC_FLAC
         : !strncmp(c, "mha", 3) || !strncmp(c, "mhm", 3) ? X1_CODEC_MPEGH : !strncmp(c, "stpp", 4) ? X1_CODEC_IMSC : 0;
}

// The MPD's word on each Representation: language, role and accessibility from its AdaptationSet.
static void mpd_reps(Service *s, const char *xml, const char *end) {
    char v[128];
    int count = 0;
    for (const char *as = xml; (as = find_tag(as, end, "AdaptationSet")) && count < MAX_ROUTES; ) {
        const char *ate = tag_end(as, end);
        const char *next = find_tag(ate, end, "AdaptationSet");
        const char *as_end = next ? next : end;
        char lang[16] = "", type[32] = "", codecs[48] = "";
        attr(as, ate, "lang", lang, sizeof lang);
        attr(as, ate, "contentType", type, sizeof type);
        attr(as, ate, "codecs", codecs, sizeof codecs);
        if (!type[0] && attr(as, ate, "mimeType", v, sizeof v)) snprintf(type, sizeof type, "%s", !strncmp(v, "audio", 5) ? "audio" : !strncmp(v, "video", 5) ? "video" : "text");
        int kind = 0;
        for (const char *r = ate; (r = find_tag(r, as_end, "Role")); r++) {
            const char *re = tag_end(r, as_end);
            if (attr(r, re, "value", v, sizeof v)) {
                if (!strcmp(v, "description")) kind = 3;
                else if (!strcmp(v, "commentary")) kind = 5;
                else if (!strcmp(v, "emergency")) kind = 6;
                else if (!strcmp(v, "dub") && !kind) kind = 0;
            }
        }
        for (const char *r = ate; (r = find_tag(r, as_end, "Accessibility")); r++) {
            const char *re = tag_end(r, as_end);
            char scheme[96] = "";
            attr(r, re, "schemeIdUri", scheme, sizeof scheme);
            if (strstr(scheme, "AudioPurposeCS") && attr(r, re, "value", v, sizeof v))
                kind = atoi(v) == 1 ? 3 : atoi(v) == 2 ? 2 : kind;
        }
        for (const char *r = ate; (r = find_tag(r, as_end, "Representation")) && count < MAX_ROUTES; r++) {
            const char *re = tag_end(r, as_end);
            char id[48] = "", rc[48] = "";
            if (!attr(r, re, "id", id, sizeof id)) continue;
            if (!attr(r, re, "codecs", rc, sizeof rc)) snprintf(rc, sizeof rc, "%s", codecs);
            snprintf(s->reps[count].rep, sizeof s->reps[count].rep, "%s", id);
            for (int k = 0; k < 3; k++) s->reps[count].lang[k] = lang[k] && lang[k] != '-' ? (char)(lang[k] | 0x20) : 0;
            s->reps[count].lang[3] = 0;
            if (strlen(lang) != 3 && strlen(lang) != 2 && !(strlen(lang) > 3 && lang[3] == '-')) s->reps[count].lang[0] = 0;
            if (strlen(lang) == 2 || (strlen(lang) > 2 && lang[2] == '-')) s->reps[count].lang[2] = 0;   // 2-letter codes stay 2
            s->reps[count].kind = kind;
            s->reps[count].codec = codec_named(rc);
            s->reps[count].text = !strcmp(type, "text") || !strcmp(type, "subtitles");
            count++;
        }
        as = as_end;
    }
    if (count) s->rep_count = count;
}

static void stsid(A3 *a, Service *s, const char *xml, int n) {
    const char *end = xml + n;
    char v[128];
    int picked_video = 0, routes = 0;
    for (const char *rs = xml; (rs = find_tag(rs, end, "RS")); ) {
        const char *rte = tag_end(rs, end);
        const char *rs_next = find_tag(rte, end, "RS");
        const char *rs_end = rs_next ? rs_next : end;
        uint32_t ip = s->sls_ip;
        int port = s->sls_port;
        if (attr(rs, rte, "dIpAddr", v, sizeof v)) ip = parse_ip(v);
        if (attr(rs, rte, "dPort", v, sizeof v)) port = atoi(v);
        for (const char *ls = rte; (ls = find_tag(ls, rs_end, "LS")); ) {
            const char *lte = tag_end(ls, rs_end);
            const char *ls_next = find_tag(lte, rs_end, "LS");
            const char *ls_end = ls_next ? ls_next : rs_end;
            int tsi = attr(ls, lte, "tsi", v, sizeof v) ? atoi(v) : -1;
            if (tsi >= 0) fdt_files(a, lte, ls_end, ip, port, tsi, s->id);
            const char *src = find_tag(lte, ls_end, "SrcFlow");
            int realtime = src && attr(src, tag_end(src, ls_end), "rt", v, sizeof v) && !strcmp(v, "true");
            const char *mi = find_tag(lte, ls_end, "MediaInfo");
            char type[32] = "", rep[48] = "";
            if (mi) {
                const char *me = tag_end(mi, ls_end);
                attr(mi, me, "contentType", type, sizeof type);
                attr(mi, me, "repId", rep, sizeof rep);
            }
            uint32_t init = 1;
            for (const char *f = lte; (f = find_tag(f, ls_end, "File")); f++) {
                const char *fe = tag_end(f, ls_end);
                char loc[96];
                if (attr(f, fe, "Content-Location", loc, sizeof loc) && strstr(loc, "init")
                    && attr(f, fe, "TOI", v, sizeof v)) init = (uint32_t)strtoul(v, NULL, 10);
            }
            int is_audio = !strcmp(type, "audio");
            int is_text = !strcmp(type, "subtitles") || !strcmp(type, "text") || !strcmp(type, "caption");
            if ((is_audio || is_text) && tsi > 0 && routes < MAX_ROUTES) {
                s->routes[routes].ip = ip; s->routes[routes].port = port; s->routes[routes].tsi = tsi;
                s->routes[routes].init = init; s->routes[routes].text = is_text;
                snprintf(s->routes[routes].rep, sizeof s->routes[routes].rep, "%s", rep);
                routes++;
            }
            Media *m = !strcmp(type, "video") && !picked_video ? &s->video : NULL;
            if (m && tsi > 0) {
                picked_video = 1;
                media_config(s, m, ip, port, tsi, init, rep);
            } else if (realtime && tsi > 0 && !is_audio && !is_text) {
                int known = 0;
                for (int i = 0; i < s->realtime_count; i++)
                    known |= s->realtime[i].tsi == tsi && s->realtime[i].ip == ip && s->realtime[i].port == port;
                if (!known && s->realtime_count < 12) s->realtime[s->realtime_count++] = (Flow){ip, port, tsi};
            }
            ls = ls_end;
        }
        rs = rs_end;
    }
    s->route_count = routes;
    apply_routes(s);
}

static void sls_part(A3 *a, Service *s, const char *location, const char *type, const uint8_t *body, int n) {
    char name[160];
    snprintf(name, sizeof name, "sls/%d/%s", s->id, location[0] ? location : "part");
    const char *end = (const char *)body + n;
    s->flags |= A3_SLS_SEEN;
    if (find_tag((const char *)body, end, "HTMLEntryPackage")) s->flags |= A3_APP;
    if (find_tag((const char *)body, end, "UnicastAppService")) s->flags |= A3_INTERNET_MEDIA;
    if (strstr(type, "dash+xml")) {
        mpd_reps(s, (const char *)body, end);
        const char *base = find_tag((const char *)body, end, "BaseURL");
        if (base) {
            const char *v = tag_end(base, end) + 1;
            while (v < end && (*v == ' ' || *v == '\n')) v++;
            if (end - v > 4 && !strncmp(v, "http", 4)) s->flags |= A3_INTERNET_MEDIA;
        }
    }
    if (strstr(type, "s-tsid") || (n > 8 && find_tag((const char *)body, (const char *)body + n, "S-TSID")))
        stsid(a, s, (const char *)body, n);
    // Keep MPD protection separate so a repeated SLT cannot clear it.
    if (strstr(type, "dash+xml") && find_tag((const char *)body, (const char *)body + n, "ContentProtection"))
        s->flags |= A3_PROTECTED;
    deliver(a, s->id, name, type, body, n);
}

static void header_value(const char *head, const char *head_end, const char *key, char *out, int cap) {
    out[0] = 0;
    size_t k = strlen(key);
    for (const char *p = head; p + k < head_end; p++) {
        if ((p == head || p[-1] == '\n') && !strncasecmp(p, key, k) && p[k] == ':') {
            const char *v = p + k + 1;
            while (*v == ' ' || *v == '\t') v++;
            const char *e = v;
            while (e < head_end && *e != '\r' && *e != '\n') e++;
            // Folded header lines (leading whitespace) belong to this header.
            while (e + 2 < head_end && e[0] == '\r' && e[1] == '\n' && (e[2] == ' ' || e[2] == '\t')) {
                e += 3;
                while (e < head_end && *e != '\r' && *e != '\n') e++;
            }
            int n = (int)(e - v) < cap - 1 ? (int)(e - v) : cap - 1;
            memcpy(out, v, (size_t)n);
            out[n] = 0;
            return;
        }
    }
}

// MIME multipart (A/331 SLS bundle), including a multipart/signed wrapper.
static void multipart(A3 *a, Service *s, const char *blob, int n, int depth) {
    const char *end = blob + n;
    const char *b = strstr(blob, "boundary=");
    if (!b || b > end || depth > 3) return;
    b += 9;
    char boundary[128] = "--";
    int bl = 2;
    if (*b == '"') b++;
    while (b < end && *b != '"' && *b != ';' && *b != '\r' && *b != '\n' && bl < 120) boundary[bl++] = *b++;
    boundary[bl] = 0;
    const char *p = strstr(b, boundary);
    while (p && p < end) {
        p += bl;
        if (p + 2 <= end && p[0] == '-' && p[1] == '-') break;
        while (p < end && (*p == '\r' || *p == '\n')) p++;
        const char *next = NULL;
        for (const char *q = p; q + bl <= end; q++) {
            q = memchr(q, '-', (size_t)(end - q));
            if (!q || q + bl > end) break;
            if (!memcmp(q, boundary, (size_t)bl)) { next = q; break; }
        }
        if (!next) next = end;
        const char *sep = NULL;
        for (const char *q = p; q + 4 <= next; q++) if (!memcmp(q, "\r\n\r\n", 4)) { sep = q; break; }
        if (sep) {
            char type[160], location[128];
            header_value(p, sep, "Content-Type", type, sizeof type);
            header_value(p, sep, "Content-Location", location, sizeof location);
            const char *body = sep + 4, *body_end = next;
            while (body_end > body && (body_end[-1] == '\n' || body_end[-1] == '\r')) body_end--;
            if (!strncasecmp(type, "multipart/", 10)) multipart(a, s, p, (int)(body_end - p), depth + 1);
            else sls_part(a, s, location, type, (const uint8_t *)body, (int)(body_end - body));
        }
        p = next;
    }
}

static void sls_object(A3 *a, Service *s, uint32_t ip, int port, uint32_t toi, uint8_t *d, int n) {
    int size = n;
    uint8_t *plain = NULL;
    if (n > 3 && d[0] == 0x1f && d[1] == 0x8b) {
        plain = gunzip(d, n, &size);
        if (!plain) return;
        d = plain;
    }
    char *text = malloc((size_t)size + 1);
    if (!text) { free(plain); return; }
    memcpy(text, d, (size_t)size);
    text[size] = 0;
    if (toi == 0 || find_tag(text, text + size, "FDT-Instance") == text || strncmp(text, "<?xml", 5) == 0) {
        if (find_tag(text, text + size, "FDT-Instance")) fdt_files(a, text, text + size, ip, port, 0, s->id);
        else sls_part(a, s, "sls.xml", "application/xml", (const uint8_t *)text, size);
    } else {
        multipart(a, s, text, size, 0);
    }
    free(text);
    free(plain);
}

// ----------------------------------------------------------- objects ----

static Object *object_for(A3 *a, uint32_t ip, int port, int tsi, uint32_t toi) {
    Object *free_slot = NULL, *oldest = NULL;
    for (int i = 0; i < MAX_OBJECTS; i++) {
        Object *o = &a->objects[i];
        if (o->used && o->toi == toi && o->tsi == tsi && o->port == port && o->ip == ip) return o;
        if (!o->used && !free_slot) free_slot = o;
        if (o->used && (!oldest || o->touched < oldest->touched)) oldest = o;
    }
    Object *o = free_slot ? free_slot : oldest;
    free(o->buf);
    memset(o, 0, sizeof *o);
    o->used = 1;
    o->ip = ip; o->port = port; o->tsi = tsi; o->toi = toi;
    o->length = -1;
    return o;
}

static void object_release(Object *o) {
    free(o->buf);
    memset(o, 0, sizeof *o);
}

static int add_range(Object *o, int start, int end) {
    int s = start, e = end, k = 0;
    int out[MAX_RANGES + 1][2];
    int placed = 0;
    for (int i = 0; i < o->nranges; i++) {
        int rs = o->ranges[i][0], re = o->ranges[i][1];
        if (re < s) { out[k][0] = rs; out[k][1] = re; k++; }
        else if (rs > e) {
            if (!placed) { out[k][0] = s; out[k][1] = e; k++; placed = 1; }
            out[k][0] = rs; out[k][1] = re; k++;
        } else { if (rs < s) s = rs; if (re > e) e = re; }
        if (k > MAX_RANGES) return 0;
    }
    if (!placed) { out[k][0] = s; out[k][1] = e; k++; }
    if (k > MAX_RANGES) return 0;
    memcpy(o->ranges, out, sizeof(int) * 2 * (size_t)k);
    o->nranges = k;
    return 1;
}

static void complete_object(A3 *a, Object *o, Service *s) {
    int n = o->length >= 0 ? (int)o->length : o->extent;
    FdtEntry *f = fdt_find(a, o->ip, o->port, o->tsi, o->toi);
    if (o->tsi == 0) {
        if (s) sls_object(a, s, o->ip, o->port, o->toi, o->buf, n);
        return;
    }
    char name[160], type[96] = "";
    uint8_t *data = o->buf, *plain = NULL;
    int size = n;
    if ((f && f->gzip) || (n > 3 && data[0] == 0x1f && data[1] == 0x8b && data[2] == 8)) {
        plain = gunzip(data, n, &size);
        if (plain) data = plain; else size = n;
    }
    if (f && f->name[0]) snprintf(name, sizeof name, "file/%d/%s", s ? s->id : 0, f->name);
    else snprintf(name, sizeof name, "file/%d/tsi%d-toi%u", s ? s->id : 0, o->tsi, o->toi);
    if (f) snprintf(type, sizeof type, "%s", f->type);
    deliver(a, s ? s->id : 0, name, type, data, size);
    free(plain);
}

static void file_packet(A3 *a, Service *s, uint32_t ip, int port, int tsi, uint32_t toi, uint32_t offset,
                        int64_t length, int close, const uint8_t *body, int n) {
    Object *o = object_for(a, ip, port, tsi, toi);
    o->touched = ++a->clock;
    if (length >= 0) o->length = length;
    if (o->length < 0) {
        FdtEntry *f = fdt_find(a, ip, port, tsi, toi);
        if (f && f->length >= 0) o->length = f->length;
    }
    if (close) o->closed = 1;
    int64_t end = (int64_t)offset + n;
    if (end > MAX_OBJECT_BYTES || (o->length >= 0 && end > o->length)) { object_release(o); return; }
    if (end > o->cap) {
        int cap = o->cap ? o->cap : 16384;
        while (cap < end) cap *= 2;
        if (o->length >= 0 && cap > o->length) cap = (int)o->length;
        uint8_t *b = realloc(o->buf, (size_t)cap + 1);
        if (!b) { object_release(o); return; }
        o->buf = b;
        o->cap = cap;
    }
    memcpy(o->buf + offset, body, (size_t)n);
    if ((int)end > o->extent) o->extent = (int)end;
    if (!add_range(o, (int)offset, (int)end)) { object_release(o); return; }
    int whole = o->nranges == 1 && o->ranges[0][0] == 0;
    if (whole && ((o->length >= 0 && o->ranges[0][1] >= o->length) || (o->length < 0 && o->closed))) {
        complete_object(a, o, s);
        object_release(o);    // Carousel repeats arrive as a fresh object.
    }
}

// ------------------------------------------------------------- media ----

typedef struct { A3 *a; Service *s; int kind; int codec; const Mp4Frag *frag; } SampleCtx;

static void on_sample(void *ctx, const uint8_t *data, int size, int64_t pts_us, int key) {
    SampleCtx *c = ctx;
    c->a->sample_size = c->frag->sample_size;
    if (c->s->is_protected || (c->s->flags & A3_PROTECTED)) return;   // protected services are never parsed
    if (c->kind == 2) {
        if (c->a->cb.text) c->a->cb.text(c->a->cb.ctx, c->s->id, pts_us, data, size);
    } else if (c->a->cb.sample) c->a->cb.sample(c->a->cb.ctx, c->s->id, c->kind, c->codec, pts_us, data, size, key);
}

// Gathers a media flow's init segment as it arrives; 1 once it parses (into *t).
static int gather_init(Media *m, uint32_t offset, const uint8_t *body, int n, Mp4Track *t) {
    if (offset == 0) m->init_len = 0;
    if ((int)offset != m->init_len || offset + (uint32_t)n > 65536) return 0;
    if (m->init_len + n > m->init_cap) {
        int cap = m->init_len + n + 4096;
        uint8_t *b = realloc(m->init, (size_t)cap);
        if (!b) return 0;
        m->init = b;
        m->init_cap = cap;
    }
    memcpy(m->init + m->init_len, body, (size_t)n);
    m->init_len += n;
    return mp4_init(t, m->init, m->init_len);
}

static void media_packet(A3 *a, Service *s, Media *m, int kind, uint32_t toi, uint32_t offset, const uint8_t *body, int n) {
    if (s->is_protected || (s->flags & A3_PROTECTED)) return;
    if (toi == m->init_toi) {
        Mp4Track t;
        if (gather_init(m, offset, body, n, &t)) {
            int changed = !m->have_init || t.codec != m->track.codec || t.params_len != m->track.params_len
            || memcmp(t.params, m->track.params, (size_t)t.params_len);
            m->track = t;
            m->have_init = 1;
            if (changed && !t.scrambled && a->cb.track && kind != 2) a->cb.track(a->cb.ctx, s->id, kind, t.codec, t.width, t.height);
        }
        return;
    }
    if (m->have_init && m->track.scrambled) return;
    if (toi != m->toi || !m->active) {
        if (offset != 0) {
            static int mid_logs = 0;
            if (mid_logs++ < 15) {
                __android_log_print(ANDROID_LOG_INFO, "X1Route", "ROUTE mid-segment drop kind=%d tsi=%d toi=%u offset=%u",
                                    kind, m->tsi, toi, offset);
            }
            if (toi != m->toi) m->active = 0;
            m->toi = toi;
            return;
        }
        m->toi = toi;
        m->active = 1;
        m->expect = 0;
        mp4_frag_reset(&m->frag);
    }
    if (offset + (uint32_t)n <= m->expect) return;
    if (offset > m->expect) {
        static int gap_logs = 0;
        if (gap_logs++ < 15) {
            __android_log_print(ANDROID_LOG_INFO, "X1Route", "ROUTE gap kind=%d tsi=%d toi=%u expected=%u got=%u (lost %u bytes)",
                                kind, m->tsi, toi, m->expect, offset, offset - m->expect);
        }
        if (!m->have_init || !mp4_frag_gap(&m->frag, (int)(offset - m->expect))) { m->active = 0; return; }
        m->expect = offset;
    }
    int skip = (int)(m->expect - offset);
    m->expect = offset + (uint32_t)n;
    if (!m->have_init) return;
    SampleCtx c = {a, s, kind, m->track.codec, &m->frag};
    mp4_frag_feed(&m->frag, &m->track, body + skip, n - skip, on_sample, &c);
}


// --------------------------------------------------------------- LCT ----

void a3_udp(A3 *a, const uint8_t *ip, int size) {
    if (size < 28 || ip[0] >> 4 != 4 || ip[9] != 17) return;
    int ihl = (ip[0] & 15) * 4;
    if (size < ihl + 8 + 12) return;
    uint32_t dst = be32(ip + 16);
    int port = (ip[ihl + 2] << 8) | ip[ihl + 3];
    const uint8_t *p = ip + ihl + 8;
    int n = size - ihl - 8;
    if (p[0] >> 4 != 1) return;                               // LCT version 1
    int c = (p[0] >> 2) & 3, s = p[1] >> 7, o = (p[1] >> 5) & 3, h = (p[1] >> 4) & 1, close = p[1] & 1;
    int hlen = p[2] * 4, at = 4 + 4 * (c + 1);
    if (!s || hlen + 4 > n) return;
    uint32_t tsi = 0, toi = 0;
    for (int i = 0; i < 4 * s + 2 * h; i++) tsi = tsi << 8 | p[at + i];
    at += 4 * s + 2 * h;
    for (int i = 0; i < 4 * o + 2 * h; i++) toi = toi << 8 | p[at + i];   // Low 32 bits suffice.
    at += 4 * o + 2 * h;
    int64_t length = -1;
    while (at + 4 <= hlen) {
        int het = p[at];
        if (het == 194) { length = p[at + 1] << 16 | p[at + 2] << 8 | p[at + 3]; at += 4; continue; }
        if (het >= 128) { at += 4; continue; }
        int hel = p[at + 1] * 4;
        if (hel < 4 || at + hel > hlen) break;
        if (het == 64 && hel >= 8) { length = 0; for (int i = 2; i < 8; i++) length = length << 8 | p[at + i]; }
        if (het == 67 && hel >= 8) { length = 0; for (int i = hel - 6; i < hel; i++) length = length << 8 | p[at + i]; }
        at += hel;
    }
    uint32_t offset = be32(p + hlen);
    const uint8_t *body = p + hlen + 4;
    int body_n = n - hlen - 4;
    if (body_n <= 0) return;

    Service *svc = service_for_flow(a, dst, port);
    for (int i = 0; i < a->service_count; i++) {
        Service *x = &a->services[i];
        int recording = a->record_service && x->id == a->record_service && a->cb.raw;
        for (int k = 0; k < a->record_count && !recording; k++) recording = x->id == a->record_ids[k] && a->cb.raw;
        if (!recording && a->focus && x->id != a->focus) continue;
        Media *m = x->video.configured && x->video.tsi == (int)tsi && x->video.port == port && x->video.ip == dst ? &x->video
                 : x->audio.configured && x->audio.tsi == (int)tsi && x->audio.port == port && x->audio.ip == dst ? &x->audio
                 : x->text.configured && x->text.tsi == (int)tsi && x->text.port == port && x->text.ip == dst ? &x->text
                 : NULL;
        if (!m) continue;
        if (m == &x->text) {                 // Captions: never recorded, just read.
            if ((a->focus && x->id != a->focus) || x->is_protected || (x->flags & A3_PROTECTED)) return;
            media_packet(a, x, m, 2, toi, offset, body, body_n);
            return;
        }
        int kind = m == &x->video ? X1_VIDEO : X1_AUDIO;
        if (recording) a->cb.raw(a->cb.ctx, x->id, kind, toi == m->init_toi, toi, offset, length, close, body, body_n);
        if (a->focus && x->id != a->focus) return;
        if (x->is_protected || (x->flags & A3_PROTECTED)) {
            // Only the init segment, which is clear, for a3_headers (labels). The media is never read.
            Mp4Track t;
            if (toi == m->init_toi && gather_init(m, offset, body, body_n, &t)) { m->track = t; m->have_init = 1; }
            return;
        }
        media_packet(a, x, m, kind, toi, offset, body, body_n);
        return;
    }
    // Media of protected services, captions and other real-time flows are not files.
    for (int i = 0; i < a->service_count; i++) {
        Service *x = &a->services[i];
        if ((x->video.configured && x->video.tsi == (int)tsi && x->video.ip == dst && x->video.port == port)
            || (x->audio.configured && x->audio.tsi == (int)tsi && x->audio.ip == dst && x->audio.port == port)) return;
        for (int k = 0; k < x->route_count; k++)      // the other audio and caption routes
            if (x->routes[k].tsi == (int)tsi && x->routes[k].ip == dst && x->routes[k].port == port) return;
        for (int k = 0; k < x->realtime_count; k++)
            if (x->realtime[k].tsi == (int)tsi && x->realtime[k].ip == dst && x->realtime[k].port == port) return;
    }
    if (!svc || tsi != 0) {
        // Files on other flows (e.g. the ESG's) belong to the service whose S-TSID announced them.
        Service *owner = NULL;
        for (int i = 0; i < a->fdt_count && !owner; i++) {
            FdtEntry *f = &a->fdt[i];
            if (f->ip == dst && f->port == port && f->tsi == (int)tsi)
                for (int k = 0; k < a->service_count; k++) if (a->services[k].id == f->service) owner = &a->services[k];
        }
        if (owner) svc = owner;
        if (!svc) return;     // Unannounced flows (e.g. non-TV datacasts) are not ours to keep.
        if (tsi != 0 && !owner) return;   // Not yet announced by an S-TSID: wait for it.
    }
    file_packet(a, svc, dst, port, (int)tsi, toi, offset, length, close, body, body_n);
}

// --------------------------------------------------------- lifecycle ----

A3 *a3_new(const A3Callbacks *cb) {
    A3 *a = calloc(1, sizeof *a);
    if (a) a->cb = *cb;
    return a;
}

static void media_forget_buffers(Media *m) {
    m->init = NULL;
    m->init_len = m->init_cap = 0;
    memset(&m->frag, 0, sizeof m->frag);
    m->active = 0;
    m->toi = 0;
    m->expect = 0;
}

void a3_reset(A3 *a, int hz) {
    if (a->hz && a->service_count) {
        Memo *m = NULL;
        for (int i = 0; i < MAX_MEMOS; i++) if (a->memos[i].hz == a->hz) m = &a->memos[i];
        for (int i = 0; i < MAX_MEMOS && !m; i++) if (!a->memos[i].hz) m = &a->memos[i];
        if (!m) { m = &a->memos[0]; for (int i = 1; i < MAX_MEMOS; i++) if (a->memos[i].used < m->used) m = &a->memos[i]; }
        m->hz = a->hz;
        m->used = ++a->clock;
        m->count = a->service_count;
        memcpy(m->services, a->services, sizeof(Service) * (size_t)a->service_count);
        for (int i = 0; i < m->count; i++) {
            media_forget_buffers(&m->services[i].video);
            media_forget_buffers(&m->services[i].audio);
            media_forget_buffers(&m->services[i].text);
        }
    }
    for (int i = 0; i < a->service_count; i++) {
        media_free(&a->services[i].video);
        media_free(&a->services[i].audio);
        media_free(&a->services[i].text);
    }
    for (int i = 0; i < MAX_OBJECTS; i++) object_release(&a->objects[i]);
    memset(a->services, 0, sizeof a->services);
    a->service_count = 0;
    a->focus = 0;
    a->fdt_count = a->fdt_next = 0;
    a->hz = hz;
    for (int i = 0; i < MAX_MEMOS; i++) {
        Memo *m = &a->memos[i];
        if (!hz || m->hz != hz) continue;
        memcpy(a->services, m->services, sizeof(Service) * (size_t)m->count);
        a->service_count = m->count;
        m->used = ++a->clock;
    }
    // Delivered-file checksums are kept: unchanged ESG files are not sent again.
}

void a3_free(A3 *a) {
    if (!a) return;
    a3_reset(a, 0);
    free(a);
}

void a3_focus(A3 *a, int service) { a->focus = service; }

int a3_headers(A3 *a, int service, int kind, int *codec, uint8_t *out, int cap) {
    for (int i = 0; i < a->service_count; i++) {
        Service *s = &a->services[i];
        if (s->id != service) continue;
        Media *m = kind ? &s->audio : &s->video;
        if (!m->configured || !m->have_init) return 0;
        const uint8_t *src = kind ? m->track.config : m->track.params;
        int n = kind ? m->track.config_len : m->track.params_len;
        if (n <= 0 || n > cap) return 0;
        memcpy(out, src, (size_t)n);
        *codec = HEADERS_CODEC(m->track);
        return n;
    }
    return 0;
}

void a3_record_service(A3 *a, int service) { a->record_service = service > 0 ? service : 0; }

void a3_record_services(A3 *a, const int *ids, int n) {
    a->record_count = 0;
    for (int i = 0; i < n && a->record_count < 8; i++) if (ids[i] > 0) a->record_ids[a->record_count++] = ids[i];
}

int64_t a3_sample_size(const A3 *a) { return a->sample_size; }

static Service *service_id(A3 *a, int service) {
    for (int i = 0; i < a->service_count; i++) if (a->services[i].id == service) return &a->services[i];
    return NULL;
}

int a3_routes(A3 *a, int service, A3Route *out, int max) {
    Service *s = service_id(a, service);
    int n = 0;
    for (int k = 0; s && k < s->route_count && n < max; k++) {
        A3Route *r = &out[n++];
        memset(r, 0, sizeof *r);
        r->tsi = s->routes[k].tsi;
        r->text = s->routes[k].text;
        snprintf(r->rep, sizeof r->rep, "%s", s->routes[k].rep);
        for (int j = 0; j < s->rep_count; j++) {
            if (strcmp(s->reps[j].rep, r->rep)) continue;
            memcpy(r->lang, s->reps[j].lang, sizeof r->lang);
            r->kind = s->reps[j].kind;
            r->codec = s->reps[j].codec;
        }
        Media *m = r->text ? &s->text : &s->audio;
        r->playing = m->configured && m->tsi == r->tsi;
        if (!r->codec && r->playing && m->have_init) r->codec = m->track.codec;
        if (r->text && !r->codec) r->codec = X1_CODEC_IMSC;
    }
    return n;
}

int a3_select_audio(A3 *a, int service, int tsi) {
    Service *s = service_id(a, service);
    if (!s) return 0;
    int there = !tsi;
    for (int k = 0; k < s->route_count; k++) there |= !s->routes[k].text && s->routes[k].tsi == tsi;
    if (!there) return 0;
    s->audio_pick = tsi;
    apply_routes(s);
    return 1;
}

void a3_text(A3 *a, int service, int tsi) {
    Service *s = service_id(a, service);
    if (!s) return;
    s->text_pick = tsi;
    apply_routes(s);
}

void a3_endpoints(A3 *a, int service, uint32_t ips[3], int ports[3]) {
    memset(ips, 0, 3 * sizeof *ips);
    memset(ports, 0, 3 * sizeof *ports);
    for (int i = 0; i < a->service_count; i++) {
        const Service *s = &a->services[i];
        if (s->id != service) continue;
        if (s->video.configured) { ips[0] = s->video.ip; ports[0] = s->video.port; }
        if (s->audio.configured) { ips[1] = s->audio.ip; ports[1] = s->audio.port; }
        ips[2] = s->sls_ip;
        ports[2] = s->sls_port;
        break;
    }
}

int a3_service(A3 *a, int service, int *category) {
    for (int i = 0; i < a->service_count; i++) {
        Service *s = &a->services[i];
        if (s->id != service) continue;
        if (category) *category = s->category;
        return s->flags | (s->is_protected ? A3_PROTECTED : 0);
    }
    if (category) *category = 0;
    return 0;
}
