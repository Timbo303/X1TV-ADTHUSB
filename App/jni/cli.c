// SPDX-License-Identifier: GPL-2.0-only
// Engine bench for an adb root shell (stock TV stopped):
//   x1tv-cli scan [rf ...]            scan RF channels (default 2..36)
//   x1tv-cli zap rf[:program][@3[/plp,plp]] ...   time select -> first keyframe / audio unit
//   x1tv-cli objects rf[:program][@3[/plps]] seconds [dir]   guide/signaling files and A/V counts
#include "engine.h"
#include <dirent.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

static int rf_hz(int rf) {
    if (rf >= 2 && rf <= 4) return (57 + 6 * (rf - 2)) * 1000000;
    if (rf >= 5 && rf <= 6) return (79 + 6 * (rf - 5)) * 1000000;
    if (rf >= 7 && rf <= 13) return (177 + 6 * (rf - 7)) * 1000000;
    if (rf >= 14 && rf <= 36) return (473 + 6 * (rf - 14)) * 1000000;
    return 0;
}

static double now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000.0 + t.tv_nsec / 1e6;
}

static int open_tuner(void) {
    DIR *dir = opendir("/sys/bus/usb/devices");
    struct dirent *entry;
    while (dir && (entry = readdir(dir))) {
        char path[300], v[4][32];
        const char *names[] = {"idVendor", "idProduct", "busnum", "devnum"};
        int ok = 1;
        for (int i = 0; i < 4 && ok; i++) {
            snprintf(path, sizeof path, "/sys/bus/usb/devices/%s/%s", entry->d_name, names[i]);
            FILE *f = fopen(path, "r");
            ok = f && fgets(v[i], sizeof v[i], f);
            if (f) fclose(f);
        }
        if (!ok || strtoul(v[0], 0, 16) != 0x048d || strtoul(v[1], 0, 16) != 0x9306) continue;
        snprintf(path, sizeof path, "/dev/bus/usb/%03lu/%03lu", strtoul(v[2], 0, 10), strtoul(v[3], 0, 10));
        closedir(dir);
        return open(path, O_RDWR | O_CLOEXEC);
    }
    if (dir) closedir(dir);
    return -1;
}

// rf[:program][@3[/plp,plp]]
static void parse_tune(const char *arg, X1Tune *t) {
    memset(t, 0, sizeof *t);
    t->standard = 1;
    t->tsid = -1;
    t->hz = rf_hz(atoi(arg));
    const char *colon = strchr(arg, ':'), *at = strchr(arg, '@'), *slash = strchr(arg, '/');
    t->program.number = colon ? atoi(colon + 1) : 0;
    if (at) t->standard = atoi(at + 1);
    for (const char *q = slash; q && t->plp_count < 4; q = strchr(q + 1, ','))
        t->plps[t->plp_count++] = atoi(q + 1);
}

static void objects(X1Engine *e, const char *arg, int seconds, const char *dir) {
    static uint8_t buffer[8 << 20];
    X1Tune t;
    parse_tune(arg, &t);
    double start = now_ms();
    uint32_t serial = x1e_select(e, &t);
    long frames[2] = {0, 0}, keys = 0, bytes[2] = {0, 0}, files = 0;
    double first[2] = {0, 0};
    int64_t pts[2][2] = {{0, 0}, {0, 0}};
    while (now_ms() - start < seconds * 1000.0) {
        for (int kind = 0; kind < 2; kind++) {
            X1Frame f;
            int n;
            while ((n = x1e_read(e, kind, buffer, sizeof buffer, &f, kind ? 0 : 5)) > 0) {
                if (f.serial != serial) continue;
                if (!frames[kind]) {
                    first[kind] = now_ms() - start;
                    x1e_mark_presented(e, serial, kind);
                    pts[kind][0] = f.pts_us;
                    printf("first %s %.0f ms codec %d size %d flags %d\n", kind ? "audio" : "video", first[kind], f.codec, n, f.flags);
                }
                pts[kind][1] = f.pts_us;
                frames[kind]++;
                bytes[kind] += n;
                if (!kind && (f.flags & X1_FLAG_KEY)) keys++;
            }
        }
        int service, size;
        char name[160], type[96];
        uint8_t *data;
        while ((size = x1e_next_object(e, &service, NULL, name, sizeof name, type, sizeof type, &data)) > 0) {
            printf("  %7.0f ms  svc %5d  %-56s %-40s %7d B\n", now_ms() - start, service, name, type, size);
            files++;
            if (dir) {
                char path[512], clean[200];
                snprintf(clean, sizeof clean, "%s", name);
                for (char *c = clean; *c; c++) if (*c == '/') *c = '_';
                snprintf(path, sizeof path, "%s/%s", dir, clean);
                FILE *out = fopen(path, "wb");
                if (out) { fwrite(data, 1, (size_t)size, out); fclose(out); }
            }
            free(data);
        }
    }
    X1Status s;
    x1e_status(e, &s, 1);
    printf("%s: tuned %d ms, %ld files, video %ld frames (%ld key, %.1f s, %.0f kb/s), audio %ld frames (%.1f s), SNR %.1f\n",
           arg, s.ms_to_tuned, files, frames[0], keys, (pts[0][1] - pts[0][0]) / 1e6, bytes[0] * 8.0 / seconds / 1000,
           frames[1], (pts[1][1] - pts[1][0]) / 1e6, s.snr_db);
}

int main(int argc, char **argv) {
    if (argc < 2) { fprintf(stderr, "usage: x1tv-cli scan [rf...] | zap rf[:program]...\n"); return 2; }
    int fd = open_tuner();
    if (fd < 0) { fprintf(stderr, "tuner not found\n"); return 1; }
    char error[256];
    double t0 = now_ms();
    X1Engine *e = x1e_open(fd, error, sizeof error);
    if (!e) { fprintf(stderr, "%s\n", error); return 1; }
    printf("engine open %.0f ms\n", now_ms() - t0);
    if (!strcmp(argv[1], "scan")) {
        int list[64], n = 0;
        for (int i = 2; i < argc; i++) list[n++] = atoi(argv[i]);
        if (!n) for (int rf = 2; rf <= 36; rf++) list[n++] = rf;
        double all = now_ms();
        for (int i = 0; i < n; i++) {
            X1Program p[32];
            int tsid, count;
            double snr, start = now_ms();
            int plps[4], plp_count;
            int std = x1e_scan(e, list[i] < 0 ? -rf_hz(-list[i]) : rf_hz(list[i]), &tsid, p, 32, &count, &snr, plps, &plp_count);
            if (list[i] < 0) list[i] = -list[i];
            printf("RF %2d: %s  %.0f ms", list[i], std == 1 ? "ATSC 1.0" : std == 3 ? "ATSC 3.0" : "--", now_ms() - start);
            if (std) printf("  id %d  SNR %.1f dB  %d services", tsid, snr, count);
            for (int k = 0; k < plp_count; k++) printf("%s%d", k ? "," : "  PLPs ", plps[k]);
            X1Status st; x1e_status(e, &st, 0); printf("  [%llu bytes]", (unsigned long long)st.bytes);
            printf("\n");
            for (int k = 0; k < count; k++)
                printf("    %d.%d %-8s prog %d  v %d/0x%02x  a %d/0x%02x%s%s%s%s%s cat %d\n", p[k].major, p[k].minor, p[k].name,
                       p[k].number, p[k].vpid, p[k].vtype, p[k].apid, p[k].atype,
                       p[k].hidden ? " hidden" : "", p[k].access_controlled ? " protected" : "",
                       p[k].delivery & 2 ? " broadcast" : "", p[k].delivery & 4 ? " internet" : "",
                       p[k].delivery & 8 ? " app" : "", p[k].service_type);
            fflush(stdout);
        }
        printf("scan %.1f s\n", (now_ms() - all) / 1000);
    } else if (!strcmp(argv[1], "zap")) {
        static uint8_t buffer[8 << 20];
        for (int round = 0; round < 2; round++) {
            for (int i = 2; i < argc; i++) {
                X1Tune t;
                parse_tune(argv[i], &t);
                double start = now_ms(), video = 0, audio = 0;
                uint32_t serial = x1e_select(e, &t);
                X1Frame f;
                while (now_ms() - start < 4000 && (!video || !audio)) {
                    if (!video && x1e_read(e, 0, buffer, sizeof buffer, &f, 5) > 0 && f.serial == serial) video = now_ms() - start;
                    if (!audio && x1e_read(e, 1, buffer, sizeof buffer, &f, 5) > 0 && f.serial == serial) audio = now_ms() - start;
                }
                X1Status s;
                x1e_status(e, &s, 0);
                printf("zap %-6s tuned %4d ms  first keyframe %5.0f ms  first audio %5.0f ms%s\n", argv[i],
                       s.ms_to_tuned, video, audio, s.same_multiplex ? "  (same mux, cache)" : "");
                usleep(1500000);   // Let caches fill like a viewer pausing on a channel.
            }
        }
    }
    else if (!strcmp(argv[1], "objects") && argc >= 4) objects(e, argv[2], atoi(argv[3]), argc > 4 ? argv[4] : NULL);
    x1e_close(e);
    close(fd);
    return 0;
}
