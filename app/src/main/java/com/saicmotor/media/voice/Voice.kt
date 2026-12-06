package com.saicmotor.media.voice

import android.content.Context
import com.saicmotor.media.data.Library
import com.saicmotor.media.subsonic.SubsonicResults
import com.saicmotor.media.ui.common.Playback
import com.saicmotor.media.ui.common.PlayerState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlin.math.abs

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
        val albums = hintAlbums()
        VoiceText.hint(albums.map { it.artist } + albums.map { it.name })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ""
    }

    private suspend fun hintAlbums() =
        Library.load("voice-hint") { albumList("frequent", 40) + albumList("recent", 40) }

    /** What a voice search looks for ([query]), [how] it came to it, and what it [found] (null: not asked). */
    class Search(val query: String, val found: SubsonicResults?, val how: How)

    enum class How { AS_HEARD, PART_OF_IT, CLOSEST_NAME }

    /**
     * What to search for, [heard] being what Whisper made of it: what was
     * heard, if the library has it.  If not, and it's "… by …" ("Tide
     * Tables by Harbour Lights": the server wants every word in one name),
     * the album or song, as said or as the library names it; if not that,
     * the artist as the library names them, and of theirs the album or song
     * that's closest to what was said, or else the artist.  If not, the
     * library's name it's a few letters out from.  Whisper mishears names it
     * wasn't told to expect (1.0.24-pre2: "Bullet Form My Valentine", and
     * nothing found; -pre5: "… by a Slipknot", the song misheard).
     */
    suspend fun lookUp(heard: String): Search {
        val asHeard = find(heard) ?: return Search(heard, null, How.AS_HEARD)
        if (asHeard.hasAny()) {
            // Found by name, or by part of one: "Slip not" (-pre6, for "Slipknot")
            // finds the one album with "not" in it.  An artist it's a letter or
            // so out from is what was meant.
            if (asHeard.names().any { VoiceText.sameName(it, heard) }) return Search(heard, asHeard, How.AS_HEARD)
            val name = closest(heard, names())
            if (name == null || VoiceText.sameName(name, heard)) return Search(heard, asHeard, How.AS_HEARD)
            val found = find(name)
            if (found != null && found.hasAny()) return Search(name, found, How.CLOSEST_NAME)
            return Search(heard, asHeard, How.AS_HEARD)
        }
        val names = names()
        val parts = VoiceText.byParts(heard)
        if (parts.size == 2) {
            val (what, who) = parts
            for (title in listOfNotNull(what, closest(what, names))) {
                val found = find(title) ?: continue
                if (found.hasAny()) return Search(title, found, How.PART_OF_IT)
            }
            val artist = closest(who, names) ?: who
            val theirs = find(artist)
            if (theirs != null && theirs.hasAny()) {
                val title = closest(what, theirs.titles(), OWN_TITLES) ?: closest(what, theirsByWord(what, artist), OWN_TITLES)
                val found = title?.let { find(it) }
                if (title != null && found != null && found.hasAny()) return Search(title, found, How.PART_OF_IT)
                return Search(artist, theirs, How.PART_OF_IT)
            }
        }
        val name = closest(heard, names)
        val found = name?.let { find(it) }
        if (name != null && found != null && found.hasAny()) return Search(name, found, How.CLOSEST_NAME)
        return Search(heard, asHeard, How.AS_HEARD)
    }

    /**
     * Of the artist's own albums and songs, a title further out is still the
     * one meant: about one letter in three (1.0.24-pre8: "Weight and Bleed").
     */
    private const val OWN_TITLES = 3

    private suspend fun closest(said: String, names: List<String>, oneIn: Int = 4) =
        withContext(Library.io) { VoiceText.closest(said, names, oneIn) }

    /**
     * The artist's albums and songs with one of the longer words of [said] in
     * them: the server sends only 50 songs for the artist's name.
     */
    private suspend fun theirsByWord(said: String, artist: String): List<String> =
        VoiceText.longWords(said).flatMap { word ->
            val found = find(word) ?: return@flatMap emptyList()
            found.albums.filter { VoiceText.isBy(it.artist, artist) }.map { it.name } +
                found.songs.filter { VoiceText.isBy(it.artist, artist) }.map { it.title }
        }

    private fun SubsonicResults.titles() = albums.map { it.name } + songs.map { it.title }

    private fun SubsonicResults.hasAny() = artists.isNotEmpty() || albums.isNotEmpty() || songs.isNotEmpty()

    private fun SubsonicResults.names() = artists.map { it.name } + albums.map { it.name } + songs.map { it.title }

    private suspend fun find(query: String): SubsonicResults? = orNull { Library.load { search(query) } }

    /** The library's artists, then the albums Whisper's told to expect. */
    private suspend fun names(): List<String> =
        orNull { Library.load("lib:artists") { artists() } }.orEmpty().map { it.name } +
            orNull { hintAlbums() }.orEmpty().map { it.name }

    private suspend fun <T> orNull(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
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
    /**
     * Stops, quotes, and whatever else Whisper puts either side of the words:
     * the base model put a "•" before "Slipknot" (1.0.24-pre8).
     */
    private fun String.edgesOff() = trim { !it.isLetterOrDigit() }
    /** Where Whisper ends a name and may start it again: "Daft Punk, Daft Punk". */
    private val end = Regex("""[,.;!?](?=\s|$)""")
    private val notWord = Regex("""[^\p{L}\p{N}']+""")

    fun search(heard: String): String {
        val words = once(noises.replace(heard, " ").replace(Regex("""\s+"""), " ").edgesOff())
        if (words.lowercase() in silence) return ""
        return once(lead.replace(words, "").edgesOff())
    }

    /**
     * What was said, the first time only: told only a few seconds of sound,
     * Whisper sometimes says it again ("Bullet for My Valentine, Bullet for My
     * Valentine, …", 1.0.24-pre2), not always the same ("Slipk Noth, Slip
     * Noth", -pre5), the last time perhaps cut short.  A name that repeats a
     * word itself ("Duran Duran") has no stop in between.
     */
    private fun once(words: String): String {
        val stops = end.findAll(words).map { it.range.first }.toList()
        // Each piece between stops, with where it ends.
        val pieces = (listOf(-1) + stops).zip(stops + words.length) { from, to -> letters(words.substring(from + 1, to)) to to }
            .filter { it.first.isNotEmpty() }
        // The first copy is the first k pieces ("Play, Kestrel Lights" is two).
        for (k in 1 until pieces.size) {
            val copies = pieces.chunked(k).map { copy -> copy.joinToString("") { it.first } }
            val first = copies[0]
            val again = copies.drop(1).withIndex().all { (i, copy) ->
                alike(copy, first) || (i == copies.size - 2 && copy.length < first.length && alike(copy, first.take(copy.length)))
            }
            if (again) return words.substring(0, pieces[k - 1].second).trim()
        }
        return words
    }

    private fun wordsOf(text: String) = text.lowercase().split(notWord).filter(String::isNotEmpty)

    /** Just the letters (and numbers): Whisper splits a name it doesn't know ("Slipk Noth"). */
    private fun letters(text: String) = wordsOf(text).joinToString("")

    /** No more than about one letter in five out. */
    private fun alike(a: String, b: String) = lettersOut(a, b) <= maxOf(a.length, b.length) / 5

    /** The last "by" of what was said: "Stand by Me by Ruth Okonkwo". */
    private val by = Regex("""^(.+)\s+by\s+(.+)$""", RegexOption.IGNORE_CASE)

    /** "Tide Tables by Harbour Lights": the album, then the artist.  None without a "by". */
    fun byParts(heard: String): List<String> {
        val parts = by.find(heard)?.groupValues?.drop(1) ?: return emptyList()
        return parts.map { it.edgesOff() }.filter(String::isNotEmpty)
    }

    /**
     * The one of [names] that [heard] is closest to, if it's no more than about
     * one letter in four ([oneIn]) out, spaces aside ("Harbor Lights" for
     * "Harbour Lights", "Ivy and the Gravel Road" for "Ivy & the Gravel Road",
     * "Slipk Noth" for "Slipknot"): Whisper mishearing a name.  One in five
     * missed "Marrelin Manson" (1.0.24-pre10).  Null if none is that close.
     */
    fun closest(heard: String, names: List<String>, oneIn: Int = 4): String? {
        val said = letters(heard)
        var best: String? = null
        var least = Int.MAX_VALUE
        for (name in names) {
            val known = letters(name)
            val allowed = maxOf(said.length, known.length) / oneIn
            if (known.isEmpty() || abs(known.length - said.length) > allowed) continue
            val out = lettersOut(said, known)
            if (out <= allowed && out < least) {
                best = name
                least = out
            }
        }
        return best
    }

    /** The two longest words of [said], of four letters or more: to look a misheard title up by. */
    fun longWords(said: String) = wordsOf(said).filter { it.length >= 4 }.distinct().sortedByDescending { it.length }.take(2)

    /** [by] is [artist], or has them in it ("Harbour Lights feat. Kestrel"). */
    fun isBy(by: String?, artist: String) = by != null && letters(artist).let { it.isNotEmpty() && it in letters(by) }

    /** [a] and [b] are the same name, case, spaces and stops aside. */
    fun sameName(a: String, b: String) = letters(a) == letters(b)

    /** Letters to change, add or take away to make [a] into [b]. */
    private fun lettersOut(a: String, b: String): Int {
        var before = IntArray(b.length + 1) { it }
        var now = IntArray(b.length + 1)
        for (i in 1..a.length) {
            now[0] = i
            for (j in 1..b.length) {
                val change = if (a[i - 1] == b[j - 1]) 0 else 1
                now[j] = minOf(before[j] + 1, now[j - 1] + 1, before[j - 1] + change)
            }
            before = now.also { now = before }
        }
        return before[b.length]
    }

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
