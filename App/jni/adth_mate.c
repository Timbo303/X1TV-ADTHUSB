// SPDX-License-Identifier: GPL-2.0-only
#include "../../HDTVMate/hdtvmate.h"
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>

static JavaVM *g_jvm = NULL;
static jclass g_cls = NULL;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_jvm = vm;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK) {
        jclass local = (*env)->FindClass(env, "com/adth/driver/endeavoursl3000/Endeavour");
        if (local) g_cls = (*env)->NewGlobalRef(env, local);
    }
    return JNI_VERSION_1_6;
}

static JNIEnv *get_env(int *attached) {
    *attached = 0;
    if (!g_jvm) return NULL;
    JNIEnv *env = NULL;
    if ((*g_jvm)->GetEnv(g_jvm, (void **)&env, JNI_VERSION_1_6) == JNI_EDETACHED) {
        if ((*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) == 0) *attached = 1;
    }
    return env;
}

static void release_env(int attached) {
    if (attached && g_jvm) (*g_jvm)->DetachCurrentThread(g_jvm);
}

struct BDCMate {
    int fd;
    int standard;
};

BDCMate *bdc_mate_open_fd(int fd, const char *opts, char *error, int cap) {
    (void)opts;
    int att = 0;
    JNIEnv *env = get_env(&att);
    if (!env || !g_cls) {
        if (error && cap > 0) snprintf(error, (size_t)cap, "Endeavour JNI class not loaded");
        release_env(att);
        return NULL;
    }
    jmethodID mid = (*env)->GetStaticMethodID(env, g_cls, "bridgeOpen", "(I)I");
    if (!mid) {
        if (error && cap > 0) snprintf(error, (size_t)cap, "Endeavour.bridgeOpen missing");
        release_env(att);
        return NULL;
    }
    jint ok = (*env)->CallStaticIntMethod(env, g_cls, mid, (jint)fd);
    release_env(att);
    if (!ok) {
        if (error && cap > 0) snprintf(error, (size_t)cap, "Endeavour.init failed");
        return NULL;
    }
    BDCMate *m = calloc(1, sizeof *m);
    if (m) m->fd = fd;
    return m;
}

void bdc_mate_close(BDCMate *m) {
    if (!m) return;
    int att = 0;
    JNIEnv *env = get_env(&att);
    if (env && g_cls) {
        jmethodID mid = (*env)->GetStaticMethodID(env, g_cls, "bridgeClose", "()V");
        if (mid) (*env)->CallStaticVoidMethod(env, g_cls, mid);
    }
    release_env(att);
    free(m);
}

int bdc_mate_tune(BDCMate *m, int hz, int standard, const int *plps, int plp_count) {
    if (!m) return -1;
    int att = 0;
    JNIEnv *env = get_env(&att);
    if (!env || !g_cls) { release_env(att); return -1; }
    jmethodID mid = (*env)->GetStaticMethodID(env, g_cls, "bridgeTune", "(II[II)I");
    if (!mid) { release_env(att); return -1; }
    jintArray jplps = NULL;
    if (plps && plp_count > 0) {
        jplps = (*env)->NewIntArray(env, plp_count);
        if (jplps) (*env)->SetIntArrayRegion(env, jplps, 0, plp_count, (const jint *)plps);
    }
    jint res = (*env)->CallStaticIntMethod(env, g_cls, mid, (jint)hz, (jint)standard, jplps, (jint)plp_count);
    if (jplps) (*env)->DeleteLocalRef(env, jplps);
    release_env(att);
    if (res == 0) m->standard = standard;
    return (int)res;
}

int bdc_mate_select_plps(BDCMate *m, const int *plps, int plp_count) {
    if (!m || !plps || plp_count <= 0) return -1;
    int att = 0;
    JNIEnv *env = get_env(&att);
    if (!env || !g_cls) { release_env(att); return -1; }
    jmethodID mid = (*env)->GetStaticMethodID(env, g_cls, "bridgeSelectPlps", "([II)I");
    if (!mid) { release_env(att); return -1; }
    jintArray jplps = (*env)->NewIntArray(env, plp_count);
    if (!jplps) { release_env(att); return -1; }
    (*env)->SetIntArrayRegion(env, jplps, 0, plp_count, (const jint *)plps);
    jint res = (*env)->CallStaticIntMethod(env, g_cls, mid, jplps, (jint)plp_count);
    (*env)->DeleteLocalRef(env, jplps);
    release_env(att);
    return (int)res;
}

int bdc_mate_status(BDCMate *m, BDCMateStatus *s) {
    if (!m || !s) return -1;
    memset(s, 0, sizeof *s);
    s->standard = m->standard;
    int att = 0;
    JNIEnv *env = get_env(&att);
    if (!env || !g_cls) { release_env(att); return -1; }
    jmethodID mid = (*env)->GetStaticMethodID(env, g_cls, "bridgeStatus", "(I[D)I");
    if (!mid) { release_env(att); return -1; }
    jdoubleArray jout = (*env)->NewDoubleArray(env, 7);
    if (!jout) { release_env(att); return -1; }
    jint res = (*env)->CallStaticIntMethod(env, g_cls, mid, (jint)m->standard, jout);
    if (res == 0) {
        jdouble v[7] = {0};
        (*env)->GetDoubleArrayRegion(env, jout, 0, 7, v);
        s->locked = v[0] != 0.0;
        s->snr_valid = v[1] != 0.0;
        s->snr_db = v[2];
        s->rssi_valid = v[3] != 0.0;
        s->rssi_dbm = v[4];
        s->per_valid = v[5] != 0.0;
        s->per = v[6];
    }
    (*env)->DeleteLocalRef(env, jout);
    release_env(att);
    return (int)res;
}

int bdc_mate_signaling(BDCMate *m, BDCMateSignaling *g, uint8_t *detail, int cap) {
    (void)detail; (void)cap;
    if (!m || !g) return -1;
    memset(g, 0, sizeof *g);
    BDCMateStatus st;
    if (bdc_mate_status(m, &st) == 0 && st.locked) {
        g->bootstrap_valid = 1;
        g->basic_valid = 1;
    }
    return 0;
}
