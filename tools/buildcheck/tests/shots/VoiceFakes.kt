package shots

import com.saicmotor.media.voice.Clip
import com.saicmotor.media.voice.Microphone
import com.saicmotor.media.voice.Music
import com.saicmotor.media.voice.SpeechToText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay

/**
 * A microphone that hears what the test says it heard.  With [untilStopped],
 * it listens until the mic's pressed again, then hands over a second of sound.
 */
class FakeMicrophone(private val untilStopped: Boolean = false) : Microphone {
    private val clip = CompletableDeferred<Clip>()
    var listening = false
        private set

    fun hears(samples: FloatArray) = clip.complete(Clip.Heard(samples))
    fun answer(c: Clip) = clip.complete(c)

    override suspend fun listen(stop: () -> Boolean): Clip {
        listening = true
        try {
            if (!untilStopped) return clip.await()
            while (!stop()) delay(30)
            return Clip.Heard(FloatArray(16_000))
        } finally {
            listening = false
        }
    }
}

/** Whisper, saying [says] (or failing to load). */
class FakeSpeech(var says: String, private val failToLoad: Boolean = false) : SpeechToText {
    var hint = ""
        private set
    var released = false
        private set

    override suspend fun prepare() {
        if (failToLoad) throw IllegalStateException("the model didn't load")
    }

    override suspend fun transcribe(samples: FloatArray, hint: String): String {
        prepare()
        this.hint = hint
        return says
    }

    override fun release() { released = true }
}

/** The music, noting what it was told. */
class FakeMusic(private var on: Boolean) : Music {
    val calls = mutableListOf<String>()
    override val isPlaying get() = on
    override fun pause() { calls += "pause"; on = false }
    override fun play() { calls += "play"; on = true }
}
