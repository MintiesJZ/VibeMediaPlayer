package com.saicmotor.media.voice

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** What the microphone got: what was said, or why there's nothing. */
sealed class Clip {
    /** 16 kHz mono, -1 to 1. */
    class Heard(val samples: FloatArray) : Clip()
    object NothingHeard : Clip()
    /** The microphone couldn't be had (e.g. a phone call has it). */
    object Unavailable : Clip()
}

interface Microphone {
    /** Listens until the speaker's finished, or [stop] says they are, and hands over what was said. */
    suspend fun listen(stop: () -> Boolean): Clip
}

/**
 * The car's microphone: the head unit's "Built-In Mic", the one hands-free
 * calls use.  The app shares the system's user ID, so it may record without
 * asking.
 */
class CarMicrophone : Microphone {

    override suspend fun listen(stop: () -> Boolean): Clip = withContext(Dispatchers.IO) {
        val minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum <= 0) return@withContext Clip.Unavailable
        val recorder = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, RATE))
        } catch (e: RuntimeException) {
            return@withContext Clip.Unavailable
        }
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) return@withContext Clip.Unavailable
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) return@withContext Clip.Unavailable
            val ends = EndPointer()
            val frame = ShortArray(EndPointer.FRAME)
            var pcm = ShortArray(RATE * 4)
            var size = 0
            var verdict = EndPointer.Verdict.LISTENING
            while (verdict == EndPointer.Verdict.LISTENING && isActive && !stop()) {
                val n = recorder.read(frame, 0, frame.size)
                if (n <= 0) {
                    if (size == 0) return@withContext Clip.Unavailable
                    break
                }
                if (size + n > pcm.size) pcm = pcm.copyOf(pcm.size * 2)
                System.arraycopy(frame, 0, pcm, size, n)
                size += n
                verdict = ends.next(frame, n)
            }
            // Stopped by hand: whatever's there, if it's long enough to hold a word.
            val stoppedEarly = verdict == EndPointer.Verdict.LISTENING && size >= RATE / 2
            if (verdict != EndPointer.Verdict.NOTHING_HEARD && (ends.heardSpeech || stoppedEarly))
                Clip.Heard(FloatArray(size) { pcm[it] / 32768f })
            else Clip.NothingHeard
        } finally {
            try { recorder.stop() } catch (_: IllegalStateException) {}
            recorder.release()
        }
    }

    companion object {
        /** What Whisper takes. */
        const val RATE = 16_000
    }
}

/**
 * When someone's finished speaking, judged from how loud each 30 ms of sound
 * is.  The cabin's own noise is taken as the quietest level lately: it drops
 * at once and rises slowly, so speech doesn't count as noise, and the music
 * fading out after its pause soon stops counting.  Sound well above it is
 * speech; once there's been some, 0.9 s without any ends the clip.  No speech
 * in 6 s, or 10 s in all, ends it too.
 */
class EndPointer {
    enum class Verdict { LISTENING, FINISHED, NOTHING_HEARD }

    var heardSpeech = false
        private set
    private var frames = 0
    private var noise = -1.0
    private var loud = 0     // frames in a row above the speech level
    private var quiet = 0    // frames in a row below it

    fun next(frame: ShortArray, count: Int = frame.size): Verdict {
        frames++
        val level = rms(frame, count)
        noise = if (noise < 0 || level < noise) level else noise + (level - noise) * NOISE_RISE
        if (level > maxOf(noise * SPEECH_OVER_NOISE, MIN_SPEECH)) {
            loud++
            quiet = 0
            if (loud >= SPEECH_FRAMES) heardSpeech = true
        } else {
            loud = 0
            quiet++
        }
        return when {
            heardSpeech && quiet >= END_FRAMES -> Verdict.FINISHED
            frames >= MAX_FRAMES -> if (heardSpeech) Verdict.FINISHED else Verdict.NOTHING_HEARD
            !heardSpeech && frames >= GIVE_UP_FRAMES -> Verdict.NOTHING_HEARD
            else -> Verdict.LISTENING
        }
    }

    private fun rms(frame: ShortArray, count: Int): Double {
        if (count <= 0) return 0.0
        var sum = 0.0
        for (i in 0 until count) sum += frame[i].toDouble() * frame[i]
        return Math.sqrt(sum / count)
    }

    companion object {
        /** 30 ms at 16 kHz. */
        const val FRAME = 480
        private const val NOISE_RISE = 0.002
        /** About 10 dB above the noise. */
        private const val SPEECH_OVER_NOISE = 3.0
        /** About -44 dB: quieter than that isn't speech, however quiet the car. */
        private const val MIN_SPEECH = 200.0
        private const val SPEECH_FRAMES = 3     // 90 ms
        private const val END_FRAMES = 30       // 0.9 s
        private const val GIVE_UP_FRAMES = 200  // 6 s
        private const val MAX_FRAMES = 334      // 10 s
    }
}
