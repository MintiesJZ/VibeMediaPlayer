package com.saicmotor.media.voice

import android.content.Context
import com.saicmotor.media.data.Library
import com.saicmotor.media.ui.common.Playback
import com.saicmotor.media.ui.common.PlayerState
import kotlinx.coroutines.CancellationException

/**
 * Voice search's parts (CLAUDE.md, "Voice search").  Tests swap them for
 * stand-ins, as they do [Library.source].
 */
object Voice {
    var microphone: Microphone = CarMicrophone()
    var music: Music = PlayerMusic
    lateinit var speech: SpeechToText

    /** Nothing heavy: Whisper's model is only loaded as listening starts. */
    fun init(context: Context) {
        if (!::speech.isInitialized) speech = WhisperSpeech(context)
    }

    /**
     * Names Whisper should expect: the artists, then the albums, played most
     * and lately.  Blank if the library can't be had.
     */
    suspend fun hint(): String = try {
        val albums = Library.load("voice-hint") { albumList("frequent", 40) + albumList("recent", 40) }
        VoiceText.hint(albums.map { it.artist } + albums.map { it.name })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ""
    }
}

/** Speech to text: a clip of what was said in, the words out. */
interface SpeechToText {
    /** Gets ready (loads the model) while the speaker's still speaking. */
    suspend fun prepare()
    /** What was said in [samples] (16 kHz mono, -1 to 1); [hint]: names it may well hear. */
    suspend fun transcribe(samples: FloatArray, hint: String): String
    /** Lets go of the model's memory until it's next needed. */
    fun release()
}

/** The music, paused while listening: the microphone would hear it. */
interface Music {
    val isPlaying: Boolean
    fun pause()
    fun play()
}

object PlayerMusic : Music {
    override val isPlaying get() = PlayerState.transport.value.isPlaying
    override fun pause() = Playback.pause()
    override fun play() = Playback.play()
}

/** What Whisper heard, made into a search; and the names to tell it to expect. */
object VoiceText {
    /** Whisper reads up to 224 tokens of prompt; names run 3 to 4 characters a token. */
    const val MAX_HINT = 600

    /**
     * Said before what's wanted ("play Harbour Lights"): not part of the search.
     * Whisper may put a stop after it ("Play, Marilyn Manson", 1.0.24-pre3).
     */
    private val lead = Regex(
        """^(?:(?:please|can you|could you)[,.:;!]?\s+)?(?:play|search for|search|find|look up|put on|show me)[,.:;!]?\s+""",
        RegexOption.IGNORE_CASE)
    /** What Whisper writes for sounds rather than words: [BLANK_AUDIO], (music), *coughs*. */
    private val noises = Regex("""\[[^\]]*]|\([^)]*\)|\*[^*]*\*""")
    /** What Whisper makes of a clip with no words in it. */
    private val silence = setOf("you", "thank you", "thanks for watching", "thank you for watching", "bye")
    private const val EDGES = ".,!?;:\"“”‘’ "
    /** Where Whisper ends a name and may start it again: "Daft Punk, Daft Punk". */
    private val end = Regex("""[,.;!?](?=\s|$)""")
    private val notWord = Regex("""[^\p{L}\p{N}']+""")

    fun search(heard: String): String {
        val words = once(noises.replace(heard, " ").replace(Regex("""\s+"""), " ").trim { it in EDGES })
        if (words.lowercase() in silence) return ""
        return once(lead.replace(words, "").trim { it in EDGES })
    }

    /**
     * What was said, the first time only: told only a few seconds of sound,
     * Whisper sometimes says it again ("Bullet for My Valentine, Bullet for My
     * Valentine, …", 1.0.24-pre2), the last time perhaps cut short.  A name
     * that repeats a word itself ("Duran Duran") has no stop in between.
     */
    private fun once(words: String): String {
        val all = wordsOf(words)
        for (stop in end.findAll(words)) {
            val first = words.substring(0, stop.range.first).trim()
            val one = wordsOf(first)
            if (one.isEmpty() || all.size <= one.size) continue
            val again = all.indices.all { i ->
                all[i] == one[i % one.size] || (i == all.lastIndex && one[i % one.size].startsWith(all[i]))
            }
            if (again) return first
        }
        return words
    }

    private fun wordsOf(text: String) = text.lowercase().split(notWord).filter(String::isNotEmpty)

    /** [names] as Whisper's prompt: each once, in order, as many as fit. */
    fun hint(names: List<String?>): String {
        val out = StringBuilder()
        names.asSequence()
            .mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
            .distinctBy { it.lowercase() }
            .forEach { name ->
                if (out.length + name.length + 2 > MAX_HINT) return out.toString()
                if (out.isNotEmpty()) out.append(", ")
                out.append(name)
            }
        return out.toString()
    }
}
