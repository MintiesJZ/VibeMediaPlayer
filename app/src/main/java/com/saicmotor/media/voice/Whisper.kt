package com.saicmotor.media.voice

import android.content.Context
import android.content.res.AssetManager
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/** whisper.cpp, through app/src/main/cpp/voice.c. */
internal object WhisperJni {
    init { System.loadLibrary("voice") }

    @JvmStatic external fun load(assets: AssetManager, path: String): Long
    @JvmStatic external fun transcribe(handle: Long, samples: FloatArray, hint: String, threads: Int): ByteArray?
    @JvmStatic external fun free(handle: Long)
}

/**
 * Whisper in the app: its tiny English model, from the APK's assets, loaded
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
        handle = WhisperJni.load(assets, MODEL)
        check(handle != 0L) { "the model didn't load" }
    }

    companion object {
        const val MODEL = "whisper/ggml-tiny.en-q5_1.bin"
        /** The head unit has two fast cores and four slow ones. */
        private val THREADS = minOf(4, Runtime.getRuntime().availableProcessors())
    }
}
