// Voice search: the app's bridge to whisper.cpp (voice/Whisper.kt).
// The model is read straight from the APK's assets (stored uncompressed, see
// app/voice.gradle); what was said comes back as UTF-8 bytes, not a Java
// string, as JNI's own strings are "modified" UTF-8.

#ifndef _GNU_SOURCE
#define _GNU_SOURCE     // sched_setaffinity, CPU_SET
#endif
#include <jni.h>
#include <math.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include "whisper.h"

// Whisper's encoder works on 30 s of sound (1500 frames, 50 a second) however
// short the clip.  Told how much there is, with some to spare, it does a
// fraction of the work, and hears the same in a short clip.  Below 384 frames
// (7.7 s) it sometimes went on making words up instead.
static int audio_context(jsize samples) {
    int frames = (int) ((int64_t) samples * 50 / WHISPER_SAMPLE_RATE) + 64;
    frames = (frames + 63) / 64 * 64;
    if (frames < 384) frames = 384;
    return frames >= 1500 ? 0 : frames;
}

// Told only a few seconds of sound, Whisper sometimes says what it heard again
// and again, "Daft Punk, Daft Punk, …", until it runs out of words: seconds on
// the head unit, and the box full of it (1.0.24-pre2).  So once the words start
// over (the last few tokens the same as the ones before them), nothing but the
// end may come next.  VoiceText.search keeps the first time.
static void stop_repeats(struct whisper_context *ctx, struct whisper_state *state,
                         const whisper_token_data *tokens, int n_tokens, float *logits, void *user) {
    (void) state;
    (void) user;
    for (int k = 1; 2 * k <= n_tokens; k++) {
        int same = 1;
        for (int i = 0; i < k && same; i++) same = tokens[n_tokens - 1 - i].id == tokens[n_tokens - 1 - k - i].id;
        if (!same) continue;
        whisper_token eot = whisper_token_eot(ctx);
        int vocab = whisper_n_vocab(ctx);
        for (int t = 0; t < vocab; t++) if (t != eot) logits[t] = -INFINITY;
        return;
    }
}

// Whisper's threads share out each step of the work, so one on a slow core
// holds up the other.  The head unit has two fast cores (Cortex-A72) and four
// slow ones (A35), and Android can put a thread on a slow one.  So the thread
// that runs Whisper keeps to the fastest cores, and the threads Whisper
// starts from it do too (they inherit it).  Timed on the head unit with the
// app's settings, it saves only ~0.3 s (5.1 s → 4.8 s with q5_1): most of a
// search's time is the hint (CLAUDE.md, "Voice search").
static void keep_to_fastest_cores(void) {
    static cpu_set_t fastest;
    static int found = -1;     // how many; -1 until looked for
    if (found < 0) {
        long most = 0;
        int cores = (int) sysconf(_SC_NPROCESSORS_CONF);
        CPU_ZERO(&fastest);
        for (int c = 0; c < cores && c < CPU_SETSIZE; c++) {
            char path[96];
            snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", c);
            FILE *f = fopen(path, "r");
            if (f == NULL) continue;
            long khz = 0;
            if (fscanf(f, "%ld", &khz) != 1) khz = 0;
            fclose(f);
            if (khz > most) {
                most = khz;
                CPU_ZERO(&fastest);
            }
            if (khz == most && khz > 0) CPU_SET(c, &fastest);
        }
        found = CPU_COUNT(&fastest);
        __android_log_print(ANDROID_LOG_INFO, "CarMedia.Voice", "Voice search — Whisper keeps to the %d fastest of %d cores",
                            found, cores);
    }
    if (found > 0 && sched_setaffinity(0, sizeof fastest, &fastest) != 0) {
        __android_log_print(ANDROID_LOG_WARN, "CarMedia.Voice", "Voice search — couldn't keep Whisper to the fastest cores");
    }
}

JNIEXPORT jlong JNICALL
Java_com_saicmotor_media_voice_WhisperJni_load(JNIEnv *env, jclass cls, jobject assets, jstring path) {
    (void) cls;
    AAssetManager *manager = AAssetManager_fromJava(env, assets);
    const char *name = (*env)->GetStringUTFChars(env, path, NULL);
    AAsset *asset = AAssetManager_open(manager, name, AASSET_MODE_BUFFER);
    (*env)->ReleaseStringUTFChars(env, path, name);
    if (asset == NULL) return 0;

    struct whisper_context *ctx = NULL;
    const void *data = AAsset_getBuffer(asset);
    if (data != NULL) {
        struct whisper_context_params params = whisper_context_default_params();
        params.use_gpu = false;
        // Copies the model into its own memory: the asset isn't needed afterwards.
        ctx = whisper_init_from_buffer_with_params((void *) data, (size_t) AAsset_getLength64(asset), params);
    }
    AAsset_close(asset);
    return (jlong) (intptr_t) ctx;
}

JNIEXPORT jbyteArray JNICALL
Java_com_saicmotor_media_voice_WhisperJni_transcribe(JNIEnv *env, jclass cls, jlong handle,
                                                    jfloatArray samples, jstring hint, jint threads) {
    (void) cls;
    struct whisper_context *ctx = (struct whisper_context *) (intptr_t) handle;
    if (ctx == NULL) return NULL;

    struct whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads        = threads;
    params.language         = "en";
    params.translate        = false;
    params.no_context       = true;
    params.single_segment   = true;
    params.no_timestamps    = true;
    params.max_tokens       = 48;
    // One go: no trying again "warmer" when it doesn't like what it heard.
    // Each try is the whole of the words again, seconds on the head unit, and
    // a search of a few words gains nothing from it.
    params.temperature_inc  = 0.0f;
    params.suppress_blank   = true;
    params.suppress_nst     = true;
    params.logits_filter_callback = stop_repeats;
    params.print_progress   = false;
    params.print_realtime   = false;
    params.print_special    = false;
    params.print_timestamps = false;

    const char *prompt = hint != NULL ? (*env)->GetStringUTFChars(env, hint, NULL) : NULL;
    params.initial_prompt = (prompt != NULL && prompt[0] != '\0') ? prompt : NULL;

    jsize count = (*env)->GetArrayLength(env, samples);
    params.audio_ctx = audio_context(count);
    jfloat *pcm = (*env)->GetFloatArrayElements(env, samples, NULL);
    keep_to_fastest_cores();
    struct timespec start, end;
    clock_gettime(CLOCK_MONOTONIC, &start);
    int failed = whisper_full(ctx, params, pcm, count);
    clock_gettime(CLOCK_MONOTONIC, &end);
    (*env)->ReleaseFloatArrayElements(env, samples, pcm, JNI_ABORT);
    if (prompt != NULL) (*env)->ReleaseStringUTFChars(env, hint, prompt);
    // How long, never what was heard (song titles stay out of the log).
    __android_log_print(ANDROID_LOG_INFO, "CarMedia.Voice", "Voice search — Whisper took %.1f s (%d threads, %d frames)",
                        (double) (end.tv_sec - start.tv_sec) + (end.tv_nsec - start.tv_nsec) / 1e9,
                        threads, params.audio_ctx > 0 ? params.audio_ctx : 1500);
    if (failed) return NULL;

    size_t length = 0;
    int segments = whisper_full_n_segments(ctx);
    for (int i = 0; i < segments; i++) length += strlen(whisper_full_get_segment_text(ctx, i));
    jbyteArray text = (*env)->NewByteArray(env, (jsize) length);
    if (text == NULL) return NULL;
    jsize at = 0;
    for (int i = 0; i < segments; i++) {
        const char *part = whisper_full_get_segment_text(ctx, i);
        jsize n = (jsize) strlen(part);
        (*env)->SetByteArrayRegion(env, text, at, n, (const jbyte *) part);
        at += n;
    }
    return text;
}

JNIEXPORT void JNICALL
Java_com_saicmotor_media_voice_WhisperJni_free(JNIEnv *env, jclass cls, jlong handle) {
    (void) env;
    (void) cls;
    if (handle != 0) whisper_free((struct whisper_context *) (intptr_t) handle);
}
