package shots

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.saicmotor.media.data.Library
import com.saicmotor.media.subsonic.SubsonicException
import com.saicmotor.media.subsonic.SubsonicResults
import com.saicmotor.media.subsonic.SubsonicSong
import com.saicmotor.media.voice.CarMicrophone
import com.saicmotor.media.voice.Clip
import com.saicmotor.media.voice.EndPointer
import com.saicmotor.media.voice.EndPointer.Verdict
import com.saicmotor.media.voice.Voice
import com.saicmotor.media.voice.VoiceText
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAudioRecord
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Voice search's own judgements: what Whisper heard made into a search, the
 * names it's told to expect, and when the speaker's finished.  (The screens
 * are in [Shots]; Whisper itself only runs in the car.)
 */
@RunWith(AndroidJUnit4::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [28], qualifiers = "w1920dp-h720dp-land-mdpi", shadows = [InstantAudioTrack::class])
class VoiceTest {

    @Test
    fun whatWasSaidBecomesTheSearch() {
        assertEquals("Harbour Lights", VoiceText.search(" Play Harbour Lights."))
        assertEquals("Cold Coffee, Warm Hands", VoiceText.search("Search for Cold Coffee, Warm Hands!"))
        assertEquals("Night Freight", VoiceText.search("Could you put on Night Freight?"))
        assertEquals("Kestrel", VoiceText.search("[BLANK_AUDIO] Kestrel."))
        assertEquals("Ivy & the Gravel Road", VoiceText.search("“Ivy & the Gravel Road”"))
        assertEquals("a word on its own isn't taken for \"play\"", "Play", VoiceText.search("Play."))
    }

    /** 1.0.24-pre3 in the car: "Play, Marilyn Manson" searched for as it was, and nothing found. */
    @Test
    fun aStopAfterPlayIsntPartOfTheSearch() {
        assertEquals("Kestrel Lights", VoiceText.search(" Play, Kestrel Lights."))
        assertEquals("Kestrel Lights", VoiceText.search("Play. Kestrel Lights."))
        assertEquals("Night Freight", VoiceText.search("Please, play: Night Freight"))
        assertEquals("Kestrel Lights", VoiceText.search("Play, Kestrel Lights, Play, Kestrel Lights,"))
    }

    /** 1.0.24-pre8 in the car: "• Slipknot" in the box. */
    @Test
    fun whatWhisperPutsAroundTheWordsIsntPartOfTheSearch() {
        assertEquals("Kestrel Lights", VoiceText.search("• Kestrel Lights"))
        assertEquals("Kestrel Lights", VoiceText.search(" - Kestrel Lights."))
        assertEquals("Kestrel Lights", VoiceText.search("♪ Play Kestrel Lights ♪"))
        assertEquals("", VoiceText.search("• Thank you."))
        assertEquals(listOf("Tide Tables", "Harbour Lights"), VoiceText.byParts("• Tide Tables by Harbour Lights •"))
    }

    /** 1.0.24-pre2 in the car: "Bullet for My Valentine, Bullet for My Valentine, …" in the box. */
    @Test
    fun whatWhisperSaysAgainIsSearchedForOnce() {
        assertEquals("Kestrel Lights", VoiceText.search(" Kestrel Lights, Kestrel Lights,"))
        assertEquals("Kestrel Lights", VoiceText.search("Kestrel Lights. Kestrel Lights. Kestrel Lights. Kestrel Li"))
        assertEquals("Kestrel Lights", VoiceText.search("Play Kestrel Lights, Play Kestrel Lights,"))
        assertEquals("Kestrel Lights", VoiceText.search("Play Kestrel Lights, Kestrel Lights, Kestrel"))
        assertEquals("", VoiceText.search("Thank you. Thank you."))
        // Not quite the same again (1.0.24-pre5 in the car: "Slipk Noth, Slip Noth").
        assertEquals("Kestral Lights", VoiceText.search("Kestral Lights, Kestrel Light"))
        assertEquals("Kestrel Lights", VoiceText.search("Play, Kestrel Lights, Play, Kestrel Lights,"))
        // A name that says something twice is kept as it is.
        assertEquals("Duran Duran", VoiceText.search("Duran Duran."))
        assertEquals("Love, Love Me Do", VoiceText.search("Love, Love Me Do."))
        assertEquals("Cold Coffee, Warm Hands", VoiceText.search("Cold Coffee, Warm Hands."))
    }

    /** 1.0.24-pre2 in the car: "Bullet Form My Valentine", and nothing found. */
    @Test
    fun aMisheardNameIsTheLibrarysClosest() {
        val names = listOf("Harbour Lights", "Night Freight", "Ivy & the Gravel Road", "Kestrel", "Kestrel II")
        assertEquals("Harbour Lights", VoiceText.closest("Harbor Lights", names))
        assertEquals("Night Freight", VoiceText.closest("night fright", names))
        assertEquals("Ivy & the Gravel Road", VoiceText.closest("Ivy and the Gravel Road", names))
        assertEquals("Kestrel", VoiceText.closest("Kestral", names))
        // A name Whisper doesn't know comes in pieces (1.0.24-pre5: "Slipk Noth").
        assertEquals("Kestrel", VoiceText.closest("Kest Rell", names))
        assertEquals("Saltwater Static", VoiceText.closest("Salt Water Static", names + "Saltwater Static"))
        // Three letters out of fourteen (1.0.24-pre10 in the car: "Marrelin Manson").
        assertEquals("Mara Lindqvist", VoiceText.closest("Marra Lindkvest", names + "Mara Lindqvist"))
        assertNull(VoiceText.closest("Marra Lindkvest", names + "Mara Lindqvist", 5))
        // Too far out to be the same name, or too short to tell.
        assertNull(VoiceText.closest("Harbour Nights Orchestra", names))
        assertNull(VoiceText.closest("Kes", names))
        assertNull(VoiceText.closest("Kestrel", emptyList()))
    }

    @Test
    fun byIsTheAlbumThenTheArtist() {
        assertEquals(listOf("Tide Tables", "Harbour Lights"), VoiceText.byParts("Tide Tables by Harbour Lights"))
        assertEquals(listOf("Stand by Me", "Ruth Okonkwo"), VoiceText.byParts("Stand by Me by Ruth Okonkwo"))
        assertEquals(emptyList<String>(), VoiceText.byParts("Harbour Lights"))
    }

    /** What's searched for: as heard if the server finds it, else part of it, else the closest name. */
    @Test
    fun nothingFoundAsHeardSearchesForWhatWasMeant() {
        val library = FakeLibrary().apply { finds = { it in setOf("Harbour Lights", "Tide Tables", "Mile Markers") } }
        Library.source = library
        Library.clearCache()
        fun lookUp(heard: String) = runBlocking { Voice.lookUp(heard) }
        fun searched(heard: String) = lookUp(heard).let { it.query to it.how }
        assertEquals("Harbour Lights" to Voice.How.AS_HEARD, searched("Harbour Lights"))
        assertEquals("Tide Tables" to Voice.How.PART_OF_IT, searched("Tide Tables by Harbour Lights"))
        // An album Whisper's told to expect, misheard.
        assertEquals("Tide Tables" to Voice.How.PART_OF_IT, searched("Tide Tablets by Harbour Lights"))
        // 1.0.24-pre5 in the car: "… by a Slipknot", the song misheard: the artist's own, closest.
        assertEquals("Mile Markers" to Voice.How.PART_OF_IT, searched("Mile Markerz by a Harbor Lights"))
        // Nothing of theirs that close: the artist.
        assertEquals("Harbour Lights" to Voice.How.PART_OF_IT, searched("Something Else by a Harbor Lights"))
        assertEquals("Harbour Lights" to Voice.How.CLOSEST_NAME, searched("Harbor Lights"))
        assertEquals("Something Else" to Voice.How.AS_HEARD, searched("Something Else"))
        assertEquals("Something Else by Nobody" to Voice.How.AS_HEARD, searched("Something Else by Nobody"))
        // The server not answering is left to the search page to show.
        library.failWith = SubsonicException(SubsonicException.Kind.NETWORK, "no connection")
        assertNull(lookUp("Harbor Lights").found)
    }

    /**
     * 1.0.24-pre8 in the car: "Wait and Bleed by Slipknot" found the artist, not
     * the song: heard as "Weight and Bleed", three letters out of twelve, and
     * the server sends only 50 of an artist's songs.
     */
    @Test
    fun theArtistsOwnSongIsFoundFurtherOutAndByItsWords() {
        val names = listOf("Wait and Wade", "Mile Markers")
        assertNull(VoiceText.closest("Weight an Wade", names))
        assertEquals("Wait and Wade", VoiceText.closest("Weight an Wade", names, 3))
        assertEquals(listOf("weight", "wade"), VoiceText.longWords("Weight and Wade, wade"))
        assertTrue(VoiceText.isBy("Harbour Lights feat. Kestrel", "Harbour Lights"))
        assertFalse(VoiceText.isBy("Kestrel", "Harbour Lights"))
        assertFalse(VoiceText.isBy(null, "Harbour Lights"))

        fun song(title: String, artist: String) = SubsonicSong("s-$title", title, artist, "Tide Tables", 200_000, null)
        val library = FakeLibrary().apply {
            finds = { it in setOf("Harbour Lights", "Wait and Wade") }
            // The song isn't among what the artist's name finds, only by its words.
            results = { if (it == "wade") SubsonicResults(emptyList(), emptyList(),
                listOf(song("Wade In", "Kestrel"), song("Wait and Wade", "Harbour Lights"))) else null }
        }
        Library.source = library
        Library.clearCache()
        val found = runBlocking { Voice.lookUp("Weight an Wade by Harbour Lights") }
        assertEquals("Wait and Wade" to Voice.How.PART_OF_IT, found.query to found.how)
        assertEquals(listOf("Weight an Wade by Harbour Lights", "Weight an Wade", "Harbour Lights",
            "weight", "wade", "Wait and Wade"), library.searches)
    }

    /** 1.0.24-pre6 in the car: "Slip not" found the one album with "not" in it, not the artist. */
    @Test
    fun foundButNotByNameIsTheArtistItsCloseTo() {
        Library.source = FakeLibrary()   // finds something for any search
        Library.clearCache()
        fun searched(heard: String) = runBlocking { Voice.lookUp(heard) }.let { it.query to it.how }
        assertEquals("Night Freight" to Voice.How.CLOSEST_NAME, searched("Night Fright"))
        assertEquals("Pier Lights" to Voice.How.AS_HEARD, searched("Pier Lights"))
        assertEquals("Lights" to Voice.How.AS_HEARD, searched("Lights"))
    }

    @Test
    fun whisperHearingSilenceIsNothing() {
        for (quiet in listOf("", " ", "[BLANK_AUDIO]", "(music)", "Thank you.", " you", "Thanks for watching!"))
            assertEquals("\"$quiet\"", "", VoiceText.search(quiet))
    }

    @Test
    fun theHintNamesEachOnceInOrder() {
        assertEquals("Kestrel, Night Freight, Kestrel II",
            VoiceText.hint(listOf("Kestrel", null, " ", "kestrel", "Night Freight", "Kestrel II")))
    }

    @Test
    fun theHintFitsWhisper() {
        val hint = VoiceText.hint((1..500).map { "Artist number $it" })
        assertTrue(hint.length <= VoiceText.MAX_HINT)
        assertTrue(hint.startsWith("Artist number 1, Artist number 2, "))
        assertFalse("no half names", hint.endsWith(","))
    }

    // When the speaker's finished (30 ms frames)

    private fun sound(rms: Double): ShortArray {
        val peak = rms * sqrt(2.0)
        return ShortArray(EndPointer.FRAME) { (peak * sin(2 * PI * 220 * it / 16_000)).toInt().toShort() }
    }

    private fun EndPointer.feed(rms: Double, frames: Int): List<Verdict> = (1..frames).map { next(sound(rms)) }

    @Test
    fun aPauseAfterSpeechEndsTheClip() {
        val ends = EndPointer()
        assertTrue(ends.feed(50.0, 10).all { it == Verdict.LISTENING })
        assertTrue(ends.feed(3000.0, 40).all { it == Verdict.LISTENING })
        assertTrue(ends.heardSpeech)
        val after = ends.feed(50.0, 40)
        assertEquals("0.9 s of quiet", 29, after.indexOf(Verdict.FINISHED))
    }

    @Test
    fun noSpeechGivesUpAfterSixSeconds() {
        val verdicts = EndPointer().feed(50.0, 250)
        assertEquals(199, verdicts.indexOf(Verdict.NOTHING_HEARD))
        assertTrue(verdicts.take(199).all { it == Verdict.LISTENING })
    }

    @Test
    fun aSteadyHumIsntSpeech() {
        val ends = EndPointer()
        val verdicts = ends.feed(3000.0, 250)
        assertFalse(ends.heardSpeech)
        assertEquals(199, verdicts.indexOf(Verdict.NOTHING_HEARD))
    }

    /** The music fading out after its pause, as listening starts, isn't taken for speech. */
    @Test
    fun theMusicFadingOutIsntSpeech() {
        val ends = EndPointer()
        (0 until 33).forEach { ends.next(sound(6000.0 * (1 - it / 33.0) + 50)) }
        ends.feed(50.0, 30)
        assertFalse(ends.heardSpeech)
    }

    // The car's microphone code itself, fed sound through Robolectric's AudioRecord

    /** Plays [rmsAt] (by 30 ms frame) into the microphone; [frames] counts what it's read. */
    private fun microphoneHears(rmsAt: (frame: Int) -> Double): () -> Int {
        var read = 0
        val source = object : ShadowAudioRecord.AudioRecordSource {
            override fun readInShortArray(audioData: ShortArray, offsetInShorts: Int, sizeInShorts: Int, isBlocking: Boolean): Int {
                val s = sound(rmsAt(read++))
                val n = minOf(sizeInShorts, s.size)
                System.arraycopy(s, 0, audioData, offsetInShorts, n)
                return n
            }
        }
        ShadowAudioRecord.setSourceProvider { source }
        return { read }
    }

    /** The mic on and off with nothing said: nothing heard, not Whisper's guess at silence ("WTF"). */
    @Test
    fun theMicOnAndOffWithNothingSaidIsNothing() = runBlocking {
        try {
            val frames = microphoneHears { 50.0 }
            assertSame(Clip.NothingHeard, CarMicrophone().listen { frames() >= 33 })
        } finally {
            ShadowAudioRecord.clearSource()
        }
    }

    /** Words, then the mic pressed before the pause after them: what was said is heard. */
    @Test
    fun speechStoppedByHandIsHeard() = runBlocking {
        try {
            val frames = microphoneHears { if (it in 5 until 25) 3000.0 else 50.0 }
            val clip = CarMicrophone().listen { frames() >= 30 }
            assertTrue(clip is Clip.Heard)
            assertEquals(30 * EndPointer.FRAME, (clip as Clip.Heard).samples.size)
        } finally {
            ShadowAudioRecord.clearSource()
        }
    }

    /** Words with gaps between them carry on until ten seconds, then stop. */
    @Test
    fun longSpeechStopsAtTenSeconds() {
        val ends = EndPointer()
        ends.feed(50.0, 10)
        val verdicts = ArrayList<Verdict>()
        while (verdicts.size < 400) {
            verdicts += ends.feed(3000.0, 7)
            verdicts += ends.feed(120.0, 3)
        }
        assertEquals(333 - 10, verdicts.indexOf(Verdict.FINISHED))
    }
}
