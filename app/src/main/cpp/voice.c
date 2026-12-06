// Voice search: the app's bridge to whisper.cpp (voice/Whisper.kt).
// The model is read straight from the APK's assets (stored uncompressed, see
// app/voice.gradle); what was said comes back as UTF-8 bytes, not a Java
// string, as JNI's own strings are "modified" UTF-8.

#include <jni.h>
#include <math.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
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
