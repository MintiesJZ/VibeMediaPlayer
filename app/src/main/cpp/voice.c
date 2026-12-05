// Voice search: the app's bridge to whisper.cpp (voice/Whisper.kt).
// The model is read straight from the APK's assets (stored uncompressed, see
// app/voice.gradle); what was said comes back as UTF-8 bytes, not a Java
// string, as JNI's own strings are "modified" UTF-8.

#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include "whisper.h"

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
    params.suppress_blank   = true;
    params.suppress_nst     = true;
    params.print_progress   = false;
    params.print_realtime   = false;
    params.print_special    = false;
    params.print_timestamps = false;

    const char *prompt = hint != NULL ? (*env)->GetStringUTFChars(env, hint, NULL) : NULL;
    params.initial_prompt = (prompt != NULL && prompt[0] != '\0') ? prompt : NULL;

    jsize count = (*env)->GetArrayLength(env, samples);
    jfloat *pcm = (*env)->GetFloatArrayElements(env, samples, NULL);
    int failed = whisper_full(ctx, params, pcm, count);
    (*env)->ReleaseFloatArrayElements(env, samples, pcm, JNI_ABORT);
    if (prompt != NULL) (*env)->ReleaseStringUTFChars(env, hint, prompt);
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
