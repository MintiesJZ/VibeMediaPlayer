package com.saicmotor.media.voice

import android.content.Context
import android.content.res.AssetManager
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.Executors

/** whisper.cpp, through app/src/main/cpp/voice.c. */
internal object WhisperJni {
    init { System.loadLibrary("voice") }

    @JvmStatic external fun load(assets: AssetManager, path: String): Long
    @JvmStatic external fun transcribe(handle: Long, samples: FloatArray, hint: String, threads: Int): ByteArray?
    @JvmStatic external fun free(handle: Long)
}

/**
 * Whisper in the app: its base English model, from the APK's assets, loaded
 * as listening starts and let go of when Search is left.  Its work runs on a
 * thread of its own, one job at a time, so the screen never waits for it.
 */
class WhisperSpeech(context: Context) : SpeechToText {
    private val assets = context.applicationContext.assets
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "CarMedia.Voice") }.asCoroutineDispatcher()
    /** The loaded model; only touched on [worker]. */
    private var handle = 0L

    override suspend fun prepare() {
        withContext(worker) { load() }
    }

    override suspend fun transcribe(samples: FloatArray, hint: String): String = withContext(worker) {
        load()
        WhisperJni.transcribe(handle, samples, hint, THREADS)?.toString(Charsets.UTF_8).orEmpty()
    }

    override fun release() {
        worker.executor.execute {
            if (handle != 0L) {
                WhisperJni.free(handle)
                handle = 0L
            }
        }
    }

    private fun load() {
        if (handle != 0L) return
        val started = SystemClock.elapsedRealtime()
        handle = WhisperJni.load(assets, MODEL)
        check(handle != 0L) { "the model didn't load" }
        Log.i(TAG, String.format(Locale.US, "Voice search — Whisper's model loaded in %.1f s",
            (SystemClock.elapsedRealtime() - started) / 1000.0))
    }

    companion object {
        const val MODEL = "whisper/ggml-base.en-q5_1.bin"
        private const val TAG = "CarMedia.Voice"
        /**
         * The head unit has two fast cores (Cortex-A72) and four slow ones
         * (A35).  Timed on it: 2 threads encode a clip about as fast as 6, and
         * write the words faster; the slow cores only hold the fast ones up.
         * voice.c keeps Whisper to the fast ones (`keep_to_fastest_cores`).
         */
        private val THREADS = minOf(2, Runtime.getRuntime().availableProcessors())
    }
}
