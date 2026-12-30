// SPDX-License-Identifier: GPL-2.0-only
// JNI surface of the X1 TV engine (net.djrtechnologies.x1tv.Engine).
#include "engine.h"
#include <jni.h>
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define FN(name) Java_net_djrtechnologies_x1tv_Engine_##name

static X1Engine *E(jlong h) { return (X1Engine *)(intptr_t)h; }

JNIEXPORT jlong JNICALL FN(nativeOpen)(JNIEnv *env, jclass c, jint fd, jobjectArray error) {
    char message[256] = {0};
    X1Engine *e = x1e_open(fd, message, sizeof message);
    if (!e && error && (*env)->GetArrayLength(env, error) > 0)
        (*env)->SetObjectArrayElement(env, error, 0, (*env)->NewStringUTF(env, message));
    return (jlong)(intptr_t)e;
}

JNIEXPORT void JNICALL FN(nativeClose)(JNIEnv *env, jclass c, jlong h) { x1e_close(E(h)); }

JNIEXPORT jint JNICALL FN(nativeBroadband)(JNIEnv *env, jclass c, jlong h, jint serial, jint service,
                                           jint kind, jbyteArray init, jbyteArray segment) {
    jbyte *header = (*env)->GetByteArrayElements(env, init, NULL);
    if (!header) return -1;
    jbyte *data = (*env)->GetByteArrayElements(env, segment, NULL);
    int count = -1;
    if (data) {
        count = x1e_broadband(E(h), serial, service, kind, (uint8_t *)header, (*env)->GetArrayLength(env, init),
                              (uint8_t *)data, (*env)->GetArrayLength(env, segment));
        (*env)->ReleaseByteArrayElements(env, segment, data, JNI_ABORT);
    }
    (*env)->ReleaseByteArrayElements(env, init, header, JNI_ABORT);
    return count;
}

JNIEXPORT jint JNICALL FN(nativeSelect)(JNIEnv *env, jclass c, jlong h, jintArray spec, jstring name) {
    // spec: hz, standard, tsid, plpCount, plp0..3, number, major, minor, vpid, vtype, apid, atype
    jint v[15] = {0};
    if ((*env)->GetArrayLength(env, spec) < 15) return 0;
    (*env)->GetIntArrayRegion(env, spec, 0, 15, v);
    X1Tune t;
    memset(&t, 0, sizeof t);
    t.hz = v[0]; t.standard = v[1]; t.tsid = v[2];
    t.plp_count = v[3] < 0 ? 0 : v[3] > 4 ? 4 : v[3];
    for (int i = 0; i < 4; i++) t.plps[i] = v[4 + i];
    t.program.number = v[8]; t.program.major = v[9]; t.program.minor = v[10];
    t.program.vpid = v[11]; t.program.vtype = v[12]; t.program.apid = v[13]; t.program.atype = v[14];
    if (name) {
        const char *s = (*env)->GetStringUTFChars(env, name, NULL);
        if (s) { snprintf(t.program.name, sizeof t.program.name, "%s", s); (*env)->ReleaseStringUTFChars(env, name, s); }
    }
    return (jint)x1e_select(E(h), &t);
}

JNIEXPORT void JNICALL FN(nativeStop)(JNIEnv *env, jclass c, jlong h) { x1e_stop(E(h)); }

JNIEXPORT jstring JNICALL FN(nativeTracks)(JNIEnv *env, jclass c, jlong h) {
    char text[4096];
    x1e_tracks(E(h), text, sizeof text);
    return (*env)->NewStringUTF(env, text);
}

JNIEXPORT jstring JNICALL FN(nativePids)(JNIEnv *env, jclass c, jlong h) {
    static char text[24576];   // one caller: the UI thread
    x1e_pids(E(h), text, sizeof text);
    return (*env)->NewStringUTF(env, text);
}

JNIEXPORT jint JNICALL FN(nativeSelectAudio)(JNIEnv *env, jclass c, jlong h, jint pid) { return x1e_select_audio(E(h), pid); }

JNIEXPORT void JNICALL FN(nativeText)(JNIEnv *env, jclass c, jlong h, jint tsi) { x1e_text(E(h), tsi); }

// The codec, then the headers (Engine.headers); null when none have been carried yet.
JNIEXPORT jbyteArray JNICALL FN(nativeHeaders)(JNIEnv *env, jclass c, jlong h, jint service, jint kind) {
    uint8_t buf[4097];
    int codec = 0, n = x1e_headers(E(h), service, kind, &codec, buf + 1, (int)sizeof buf - 1);
    if (n <= 0) return NULL;
    buf[0] = (uint8_t)codec;
    jbyteArray out = (*env)->NewByteArray(env, n + 1);
    if (out) (*env)->SetByteArrayRegion(env, out, 0, n + 1, (const jbyte *)buf);
    return out;
}

// meta: [0]=pts us, [1]=serial. Returns the size, 0 on timeout, -1 if the buffer is too small.
JNIEXPORT jint JNICALL FN(nativeReadText)(JNIEnv *env, jclass c, jlong h, jobject buffer, jlongArray meta, jint timeout) {
    uint8_t *data = (*env)->GetDirectBufferAddress(env, buffer);
    jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer);
    if (!data || capacity <= 0) return 0;
    int64_t pts = 0;
    uint32_t serial = 0;
    int n = x1e_read_text(E(h), data, (int)capacity, &pts, &serial, timeout);
    if (n != 0) {
        jlong v[2] = {(jlong)pts, (jlong)serial};
        (*env)->SetLongArrayRegion(env, meta, 0, 2, v);
    }
    return n;
}

// spec: number, vpid, vtype, apid, atype (null = view off)
JNIEXPORT jint JNICALL FN(nativeView)(JNIEnv *env, jclass c, jlong h, jint view, jintArray spec, jboolean audio) {
    X1Program p;
    memset(&p, 0, sizeof p);
    if (spec && (*env)->GetArrayLength(env, spec) >= 5) {
        jint v[5];
        (*env)->GetIntArrayRegion(env, spec, 0, 5, v);
        p.number = v[0]; p.vpid = v[1]; p.vtype = v[2]; p.apid = v[3]; p.atype = v[4];
    }
    return (jint)x1e_view(E(h), view, &p, audio);
}

// meta: [0]=pts us, [1]=codec, [2]=flags, [3]=serial, [4]=size needed
JNIEXPORT jint JNICALL FN(nativeRead)(JNIEnv *env, jclass c, jlong h, jint kind, jobject buffer, jlongArray meta, jint timeout) {
    uint8_t *data = (*env)->GetDirectBufferAddress(env, buffer);
    jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer);
    if (!data || capacity <= 0) return 0;
    X1Frame f;
    memset(&f, 0, sizeof f);
    int n = x1e_read(E(h), kind, data, (int)capacity, &f, timeout);
    if (n != 0) {
        jlong m[6] = {f.pts_us, f.codec, f.flags, (jlong)f.serial, f.size, f.backlog_us};
        (*env)->SetLongArrayRegion(env, meta, 0, (*env)->GetArrayLength(env, meta) >= 6 ? 6 : 5, m);
    }
    return n;
}

JNIEXPORT void JNICALL FN(nativeMarkPresented)(JNIEnv *env, jclass c, jlong h, jint serial, jint kind) {
    x1e_mark_presented(E(h), (uint32_t)serial, kind);
}

// out: serial, standard, locked, snrValid, snr, rssiValid, rssi, tsid, programs,
//      msTuned, msVideo, msAudio, sameMux, bytes, continuityErrors
JNIEXPORT void JNICALL FN(nativeStatus)(JNIEnv *env, jclass c, jlong h, jboolean signal, jdoubleArray out,
                                        jintArray monitor, jbyteArray data) {
    X1Status s;
    X1Monitor m;
    x1e_monitor(E(h), &s, signal, monitor ? &m : NULL);
    jdouble v[34] = {s.serial, s.standard, s.locked, s.snr_valid, s.snr_db, s.rssi_valid, s.rssi_dbm, s.tsid,
                     s.program_count, s.ms_to_tuned, s.ms_to_first_video, s.ms_to_first_audio,
                     s.same_multiplex, (double)s.bytes, (double)s.continuity_errors, (double)s.sample_ns,
                     s.ts_bps, s.ips[0], s.ports[0], s.ips[1], s.ports[1], s.ips[2], s.ports[2],
                     s.sq_valid, s.sq,
                     s.rate_bps[0], s.rate_bps[1], s.rate_bps[2], s.rate_bps[3], s.rate_bps[4], s.rate_seconds, s.rate_clock, s.media_bps[0], s.media_bps[1]};
    int len = (*env)->GetArrayLength(env, out);
    (*env)->SetDoubleArrayRegion(env, out, 0, len < 34 ? len : 34, v);
    if (!monitor || !data || !m.valid) return;
    BDCMateSignaling *g = &m.l1;
    BDCMateStatus *b = &m.status;
    jint fields[36] = {1, b->chip_id, (jint)b->firmware, b->plp_count, m.signaling, g->sync_state,
        g->bootstrap_valid, g->bootstrap_bandwidth, g->bootstrap_bandwidth_diff, g->emergency_wakeup,
        g->basic_valid, g->detail_valid, g->detail_size, g->detail_read_status, g->preamble_parameters_valid};
    for (int i = 0, at = 16; i < b->plp_count && i < 4; i++) {
        fields[at++] = b->plp_ids[i]; fields[at++] = b->plp_locked[i];
        fields[at++] = b->plp_modulation[i]; fields[at++] = b->plp_coderate[i]; fields[at++] = b->plp_fec[i];
    }
    (*env)->SetIntArrayRegion(env, monitor, 0, 36, fields);
    (*env)->SetByteArrayRegion(env, data, 0, 29, (jbyte *)g->basic_registers);
    (*env)->SetByteArrayRegion(env, data, 29, 3, (jbyte *)g->preamble_registers);
    if (g->detail_size > 0) (*env)->SetByteArrayRegion(env, data, 32, g->detail_size, (jbyte *)m.detail);
}

static void json_string(char *out, size_t cap, size_t *at, const char *s) {
    *at += (size_t)snprintf(out + *at, cap - *at, "\"");
    for (; *s && *at + 8 < cap; s++) {
        unsigned char ch = (unsigned char)*s;
        if (ch == '"' || ch == '\\') *at += (size_t)snprintf(out + *at, cap - *at, "\\%c", ch);
        else if (ch < 0x20) continue;
        else out[(*at)++] = (char)ch;
    }
    *at += (size_t)snprintf(out + *at, cap - *at, "\"");
}

// Returns {"standard":1,"id":2129,"snr":22.1,"plps":[0,1],"services":[{...}],
//          "a3":{"bootstrap":1,"l1":1,"snr":4.2,"rssi":-71.5}} (a3 snr/rssi only when measured)
JNIEXPORT jstring JNICALL FN(nativeScan)(JNIEnv *env, jclass c, jlong h, jint hz) {
    X1Program p[48];
    int id, count, plps[4], plp_count;
    double snr;
    int standard = x1e_scan(E(h), hz, &id, p, 48, &count, &snr, plps, &plp_count);
    static char json[32768];
    size_t at = (size_t)snprintf(json, sizeof json, "{\"standard\":%d,\"id\":%d,\"snr\":%.1f,\"plps\":[", standard, id, snr);
    for (int i = 0; i < plp_count; i++) at += (size_t)snprintf(json + at, sizeof json - at, "%s%d", i ? "," : "", plps[i]);
    at += (size_t)snprintf(json + at, sizeof json - at, "],\"services\":[");
    for (int i = 0; i < count && at + 400 < sizeof json; i++) {
        at += (size_t)snprintf(json + at, sizeof json - at,
            "%s{\"number\":%d,\"major\":%d,\"minor\":%d,\"vpid\":%d,\"vtype\":%d,\"apid\":%d,\"atype\":%d,"
            "\"hidden\":%d,\"protected\":%d,\"type\":%d,\"delivery\":%d,\"name\":", i ? "," : "", p[i].number, p[i].major,
            p[i].minor, p[i].vpid, p[i].vtype, p[i].apid, p[i].atype, p[i].hidden, p[i].access_controlled, p[i].service_type,
            p[i].delivery);
        json_string(json, sizeof json, &at, p[i].name);
        at += (size_t)snprintf(json + at, sizeof json - at, "}");
    }
    // What was seen of ATSC 3.0 on this RF, even when nothing could be listed.
    X1ScanSignal sig;
    x1e_scan_signal(E(h), &sig);
    at += (size_t)snprintf(json + at, sizeof json - at, "],\"a3\":{\"bootstrap\":%d,\"l1\":%d", sig.bootstrap, sig.l1_basic);
    if (sig.snr_valid) at += (size_t)snprintf(json + at, sizeof json - at, ",\"snr\":%.1f", sig.snr_db);
    if (sig.rssi_valid) at += (size_t)snprintf(json + at, sizeof json - at, ",\"rssi\":%.1f", sig.rssi_dbm);
    snprintf(json + at, sizeof json - at, "}}");
    return (*env)->NewStringUTF(env, json);
}

// Next guide/signaling file or null. meta[0] = name, meta[1] = content type; service in ids[0].
JNIEXPORT jbyteArray JNICALL FN(nativeNextObject)(JNIEnv *env, jclass c, jlong h, jobjectArray meta, jintArray ids) {
    char name[160], type[96];
    int service, hz;
    uint8_t *data;
    int size = x1e_next_object(E(h), &service, &hz, name, sizeof name, type, sizeof type, &data);
    if (size <= 0) return NULL;
    jbyteArray out = (*env)->NewByteArray(env, size);
    if (out) (*env)->SetByteArrayRegion(env, out, 0, size, (const jbyte *)data);
    free(data);
    (*env)->SetObjectArrayElement(env, meta, 0, (*env)->NewStringUTF(env, name));
    (*env)->SetObjectArrayElement(env, meta, 1, (*env)->NewStringUTF(env, type));
    jint v[2] = {service, hz};
    (*env)->SetIntArrayRegion(env, ids, 0, 2, v);
    return out;
}

// standard 0 stops.
JNIEXPORT jint JNICALL FN(nativeRecord)(JNIEnv *env, jclass c, jlong h, jint standard, jint number) {
    return x1e_record(E(h), standard, number);
}

JNIEXPORT jint JNICALL FN(nativeRecordTap)(JNIEnv *env, jclass c, jlong h, jint tap, jint standard, jint number) {
    return x1e_record_tap(E(h), tap, standard, number);
}

JNIEXPORT jint JNICALL FN(nativeRecordTapRead)(JNIEnv *env, jclass c, jlong h, jint tap, jobject buffer, jlongArray meta, jint timeout) {
    uint8_t *data = (*env)->GetDirectBufferAddress(env, buffer);
    jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer);
    if (!data || capacity <= 0) return 0;
    int type = 0;
    uint32_t toi = 0;
    uint64_t dropped = 0;
    int n = x1e_record_tap_read(E(h), tap, data, (int)capacity, &type, &toi, &dropped, timeout);
    jlong m[3] = {type, toi, (jlong)dropped};
    (*env)->SetLongArrayRegion(env, meta, 0, 3, m);
    return n;
}

// meta: [0]=type, [1]=toi, [2]=units dropped because the app fell behind
JNIEXPORT jint JNICALL FN(nativeRecordRead)(JNIEnv *env, jclass c, jlong h, jobject buffer, jlongArray meta, jint timeout) {
    uint8_t *data = (*env)->GetDirectBufferAddress(env, buffer);
    jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer);
    if (!data || capacity <= 0) return 0;
    int type = 0;
    uint32_t toi = 0;
    uint64_t dropped = 0;
    int n = x1e_record_read(E(h), data, (int)capacity, &type, &toi, &dropped, timeout);
    jlong m[3] = {type, toi, (jlong)dropped};
    (*env)->SetLongArrayRegion(env, meta, 0, 3, m);
    return n;
}

// A window's buffer count. The NDK has no call for it, so this uses the window's own query and
// perform entries (the fixed ANativeWindow layout of AOSP system/window.h, which GPU drivers and the
// media framework use: NATIVE_WINDOW_MIN_UNDEQUEUED_BUFFERS = 3, NATIVE_WINDOW_SET_BUFFER_COUNT = 4).
// libandroid is looked up at run time, so the library still links with only -llog -lz -lm.
struct x1_window_base { int magic, version; void *reserved[4]; void (*incRef)(void *), (*decRef)(void *); };
struct x1_window {
    struct x1_window_base common;
    const uint32_t flags;
    const int minSwapInterval, maxSwapInterval;
    const float xdpi, ydpi;
    intptr_t oem[4];
    int (*setSwapInterval)(void *, int);
    void *dequeueBuffer_DEPRECATED, *lockBuffer_DEPRECATED, *queueBuffer_DEPRECATED;
    int (*query)(const void *, int, int *);
    int (*perform)(void *, int, ...);
};

JNIEXPORT jint JNICALL FN(nativeSurfaceBuffers)(JNIEnv *env, jclass c, jobject surface, jint dequeued) {
    static void *(*from_surface)(JNIEnv *, jobject);
    static void (*release)(void *);
    if (!from_surface) {
        void *lib = dlopen("libandroid.so", RTLD_NOW);
        if (!lib) return -1;
        release = (void (*)(void *))dlsym(lib, "ANativeWindow_release");
        void *f = dlsym(lib, "ANativeWindow_fromSurface");
        if (!release || !f) return -1;
        from_surface = (void *(*)(JNIEnv *, jobject))f;
    }
    struct x1_window *w = from_surface(env, surface);
    if (!w) return -1;
    int min = 0, count = -1;
    const int magic = ('_' << 24) | ('w' << 16) | ('n' << 8) | 'd';
    if (w->common.magic == magic && w->query && w->perform && w->query(w, 3, &min) == 0 && min >= 0 && min < 8) {
        count = min + dequeued;
        if (w->perform(w, 4, (size_t)count) != 0) count = -1;
    }
    release(w);
    return count;
}
