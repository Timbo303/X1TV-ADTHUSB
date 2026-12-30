// SPDX-License-Identifier: GPL-2.0-only
// Replays a Sony ALP-div-TS capture through lls.c + route.c + mp4.c on the Mac.
// usage: a3test capture.alpts [service] [out-dir]
#include "../App/jni/lls.h"
#include "../App/jni/route.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static int want = 5001;
static const char *dir;
static FILE *vout, *aout;
static long vcount[65536], acount[65536], keys[65536];
static long long first_v[65536], first_a[65536], end_v[65536];
static int invalid_service;

static void sample(void *ctx, int service, int kind, int codec, int64_t pts, const uint8_t *d, int n, int key) {
    if (service <= 0 || service >= 65536) { invalid_service = 1; return; }
    long *count = kind ? acount : vcount;
    long long *first = kind ? first_a : first_v;
    if (!count[service]) {
        first[service] = pts;
        printf("first %s sample svc %d codec %d pts %.3f s key %d size %d\n", kind ? "audio" : "video", service, codec,
               pts / 1e6, key, n);
    }
    if (!kind && (!count[service] || pts > end_v[service])) end_v[service] = pts;
    count[service]++;
    if (!kind && key) keys[service]++;
    if (service == want && dir) fwrite(d, 1, (size_t)n, kind ? aout : vout);
}

static void track(void *ctx, int service, int kind, int codec, int w, int h) {
    printf("track svc %d %s codec %d %dx%d\n", service, kind ? "audio" : "video", codec, w, h);
}

static void object(void *ctx, int service, const char *name, const char *type, const uint8_t *d, int n) {
    printf("object svc %d %-60s %-48s %d B\n", service, name, type, n);
    if (dir) {
        char path[512], clean[256];
        snprintf(clean, sizeof clean, "%s", name);
        for (char *p = clean; *p; p++) if (*p == '/') *p = '_';
        snprintf(path, sizeof path, "%s/%s", dir, clean);
        FILE *f = fopen(path, "wb");
        if (f) { fwrite(d, 1, (size_t)n, f); fclose(f); }
    }
}

static void table(void *ctx, int id, int version, const char *body, int n) {
    static int seen[256];
    if (seen[id & 255]++) return;
    printf("LLS table %d version %d, %d bytes\n", id, version, n);
}

static A3 *a3;
static LlsScan lls;
static void udp(void *ctx, const uint8_t *ip, int n) { a3_udp(a3, ip, n); }

int main(int argc, char **argv) {
    if (argc < 2) return 2;
    if (argc > 2) want = atoi(argv[2]);
    if (argc > 3) {
        dir = argv[3];
        char p[512];
        snprintf(p, sizeof p, "%s/video.hevc", dir); vout = fopen(p, "wb");
        snprintf(p, sizeof p, "%s/audio.ac4", dir); aout = fopen(p, "wb");
        if (!vout || !aout) { perror("open output files"); return 2; }
    }
    A3Callbacks cb = {NULL, sample, track, object};
    a3 = a3_new(&cb);
    lls_reset(&lls);
    lls.udp = udp;
    lls.table = table;
    FILE *f = fopen(argv[1], "rb");
    if (!f) { perror(argv[1]); return 2; }
    static uint8_t buf[188 * 87];
    size_t n;
    int version = 0;
    while ((n = fread(buf, 1, sizeof buf, f)) > 0) {
        lls_feed(&lls, buf, (int)n);
        if (lls.slt_version != version) { version = lls.slt_version; a3_slt(a3, lls.slt); }
    }
    int bsid, failed = invalid_service || ferror(f);
    fclose(f);
    X1Program programs[128];
    int count = lls_programs(&lls, programs, 128, &bsid);
    if (count <= 0) { fprintf(stderr, "No service list in capture\n"); failed = 1; }
    for (int i = 0; i < count; i++) {
        X1Program *p = &programs[i];
        if (p->number <= 0 || p->number >= 65536) { failed = 1; continue; }
        int flags = a3_service(a3, p->number, NULL);
        uint32_t ips[3]; int ports[3];
        a3_endpoints(a3,p->number,ips,ports);
        for(int k=0;k<3;k++) if(ips[k])
            printf("destination %d %s %u.%u.%u.%u:%d\n", p->number, k==0?"video":k==1?"audio":"SLS",
                   ips[k]>>24,ips[k]>>16&255,ips[k]>>8&255,ips[k]&255,ports[k]);
        printf("SLT BSID %d service %d %d.%d %s category %d protected %d flags 0x%x\n",
               bsid, p->number, p->major, p->minor, p->name, p->service_type, p->access_controlled, flags);
        if ((p->access_controlled || (flags & A3_PROTECTED)) && (vcount[p->number] || acount[p->number])) {
            fprintf(stderr, "unexpected protected service output: %d\n", p->number);
            failed = 1;
        }
    }
    for (int s = 0; s < 65536; s++)
        if (vcount[s] || acount[s])
            printf("service %d: %ld video (%ld key, %.2f s span), %ld audio\n", s, vcount[s], keys[s],
                   (end_v[s] - first_v[s]) / 1e6, acount[s]);
    if (vout) fclose(vout);
    if (aout) fclose(aout);
    a3_free(a3);
    return failed;
}
