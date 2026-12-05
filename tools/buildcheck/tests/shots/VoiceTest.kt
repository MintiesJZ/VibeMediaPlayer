package shots

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.saicmotor.media.voice.EndPointer
import com.saicmotor.media.voice.EndPointer.Verdict
import com.saicmotor.media.voice.VoiceText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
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
