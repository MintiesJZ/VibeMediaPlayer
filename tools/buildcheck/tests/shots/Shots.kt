package shots

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.provider.Settings
import android.support.v4.media.session.PlaybackStateCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil.Coil
import coil.ImageLoader
import coil.decode.DataSource
import coil.intercept.Interceptor
import coil.request.ImageResult
import coil.request.SuccessResult
import com.github.takahirom.roborazzi.captureRoboImage
import com.saicmotor.media.data.Library
import com.saicmotor.media.data.LibrarySource
import com.saicmotor.media.subsonic.*
import com.saicmotor.media.ui.activity.MainActivity
import com.saicmotor.media.ui.common.NowPlaying
import com.saicmotor.media.ui.common.PlayerState
import com.saicmotor.media.ui.common.QueueEntry
import com.saicmotor.media.ui.common.Transport
import com.saicmotor.media.voice.Clip
import com.saicmotor.media.voice.Voice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.time.Duration
import kotlin.math.abs

// Sample library (invented names)

object Sample {
    val artistNames = listOf(
        "Harbour Lights", "Mara Lindqvist", "Southerly Buster", "The Long Weekend", "Night Freight",
        "Coastal Lines", "Ivy & the Gravel Road", "Kestrel", "Low Tide Choir", "Paper Planes Club",
        "Ruth Okonkwo", "Saltwater Static"
    )
    val albumNames = listOf(
        "After Midnight", "Late Night Radio", "Overpass", "Tide Tables", "Paper Weight", "Cold Sun",
        "Mile Markers", "Lantern Season", "Gravel & Glass", "All the Long Roads", "Kestrel II", "Breakwater",
        "Static Bloom", "Low Light", "Echo Lane", "Second Wind", "Shoreline Hymns", "Night Shift",
        "The Quiet Hours", "Undertow", "Ferry Songs", "Golden Hour Traffic", "Signal Fires", "Northbound",
        "Moth Light", "Open Water", "Heat Haze", "Late Checkout", "Sunday Drivers", "Rain on the Highway"
    )
    val songNames = listOf(
        "Golden Hour Traffic", "Westbound at Dusk", "Lighthouse Keeper", "Cold Coffee, Warm Hands",
        "Pier Lights", "Breakwater", "Half Past Nowhere", "The Long Way Round", "Kites over the Beach",
        "Two Lanes", "Last Ferry Home", "Static on the AM Band", "Salt in the Air", "Neon Fish & Chips",
        "Every Exit", "Slow Burn"
    )

    val artists = artistNames.mapIndexed { i, n ->
        SubsonicArtist("ar$i", n, if (i % 4 == 3) null else "ar$i", albumCount = 1 + (i * 7) % 6)
    }
    val albums = albumNames.mapIndexed { i, n ->
        val a = artists[i % artists.size]
        SubsonicAlbum("al$i", n, a.name, "al$i", a.id, 2008 + (i * 3) % 18, 9 + i % 6, 2400 + i * 97)
    }
    fun songs(albumIndex: Int, count: Int = 11): List<SubsonicSong> {
        val album = albums[albumIndex]
        return (0 until count).map { t ->
            SubsonicSong(
                "s$albumIndex-$t", songNames[(albumIndex + t) % songNames.size],
                if (t == 4) "Mara Lindqvist" else album.artist, album.name,
                (150 + (t * 37) % 140) * 1000L, album.coverArt, album.id, album.artistId,
                track = t + 1
            )
        }
    }
    /** Made-up words, a line every 7 s from 0:12. */
    val words = listOf(
        "Headlights drawing lines along the bay", "Coffee going cold beside the dash",
        "Every sign is pointing home the slow way", "Radio is half a song and half static",
        "", "And we go golden, golden", "Past the last of the shops with the lights on",
        "Golden, golden", "Holding the hour as long as we can",
        "", "You read me every street name like a story", "I miss the turn and neither of us minds",
        "The tide has got the car park to itself now, and the gulls are walking up and down the lines",
        "Your window down, your hand is steering air", "",
        "And we go golden, golden", "Past the last of the shops with the lights on",
        "Golden, golden", "Holding the hour as long as we can", "Holding the hour as long as we can"
    ).mapIndexed { i, text -> LyricLine(12_000L + i * 7_000L, text) }
    val genres = listOf("Rock" to 42, "Electronic" to 18, "Folk" to 11, "Jazz" to 9, "Hip-Hop" to 14,
        "Indie" to 37, "Ambient" to 6, "Soundtrack" to 4, "Pop" to 25, "Blues" to 3, "Classical" to 5, "Metal" to 8)
        .map { (n, c) -> SubsonicGenre(n, c, c * 11) }
}

class FakeLibrary(var configured: Boolean = true, var failWith: SubsonicException? = null) : LibrarySource {
    /** The searches the server finds something for (null: all of them). */
    var finds: ((String) -> Boolean)? = null
    /** What the server finds for a search, where it isn't the samples (null). */
    var results: ((String) -> SubsonicResults?)? = null
    /** A song's words. */
    var words: (String) -> SubsonicLyrics = { SubsonicLyrics(synced = true, lines = Sample.words) }
    /** Every search asked for, in order. */
    val searches = mutableListOf<String>()
    override val isConfigured get() = configured
    override val serverName get() = "music.example.com"
    override fun coverUrl(coverArt: String?, sizePx: Int) = coverArt?.let { "fake://cover/$it" }
    private fun <T> answer(v: () -> T): T { failWith?.let { throw it }; return v() }
    override fun albumList(type: String, size: Int) = answer {
        val shift = when (type) { "recent" -> 3; "newest" -> 11; "frequent" -> 19; else -> 7 }
        (0 until 12).map { Sample.albums[(it * 5 + shift) % Sample.albums.size] }
    }
    override fun allAlbums() = answer { Sample.albums.sortedBy { it.name } }
    override fun artists() = answer { Sample.artists.sortedBy { it.name } }
    override fun artist(id: String) = answer {
        val a = Sample.artists.first { it.id == id }
        SubsonicArtistDetail(a, Sample.albums.filter { it.artistId == id } + Sample.albums.take(4))
    }
    override fun album(id: String) = answer {
        val i = Sample.albums.indexOfFirst { it.id == id }
        SubsonicAlbumDetail(Sample.albums[i], Sample.songs(i))
    }
    override fun genres() = answer { Sample.genres }
    override fun genreAlbums(genre: String) = answer { Sample.albums.take(13) }
    override fun search(query: String) = answer {
        searches += query
        val given = results?.invoke(query)
        if (given != null) given
        else if (finds?.invoke(query) == false) SubsonicResults(emptyList(), emptyList(), emptyList())
        else SubsonicResults(Sample.artists.take(4), Sample.albums.drop(4).take(8), (0 until 6).flatMap { Sample.songs(it * 2, 2) })
    }
    override fun lyrics(songId: String) = answer { words(songId) }
    override fun ping() = answer { SubsonicServerInfo("navidrome", "0.53.3") }
}

/** Stand-in covers: gradients with simple shapes, a different look per album. */
object FakeCovers {
    private val palettes = listOf(
        intArrayOf(0xFF1D3557.toInt(), 0xFFE63946.toInt(), 0xFFF1FAEE.toInt()),
        intArrayOf(0xFF264653.toInt(), 0xFF2A9D8F.toInt(), 0xFFE9C46A.toInt()),
        intArrayOf(0xFF3D348B.toInt(), 0xFF7678ED.toInt(), 0xFFF7B801.toInt()),
        intArrayOf(0xFF0B3954.toInt(), 0xFF087E8B.toInt(), 0xFFBFD7EA.toInt()),
        intArrayOf(0xFF6B2737.toInt(), 0xFFE08E45.toInt(), 0xFFF8F4A6.toInt()),
        intArrayOf(0xFF22223B.toInt(), 0xFF4A4E69.toInt(), 0xFFC9ADA7.toInt()),
        intArrayOf(0xFF2B2D42.toInt(), 0xFF8D99AE.toInt(), 0xFFEF233C.toInt()),
        intArrayOf(0xFF283618.toInt(), 0xFF606C38.toInt(), 0xFFDDA15E.toInt()),
        intArrayOf(0xFF03071E.toInt(), 0xFF9D0208.toInt(), 0xFFFFBA08.toInt()),
        intArrayOf(0xFF5F0F40.toInt(), 0xFF0F4C5C.toInt(), 0xFFFB8B24.toInt())
    )

    fun paint(key: String, size: Int = 480): Bitmap {
        val h = abs(key.hashCode())
        val p = palettes[h % palettes.size]
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(0f, 0f, size.toFloat(), size.toFloat(), p[0], p[1], Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)
        paint.shader = null
        paint.color = p[2]
        when (h / 7 % 4) {
            0 -> c.drawCircle(size * 0.62f, size * 0.38f, size * 0.24f, paint)
            1 -> for (i in 0 until 6) c.drawRect(0f, size * (0.1f + i * 0.15f), size.toFloat(), size * (0.16f + i * 0.15f), paint)
            2 -> { paint.alpha = 210; c.drawCircle(size * 0.3f, size * 0.7f, size * 0.42f, paint) }
            else -> { paint.strokeWidth = size * 0.05f; for (i in -4..8) c.drawLine(i * size / 6f, 0f, i * size / 6f + size, size.toFloat(), paint) }
        }
        return bmp
    }
}

// Screenshots

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [28], qualifiers = "w1920dp-h720dp-land-mdpi", shadows = [InstantAudioTrack::class])
class Shots {

    private val out = java.io.File("build/shots").absolutePath
    private lateinit var fake: FakeLibrary

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        fake = FakeLibrary()
        Library.source = fake
        Library.io = Dispatchers.Unconfined
        Library.clearCache()
        Coil.setImageLoader(
            ImageLoader.Builder(app)
                .components {
                    add(Interceptor { chain ->
                        val key = chain.request.data.toString()
                        SuccessResult(BitmapDrawable(app.resources, FakeCovers.paint(key)), chain.request, DataSource.MEMORY)
                    })
                }
                .build()
        )
        // No real MediaService here: make binding to it fail quietly.
        shadowOf(app).declareComponentUnbindable(
            android.content.ComponentName(app, com.saicmotor.media.service.MediaService::class.java))
        PlayerState.nowPlaying.value = null
        PlayerState.transport.value = Transport()
        PlayerState.queue.value = emptyList()
        com.saicmotor.media.ui.search.SearchFragment.lastQuery = ""
        // No real microphone or Whisper here.
        Voice.microphone = FakeMicrophone()
        Voice.music = FakeMusic(on = false)
        Voice.speech = FakeSpeech("")
    }

    private fun nightMode(night: Boolean) {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Settings.System.putInt(ctx.contentResolver, "SKIN_THEME_CONFIG", if (night) 0 else 1)
    }

    private fun playing() {
        PlayerState.nowPlaying.value = NowPlaying(
            mediaId = "sub:s21-0", title = "Golden Hour Traffic", artist = "Harbour Lights",
            album = "After Midnight", artUri = "fake://cover/al21", durationMs = 237_000,
            albumId = "al21", artistId = "ar0"
        )
        PlayerState.transport.value = Transport(
            state = PlaybackStateCompat.STATE_PAUSED, positionMs = 84_000, updatedAt = 0, speed = 0f,
            activeQueueId = 3
        )
        PlayerState.queue.value = (0 until 14).map { i ->
            val s = Sample.songs(i, 1)[0]
            QueueEntry(i.toLong(), "sub:${s.id}", s.title, s.artist.orEmpty(), "fake://cover/${s.coverArt}", s.durationMs)
        }
    }

    private fun settle() {
        val looper = shadowOf(Looper.getMainLooper())
        repeat(6) { looper.idleFor(Duration.ofMillis(300)) }
    }

    private var activity: org.robolectric.android.controller.ActivityController<MainActivity>? = null

    private fun launch(): MainActivity {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        activity = controller
        settle()
        return controller.get()
    }

    @org.junit.After
    fun tearDown() {
        // AppCompat keeps live activities in a static list; close this one so
        // the next test's skin change doesn't recreate it.
        try { activity?.pause()?.stop()?.destroy() } catch (_: Exception) {}
        activity = null
    }

    private fun MainActivity.snap(name: String) {
        settle()
        window.decorView.captureRoboImage("$out/$name.png")
    }

    @Test fun home_night()  { nightMode(true);  playing(); launch().snap("01_home_night") }
    @Test fun home_day()    { nightMode(false); playing(); launch().snap("02_home_day") }
    @Test fun album_night() { nightMode(true);  playing(); launch().apply { openAlbum("al21") }.snap("03_album_night") }
    @Test fun album_day()   { nightMode(false); playing(); launch().apply { openAlbum("al21") }.snap("04_album_day") }
    @Test fun artist_night() { nightMode(true); playing(); launch().apply { openArtist("ar0") }.snap("05_artist_night") }
    @Test fun library_albums() {
        nightMode(true); playing()
        launch().apply {
            show(MainActivity.Destination.LIBRARY); settle()
            findViewById<android.view.View>(com.saicmotor.media.R.id.seg_albums).performClick()
        }.snap("06_library_albums")
    }
    @Test fun no_cover_night() {
        nightMode(true); playing()
        PlayerState.nowPlaying.value = PlayerState.nowPlaying.value!!.copy(artUri = null, title = "Static on the AM Band")
        launch().apply { show(MainActivity.Destination.QUEUE) }.snap("16_no_cover_queue_night")
    }
    @Test fun settings_day_connected() {
        nightMode(false); playing()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        com.saicmotor.media.data.SubsonicSettings.save(ctx, com.saicmotor.media.data.SubsonicSettings.Config("https://music.example.com", "demo", "secret"))
        launch().apply { show(MainActivity.Destination.SETTINGS) }.snap("17_settings_day")
    }
    /** Settings scrolled to the bottom: the server, which is set once. */
    @Test fun settings_server_at_bottom() {
        nightMode(true); playing()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        com.saicmotor.media.data.SubsonicSettings.save(ctx, com.saicmotor.media.data.SubsonicSettings.Config("https://music.example.com", "demo", "secret"))
        val a = launch().apply { show(MainActivity.Destination.SETTINGS) }
        settle()
        a.findViewById<android.view.View>(com.saicmotor.media.R.id.server_heading)?.let { v ->
            (v.parent.parent as? android.widget.ScrollView)?.scrollTo(0, 10_000)
        }
        a.snap("21_settings_server_at_bottom_night")
    }
    /** The bottom of Settings while an update downloads. */
    @Test fun settings_update_downloading() {
        nightMode(true); playing()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        com.saicmotor.media.data.SubsonicSettings.save(ctx, com.saicmotor.media.data.SubsonicSettings.Config("https://music.example.com", "demo", "secret"))
        com.saicmotor.media.update.Updater.post(com.saicmotor.media.update.Updater.Status.Downloading("2.0.11", 42))
        val a = launch().apply { show(MainActivity.Destination.SETTINGS) }
        settle()
        a.findViewById<android.view.View>(com.saicmotor.media.R.id.server_heading)?.let { v ->
            (v.parent.parent as? android.widget.ScrollView)?.scrollTo(0, 10_000)
        }
        a.snap("22_settings_update_downloading_night")
        com.saicmotor.media.update.Updater.post(com.saicmotor.media.update.Updater.Status.UpToDate("2.0.10"))
        settle()
        a.snap("23_settings_update_latest_night")
        com.saicmotor.media.update.Updater.post(com.saicmotor.media.update.Updater.Status.Available("2.0.11", listOf(
            com.saicmotor.media.update.Updater.Change("2.0.11", listOf("- Plays sooner when the car starts.", "- Fixed the cover sometimes missing.")))))
        settle()
        a.findViewById<android.view.View>(com.saicmotor.media.R.id.server_heading)?.let { v ->
            (v.parent.parent as? android.widget.ScrollView)?.scrollTo(0, 10_000)
        }
        settle()
        a.snap("24_settings_update_available_night")
        com.saicmotor.media.update.Updater.post(com.saicmotor.media.update.Updater.Status.Available("2.1", listOf(
            com.saicmotor.media.update.Updater.Change("2.1", listOf("- Plays sooner when the car starts.")),
            com.saicmotor.media.update.Updater.Change("2.0.11", listOf("- Fixed the cover sometimes missing.", "- Quieter at start-up.")))))
        settle()
        a.findViewById<android.view.View>(com.saicmotor.media.R.id.server_heading)?.let { v ->
            (v.parent.parent as? android.widget.ScrollView)?.scrollTo(0, 10_000)
        }
        settle()
        a.snap("25_settings_update_available_two_night")
        com.saicmotor.media.update.Updater.post(com.saicmotor.media.update.Updater.Status.Idle)
    }
    @Test fun library_artists() {
        nightMode(true); playing()
        launch().apply {
            show(MainActivity.Destination.LIBRARY); settle()
            findViewById<android.view.View>(com.saicmotor.media.R.id.seg_artists).performClick()
        }.snap("07_library_artists")
    }
    @Test fun library_genres() {
        nightMode(false); playing()
        launch().apply {
            show(MainActivity.Destination.LIBRARY); settle()
            findViewById<android.view.View>(com.saicmotor.media.R.id.seg_genres).performClick()
        }.snap("08_library_genres_day")
    }
    @Test fun search_night() {
        nightMode(true); playing()
        launch().apply {
            show(MainActivity.Destination.SEARCH); settle()
            findViewById<android.widget.EditText>(com.saicmotor.media.R.id.query).setText("light")
            settle()
        }.snap("10_search_night")
    }
    /**
     * Voice search: the mic lit amber while it listens, with the music paused
     * meanwhile; then what was said is searched for (without the "play"), and
     * the music carries on.
     */
    @Test fun search_by_voice_night() {
        nightMode(true); playing()
        val mic = FakeMicrophone()
        val music = FakeMusic(on = true)
        val speech = FakeSpeech("Play Harbour Lights.")
        Voice.microphone = mic; Voice.music = music; Voice.speech = speech
        val a = launch().apply { show(MainActivity.Destination.SEARCH) }
        settle()
        val box = a.findViewById<android.widget.EditText>(com.saicmotor.media.R.id.query)
        val button = a.findViewById<android.view.View>(com.saicmotor.media.R.id.mic)
        button.performClick()
        settle()
        org.junit.Assert.assertTrue("listening", mic.listening && button.isActivated)
        org.junit.Assert.assertEquals("Listening…", box.hint.toString())
        org.junit.Assert.assertEquals("music paused while listening", listOf("pause"), music.calls)
        a.snap("26_search_listening_night")
        mic.hears(FloatArray(16_000))
        settle()
        org.junit.Assert.assertEquals("music on again", listOf("pause", "play"), music.calls)
        org.junit.Assert.assertEquals("Harbour Lights", box.text.toString())
        org.junit.Assert.assertFalse(button.isActivated)
        org.junit.Assert.assertEquals(a.getString(com.saicmotor.media.R.string.search_hint), box.hint.toString())
        org.junit.Assert.assertTrue("hinted with the most played artist first",
            speech.hint.startsWith(fake.albumList("frequent", 40)[0].artist!!))
        val list = a.findViewById<androidx.recyclerview.widget.RecyclerView>(com.saicmotor.media.R.id.list)
        org.junit.Assert.assertTrue("searched", list.adapter!!.itemCount > 0)
        a.snap("27_search_by_voice_night")
    }

    /**
     * Nothing said: it says so, and the music it didn't pause is left alone.
     * The search typed before goes, results and all (they stayed under the
     * emptied box).
     */
    @Test fun search_by_voice_nothing_heard_day() {
        nightMode(false)
        val mic = FakeMicrophone()
        val music = FakeMusic(on = false)
        Voice.microphone = mic; Voice.music = music; Voice.speech = FakeSpeech("")
        val a = launch().apply { show(MainActivity.Destination.SEARCH) }
        settle()
        val box = a.findViewById<android.widget.EditText>(com.saicmotor.media.R.id.query)
        val list = a.findViewById<androidx.recyclerview.widget.RecyclerView>(com.saicmotor.media.R.id.list)
        box.setText("light")
        settle()
        org.junit.Assert.assertTrue("typed search shown", list.adapter!!.itemCount > 0)
        a.findViewById<android.view.View>(com.saicmotor.media.R.id.mic).performClick()
        settle()
        org.junit.Assert.assertEquals("typed search gone", 0, list.adapter!!.itemCount)
        mic.answer(Clip.NothingHeard)
        settle()
        org.junit.Assert.assertEquals("", box.text.toString())
        org.junit.Assert.assertEquals(0, list.adapter!!.itemCount)
        org.junit.Assert.assertEquals(a.getString(com.saicmotor.media.R.string.voice_nothing), box.hint.toString())
        org.junit.Assert.assertEquals(emptyList<String>(), music.calls)
        a.snap("28_search_voice_nothing_day")
    }

    /**
     * Pressing the mic again: done speaking.  Whisper making "Thank you." of
     * it (what it hears in a quiet clip) is nothing heard, not a search.
     */
    @Test fun search_by_voice_stopped_by_hand() {
        nightMode(true)
        val mic = FakeMicrophone(untilStopped = true)
        Voice.microphone = mic; Voice.music = FakeMusic(on = false); Voice.speech = FakeSpeech("Thank you.")
        val a = launch().apply { show(MainActivity.Destination.SEARCH) }
        settle()
        val button = a.findViewById<android.view.View>(com.saicmotor.media.R.id.mic)
        button.performClick()
        settle()
        org.junit.Assert.assertTrue("still listening", mic.listening)
        button.performClick()
        settle()
        org.junit.Assert.assertFalse("stopped", mic.listening)
        val box = a.findViewById<android.widget.EditText>(com.saicmotor.media.R.id.query)
        org.junit.Assert.assertEquals("", box.text.toString())
        org.junit.Assert.assertEquals(a.getString(com.saicmotor.media.R.string.voice_nothing), box.hint.toString())
    }

    /** Whisper's model (~210 MB) isn't kept once the app's behind another screen, Search left showing. */
    @Test fun search_lets_go_of_whisper_behind_another_screen() {
        nightMode(true)
        val speech = FakeSpeech("")
        Voice.microphone = FakeMicrophone(); Voice.music = FakeMusic(on = false); Voice.speech = speech
        launch().apply { show(MainActivity.Destination.SEARCH) }
        settle()
        org.junit.Assert.assertFalse("kept while Search is showing", speech.released)
        activity!!.pause().stop()
        settle()
        org.junit.Assert.assertTrue("let go of", speech.released)
        activity!!.destroy()
        activity = null
    }

    /**
     * A name Whisper mishears is searched for as the library has it, and the
     * server's asked for each search once (1.0.24-pre2: "Bullet Form My
     * Valentine", and nothing found).
     */
    @Test fun search_by_voice_misheard_name() {
        nightMode(true)
        fake.finds = { it == "Harbour Lights" }
        val mic = FakeMicrophone()
        Voice.microphone = mic; Voice.music = FakeMusic(on = false); Voice.speech = FakeSpeech("Play Harbor Lights.")
        val a = launch().apply { show(MainActivity.Destination.SEARCH) }
        settle()
        a.findViewById<android.view.View>(com.saicmotor.media.R.id.mic).performClick()
        settle()
        mic.hears(FloatArray(16_000))
        settle()
        val box = a.findViewById<android.widget.EditText>(com.saicmotor.media.R.id.query)
        val list = a.findViewById<androidx.recyclerview.widget.RecyclerView>(com.saicmotor.media.R.id.list)
        org.junit.Assert.assertEquals("Harbour Lights", box.text.toString())
        org.junit.Assert.assertTrue("found", list.adapter!!.itemCount > 0)
        org.junit.Assert.assertEquals(listOf("Harbor Lights", "Harbour Lights"), fake.searches)
    }

    /** Whisper not loading says voice search isn't working; typing still does. */
    @Test fun search_by_voice_when_whisper_fails() {
        nightMode(true)
        val mic = FakeMicrophone()
        Voice.microphone = mic; Voice.music = FakeMusic(on = false); Voice.speech = FakeSpeech("Kestrel", failToLoad = true)
        val a = launch().apply { show(MainActivity.Destination.SEARCH) }
        settle()
        a.findViewById<android.view.View>(com.saicmotor.media.R.id.mic).performClick()
        settle()
        mic.hears(FloatArray(16_000))
        settle()
        val box = a.findViewById<android.widget.EditText>(com.saicmotor.media.R.id.query)
        org.junit.Assert.assertEquals(a.getString(com.saicmotor.media.R.string.voice_failed), box.hint.toString())
        org.junit.Assert.assertTrue("the mic can be pressed again", a.findViewById<android.view.View>(com.saicmotor.media.R.id.mic).isEnabled)
    }

    /** The start of a song: the whole progress ball shows at the far left. */
    @Test fun song_start_night() {
        nightMode(true); playing()
        PlayerState.transport.value = PlayerState.transport.value.copy(positionMs = 0)
        launch().snap("24_song_start_night")
    }
    @Test fun queue_night()    { nightMode(true); playing(); launch().apply { show(MainActivity.Destination.QUEUE) }.snap("11_queue_night") }

    // Lyrics

    private fun MainActivity.lines(): androidx.recyclerview.widget.RecyclerView = findViewById(com.saicmotor.media.R.id.list)

    /** The lines in the accent colour, which marks the one being sung. */
    private fun MainActivity.lit(): List<String> {
        val accent = androidx.core.content.ContextCompat.getColor(this, com.saicmotor.media.R.color.accent_ink)
        val list = lines()
        return (0 until list.childCount).map { list.getChildAt(it) as android.widget.TextView }
            .filter { it.currentTextColor == accent }.map { it.text.toString() }
    }

    private fun MainActivity.message(): String {
        val state = findViewById<android.view.View>(com.saicmotor.media.R.id.state)
        return if (state.visibility != android.view.View.VISIBLE) ""
               else state.findViewById<android.widget.TextView>(com.saicmotor.media.R.id.body).text.toString()
    }

    private fun at(ms: Long) { PlayerState.transport.value = PlayerState.transport.value.copy(positionMs = ms) }

    /** The line being sung is lit and in view, as the song goes on and after a skip in it. */
    @Test fun lyrics_night() {
        nightMode(true); playing()
        val a = launch().apply { show(MainActivity.Destination.LYRICS) }
        a.snap("25_lyrics_night")
        org.junit.Assert.assertEquals(listOf(Sample.words[10].text), a.lit())
        at(89_500); settle()
        org.junit.Assert.assertEquals("the next line", listOf(Sample.words[11].text), a.lit())
        at(144_900); settle()
        org.junit.Assert.assertEquals("near the end", listOf(Sample.words[18].text), a.lit())
        at(3_000); settle()
        org.junit.Assert.assertEquals("before the first line", emptyList<String>(), a.lit())
        val first = a.lines().getChildAt(0) as android.widget.TextView
        org.junit.Assert.assertEquals("from the top", Sample.words[0].text, first.text.toString())
        org.junit.Assert.assertTrue("a line can be tapped", first.isClickable)
    }

    /** Touched, the page stays where it is for a while; a line tapped is gone to, and followed from there. */
    @Test fun lyrics_scrolled_by_hand_and_tapped() {
        nightMode(true); playing()
        val a = launch().apply { show(MainActivity.Destination.LYRICS) }
        settle()
        val seeks = mutableListOf<Long>()
        com.saicmotor.media.ui.common.Playback.controller = controllerNoting(seeks)
        com.saicmotor.media.ui.common.Playback.seekTo(1)
        org.junit.Assert.assertEquals("noted", listOf(1L), seeks)
        seeks.clear()
        val list = a.lines()
        fun top() = (list.getChildAt(0) as android.widget.TextView).let { "${list.getChildAdapterPosition(it)} at ${it.top}" }
        val before = top()
        val now = android.os.SystemClock.uptimeMillis()
        for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_CANCEL))
            list.dispatchTouchEvent(android.view.MotionEvent.obtain(now, now, action, 600f, 300f, 0))
        at(89_500); settle()
        org.junit.Assert.assertEquals("still lit", listOf(Sample.words[11].text), a.lit())
        org.junit.Assert.assertEquals("not moved", before, top())
        val tapped = (0 until list.childCount).map { list.getChildAt(it) as android.widget.TextView }
            .first { it.text.toString() == Sample.words[13].text }
        tapped.performClick(); settle()
        org.junit.Assert.assertEquals("gone to", listOf(Sample.words[13].atMs), seeks)
        at(Sample.words[13].atMs); settle()
        org.junit.Assert.assertEquals(listOf(Sample.words[13].text), a.lit())
        org.junit.Assert.assertNotEquals("followed again", before, top())
        com.saicmotor.media.ui.common.Playback.controller = null
    }

    /**
     * A player's controls that note where they're told to go.  (Robolectric's
     * own session drops what it's told: this one answers in its place.)
     */
    private fun controllerNoting(seeks: MutableList<Long>): android.support.v4.media.session.MediaControllerCompat {
        val binder = Class.forName("android.media.session.ISessionController")
        val session = java.lang.reflect.Proxy.newProxyInstance(binder.classLoader, arrayOf(binder)) { _, method, args ->
            if (method.name == "seekTo") seeks += args.last() as Long
            when (method.returnType) {
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 0L
                android.os.IBinder::class.java -> android.os.Binder()
                else -> null
            }
        }
        val token = android.media.session.MediaSession.Token::class.java.getDeclaredConstructor(binder)
            .apply { isAccessible = true }.newInstance(session)
        return android.support.v4.media.session.MediaControllerCompat(
            ApplicationProvider.getApplicationContext<Context>(),
            android.support.v4.media.session.MediaSessionCompat.Token.fromToken(token))
    }

    /** Words with no times: all of them plain, to scroll by hand. */
    @Test fun lyrics_not_timed_day() {
        nightMode(false); playing()
        fake.words = { SubsonicLyrics(synced = false, lines = Sample.words.map { it.copy(atMs = 0) }) }
        val a = launch().apply { show(MainActivity.Destination.LYRICS) }
        a.snap("26_lyrics_not_timed_day")
        org.junit.Assert.assertEquals("none lit", emptyList<String>(), a.lit())
        val first = a.lines().getChildAt(0) as android.widget.TextView
        org.junit.Assert.assertEquals("from the top", Sample.words[0].text, first.text.toString())
        org.junit.Assert.assertFalse("nowhere to go to", first.isClickable)
    }

    @Test fun lyrics_none_night() {
        nightMode(true); playing()
        fake.words = { SubsonicLyrics.NONE }
        val a = launch().apply { show(MainActivity.Destination.LYRICS) }
        a.snap("27_lyrics_none_night")
        org.junit.Assert.assertEquals("No lyrics for this song.", a.message())
        PlayerState.nowPlaying.value = null
        settle()
        org.junit.Assert.assertEquals("Nothing playing", a.message())
    }

    /** The song changes before the last one's words have come: only the new one's are shown. */
    @Test fun lyrics_follow_the_song() {
        nightMode(true); playing()
        fake.words = { SubsonicLyrics(synced = false, lines = listOf(LyricLine(0, "Words of $it"))) }
        val slow = Slow()
        val a = launch()
        Library.io = slow
        a.show(MainActivity.Destination.LYRICS); settle()
        org.junit.Assert.assertEquals("nothing yet", 0, a.lines().adapter!!.itemCount)
        PlayerState.nowPlaying.value = PlayerState.nowPlaying.value!!.copy(mediaId = "sub:s3-1", title = "Breakwater")
        settle()
        slow.answerLatest(); settle()
        slow.answer(); settle()
        org.junit.Assert.assertEquals("Words of s3-1", (a.lines().getChildAt(0) as android.widget.TextView).text.toString())
        org.junit.Assert.assertEquals(1, a.lines().adapter!!.itemCount)
    }

    /** As Navidrome sends them: timed ones first, the offset taken off, blank lines tidied. */
    @Test fun lyrics_from_navidrome() {
        FakeNavidrome().use { server ->
            val cfg = com.saicmotor.media.data.SubsonicSettings.Config(server.url, "me", "secret")
            server.lyrics["both"] = """{"lang":"eng","synced":false,"line":[{"value":"Not timed"}]},
                {"displayArtist":"Artist","lang":"xxx","offset":500,"synced":true,"line":[{"start":0,"value":""},
                {"start":300,"value":"First "},{"start":4000,"value":""},{"start":5000,"value":" "},{"start":9000,"value":"Second"},{"start":12000,"value":""}]}"""
            server.lyrics["plain"] = """{"lang":"eng","synced":false,"line":[{"value":"One"},{"value":""},{"value":"Two"}]}"""
            server.lyrics["blank"] = """{"lang":"eng","synced":false,"line":[{"value":""}]}"""
            org.junit.Assert.assertEquals(
                SubsonicLyrics(true, listOf(LyricLine(0, "First"), LyricLine(3_500, ""), LyricLine(8_500, "Second"))),
                SubsonicClient.getLyrics(cfg, "both"))
            org.junit.Assert.assertEquals(
                SubsonicLyrics(false, listOf(LyricLine(0, "One"), LyricLine(0, ""), LyricLine(0, "Two"))),
                SubsonicClient.getLyrics(cfg, "plain"))
            org.junit.Assert.assertEquals(SubsonicLyrics.NONE, SubsonicClient.getLyrics(cfg, "blank"))
            org.junit.Assert.assertEquals("none sent", SubsonicLyrics.NONE, SubsonicClient.getLyrics(cfg, "other"))
        }
    }

    @Test fun nothing_queued_night() { nightMode(true); launch().apply { show(MainActivity.Destination.QUEUE) }.snap("28_nothing_queued_night") }

    @Test fun settings_night() { nightMode(true); playing(); launch().apply { show(MainActivity.Destination.SETTINGS) }.snap("12_settings_night") }
    @Test fun empty_first_run() { nightMode(true); fake.configured = false; launch().snap("13_first_run_night") }
    @Test fun offline_day() {
        nightMode(false)
        fake.failWith = SubsonicException(SubsonicException.Kind.NETWORK, "Couldn't reach the server")
        launch().snap("14_offline_day")
    }
    @Test fun widgets() {
        nightMode(true)
        val a = launch()
        val host = android.widget.LinearLayout(a).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setBackgroundColor(0xFF000000.toInt())
            setPadding(40, 40, 40, 40)
        }
        val inflater = android.view.LayoutInflater.from(a)
        fun add(layout: Int, w: Int, h: Int) {
            val v = inflater.inflate(layout, host, false)
            host.addView(v, android.widget.LinearLayout.LayoutParams(w, h).apply { marginEnd = 40 })
            v.findViewById<android.widget.TextView>(com.saicmotor.media.R.id.widget_title)?.text = "Golden Hour Traffic"
            v.findViewById<android.widget.TextView>(com.saicmotor.media.R.id.widget_artist)?.text = "Harbour Lights"
        }
        add(com.saicmotor.media.R.layout.widget_1x1, 213, 213)
        add(com.saicmotor.media.R.layout.widget_2x1, 450, 213)
        add(com.saicmotor.media.R.layout.widget_2x2, 500, 500)
        a.setContentView(host)
        a.snap("18_widgets_night")
    }
    @Test fun nothing_playing_night() { nightMode(true); launch().snap("15_nothing_playing_night") }
    /** The last song of a long album is playing: the album page opens scrolled to it. */
    @Test fun album_follows_playing_night() {
        nightMode(true); playing()
        val last = Sample.songs(21)[10]
        PlayerState.nowPlaying.value = PlayerState.nowPlaying.value!!.copy(mediaId = "sub:${last.id}", title = last.title)
        launch().apply { openAlbum("al21") }.snap("19_album_follows_playing_night")
    }
    /**
     * Switching Library to Artists on a slow connection: the albums go, and
     * it shows it's loading.  (The page was blank until the artists came,
     * with nothing to say they were on their way.)
     */
    @Test fun library_switching_night() {
        nightMode(true); playing()
        val a = launch().apply { show(MainActivity.Destination.LIBRARY) }
        settle()
        val list = a.findViewById<androidx.recyclerview.widget.RecyclerView>(com.saicmotor.media.R.id.list)
        org.junit.Assert.assertTrue("albums shown", list.adapter!!.itemCount > 0)
        val slow = Slow()
        Library.io = slow
        a.findViewById<android.view.View>(com.saicmotor.media.R.id.seg_artists).performClick()
        settle()
        org.junit.Assert.assertEquals("nothing left of Albums", 0, list.adapter!!.itemCount)
        val state = a.findViewById<android.view.View>(com.saicmotor.media.R.id.state)
        org.junit.Assert.assertEquals("loading", android.view.View.VISIBLE, state.visibility)
        org.junit.Assert.assertEquals("the spinner", android.view.View.VISIBLE,
            state.findViewById<android.view.View>(com.saicmotor.media.R.id.progress).visibility)
        slow.answer()
        settle()
        org.junit.Assert.assertEquals(Sample.artists.size, list.adapter!!.itemCount)
    }

    /**
     * Saved again while the last save's server was still being tried: what
     * Settings says is how the new one went.  (The first try, giving up
     * later, said "Can't reach your server" over "Connected".)
     */
    @Test fun settings_saved_again_while_connecting() {
        nightMode(true)
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        com.saicmotor.media.data.SubsonicSettings.save(ctx, com.saicmotor.media.data.SubsonicSettings.Config("https://music.example.com", "demo", "secret"))
        val a = launch().apply { show(MainActivity.Destination.SETTINGS) }
        settle()
        val slow = Slow()
        Library.io = slow
        val url = a.findViewById<android.widget.EditText>(com.saicmotor.media.R.id.url)
        val save = a.findViewById<android.view.View>(com.saicmotor.media.R.id.save)
        url.setText("music.exampel.com"); save.performClick(); settle()     // a typo: never answers
        url.setText("music.example.com"); save.performClick(); settle()
        slow.answerLatest()                                                 // the right one answers
        settle()
        fake.failWith = SubsonicException(SubsonicException.Kind.NETWORK, "Couldn't reach the server")
        slow.answer()                                                       // the typo gives up
        settle()
        val status = a.findViewById<android.widget.TextView>(com.saicmotor.media.R.id.status).text.toString()
        org.junit.Assert.assertEquals("Connected to Navidrome 0.53.3", status)
    }

    /** A library that answers only when told to. */
    private class Slow : kotlinx.coroutines.CoroutineDispatcher() {
        private val waiting = ArrayDeque<Runnable>()
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { waiting += block }
        fun answer() { while (waiting.isNotEmpty()) waiting.removeFirst().run() }
        fun answerLatest() { waiting.removeLast().run() }
    }

    /**
     * Home pressed while the car's still listening: the music carries on.
     * (The microphone takes a moment to stop, and by then the screen had let
     * go of the player: the music stayed paused.)
     */
    @Test fun search_by_voice_left_while_listening() {
        nightMode(true); playing()
        val music = FakeMusic(on = true)
        val mic = object : com.saicmotor.media.voice.Microphone {
            @Volatile var listening = false
            override suspend fun listen(stop: () -> Boolean): Clip = kotlinx.coroutines.withContext(Dispatchers.IO) {
                listening = true
                while (isActive) Thread.sleep(30)
                Clip.NothingHeard
            }
        }
        Voice.microphone = mic; Voice.music = music; Voice.speech = FakeSpeech("")
        val a = launch().apply { show(MainActivity.Destination.SEARCH) }
        settle()
        a.findViewById<android.view.View>(com.saicmotor.media.R.id.mic).performClick()
        val until = System.currentTimeMillis() + 5_000
        while (!mic.listening && System.currentTimeMillis() < until) settle()
        org.junit.Assert.assertEquals("paused to listen", listOf("pause"), music.calls)
        activity!!.pause().stop()
        org.junit.Assert.assertEquals("on again before the screen lets go of the player", listOf("pause", "play"), music.calls)
        Thread.sleep(100)
        settle()
        org.junit.Assert.assertEquals("and only once", listOf("pause", "play"), music.calls)
    }

    /**
     * Home pressed just after the server's first set up: the app goes to its
     * own home page a moment later, which it can't do behind another screen.
     * (It crashed, the music with it.)
     */
    @Test fun settings_first_set_up_then_left() {
        nightMode(true); fake.configured = false
        val a = launch()
        a.findViewById<android.widget.EditText>(com.saicmotor.media.R.id.url).setText("music.example.com")
        a.findViewById<android.widget.EditText>(com.saicmotor.media.R.id.username).setText("demo")
        a.findViewById<android.widget.EditText>(com.saicmotor.media.R.id.password).setText("secret")
        a.findViewById<android.view.View>(com.saicmotor.media.R.id.save).performClick()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        org.junit.Assert.assertEquals("Connected to Navidrome 0.53.3",
            a.findViewById<android.widget.TextView>(com.saicmotor.media.R.id.status).text.toString())
        activity!!.pause().stop().saveInstanceState(android.os.Bundle())
        settle()
    }

    // Covers, through the app's own image loader

    /** A server that sends [replies] in turn (each a type and a body), noting what it's asked. */
    private class CoverServer(vararg replies: Pair<String, ByteArray>) : AutoCloseable {
        private val server = java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val url = "http://127.0.0.1:${server.localPort}"
        init {
            val left = java.util.concurrent.ConcurrentLinkedQueue(replies.toList())
            Thread {
                try {
                    while (true) server.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader()
                        var line = reader.readLine()
                        asked += line
                        while (!line.isNullOrEmpty()) line = reader.readLine()
                        val (type, body) = left.poll() ?: ("text/plain" to ByteArray(0))
                        socket.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(body); flush()
                        }
                    }
                } catch (_: Exception) {}
            }.apply { isDaemon = true; start() }
        }
        override fun close() = server.close()
    }

    private val png = java.io.ByteArrayOutputStream()
        .also { FakeCovers.paint("al9", 64).compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

    /** Loads a cover as the screens do. */
    private fun ImageLoader.cover(url: String): ImageResult {
        var result: ImageResult? = null
        val key = com.saicmotor.media.ui.common.coverCacheKey(url)
        enqueue(coil.request.ImageRequest.Builder(ApplicationProvider.getApplicationContext<Context>())
            .data(url).size(64).diskCacheKey(key).memoryCacheKey(key)
            .listener(onSuccess = { _, r -> result = r }, onError = { _, r -> result = r })
            .build())
        val until = System.currentTimeMillis() + 10_000
        while (result == null && System.currentTimeMillis() < until) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        return result!!
    }

    private fun appsImageLoader() =
        ApplicationProvider.getApplicationContext<com.saicmotor.media.MyApplication>().newImageLoader()

    /**
     * Navidrome couldn't draw a cover in time, and sends an error message (as
     * its errors come: 200 OK, JSON): the cover's fetched the next time it's
     * wanted.  (The message was kept as the cover, which stayed blank for
     * good.)
     */
    @Test fun an_error_message_isnt_kept_as_the_cover() {
        val error = """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":0,"message":"context deadline exceeded"}}}"""
        CoverServer("application/json" to error.toByteArray(), "image/png" to png).use { server ->
            val url = "${server.url}/rest/getCoverArt?id=al-9&size=600&u=demo&t=token&s=salt"
            val loader = appsImageLoader()
            org.junit.Assert.assertTrue("no cover this time", loader.cover(url) is coil.request.ErrorResult)
            val second = loader.cover(url)
            org.junit.Assert.assertEquals("asked for again", 2, server.asked.size)
            org.junit.Assert.assertTrue("there the next time: $second", second is SuccessResult)
            loader.shutdown()
        }
    }

    /**
     * Covers of songs queued before the password was changed are asked for
     * with the login as it is now.  (With the old one, they were refused.)
     */
    @Test fun covers_are_asked_for_with_the_login_as_it_is_now() {
        CoverServer("image/png" to png).use { server ->
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            com.saicmotor.media.data.SubsonicSettings.save(ctx, com.saicmotor.media.data.SubsonicSettings.Config(server.url, "renamed", "changed"))
            val loader = appsImageLoader()
            loader.cover("${server.url}/rest/getCoverArt?id=al-9&size=600&u=demo&t=token&s=salt")
            val asked = server.asked.single()
            org.junit.Assert.assertTrue("the same cover: $asked", "id=al-9&size=600&" in asked)
            org.junit.Assert.assertTrue("the login now: $asked", "u=renamed&" in asked && "u=demo" !in asked)
            loader.shutdown()
        }
    }

    /**
     * The now-playing panel's cover couldn't be had (no signal): it's shown
     * once the player has it, during that song.  (The panel stayed blank
     * until the next song.)
     */
    @Test fun a_cover_that_comes_late_is_shown() {
        nightMode(true)
        val app = ApplicationProvider.getApplicationContext<Application>()
        var signal = false
        Coil.setImageLoader(ImageLoader.Builder(app).components {
            add(Interceptor { chain ->
                if (signal) SuccessResult(BitmapDrawable(app.resources, FakeCovers.paint("al21")), chain.request, DataSource.DISK)
                else coil.request.ErrorResult(chain.request.error, chain.request, java.io.IOException("no signal"))
            })
        }.build())
        fun song(art: Bitmap?) = NowPlaying.from(android.support.v4.media.MediaMetadataCompat.Builder()
            .putString(android.support.v4.media.MediaMetadataCompat.METADATA_KEY_MEDIA_ID, "sub:s1")
            .putString(android.support.v4.media.MediaMetadataCompat.METADATA_KEY_TITLE, "Pier Lights")
            .putString(android.support.v4.media.MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON_URI, "fake://cover/al21")
            .apply { if (art != null) putBitmap(android.support.v4.media.MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art) }
            .build())
        PlayerState.nowPlaying.value = song(null)
        val a = launch()
        // (The home page's albums have a view called cover each, too.)
        val cover = a.findViewById<android.view.View>(com.saicmotor.media.R.id.panel)
            .findViewById<android.widget.ImageView>(com.saicmotor.media.R.id.cover)
        org.junit.Assert.assertFalse("blank", cover.drawable is BitmapDrawable)
        signal = true
        PlayerState.nowPlaying.value = song(FakeCovers.paint("al21", 320))
        settle()
        org.junit.Assert.assertTrue("shown: ${cover.drawable}", cover.drawable is BitmapDrawable ||
            (cover.drawable as? coil.drawable.CrossfadeDrawable)?.end is BitmapDrawable)
    }

    private fun MainActivity.panelCover(): android.widget.ImageView =
        findViewById<android.view.View>(com.saicmotor.media.R.id.panel).findViewById(com.saicmotor.media.R.id.cover)

    /**
     * On to a song with no cover while the last one's is still on its way:
     * the panel stays without one.  (The last song's cover turned up on it.)
     */
    @Test fun a_song_with_no_cover_isnt_shown_the_last_ones() {
        nightMode(true); playing()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val coming = kotlinx.coroutines.CompletableDeferred<Unit>()
        Coil.setImageLoader(ImageLoader.Builder(app).components {
            add(Interceptor { chain ->
                coming.await()
                SuccessResult(BitmapDrawable(app.resources, FakeCovers.paint("al21")), chain.request, DataSource.NETWORK)
            })
        }.build())
        val a = launch()
        PlayerState.nowPlaying.value = PlayerState.nowPlaying.value!!.copy(mediaId = "sub:s2", title = "Pier Lights", artUri = null)
        settle()
        val none = a.panelCover().drawable
        coming.complete(Unit)
        settle()
        org.junit.Assert.assertSame("still no cover", none, a.panelCover().drawable)
    }

    /**
     * The song ends while the seek bar's held: letting go leaves the next
     * one alone.  (It was sent to where the last one's bar had been.)
     */
    @Test fun the_seek_bar_held_as_the_song_changes() {
        nightMode(true); playing()
        val a = launch()
        val seeks = mutableListOf<Long>()
        com.saicmotor.media.ui.common.Playback.controller = controllerNoting(seeks)
        val bar = a.findViewById<android.widget.SeekBar>(com.saicmotor.media.R.id.seek)
        fun touch(action: Int, across: Float) {
            val now = android.os.SystemClock.uptimeMillis()
            bar.dispatchTouchEvent(android.view.MotionEvent.obtain(now, now, action, bar.width * across, bar.height / 2f, 0))
        }
        touch(android.view.MotionEvent.ACTION_DOWN, 0.5f)
        touch(android.view.MotionEvent.ACTION_MOVE, 0.6f)
        touch(android.view.MotionEvent.ACTION_UP, 0.6f)
        org.junit.Assert.assertEquals("dragged in the song: gone to", 1, seeks.size)
        touch(android.view.MotionEvent.ACTION_DOWN, 0.9f)
        touch(android.view.MotionEvent.ACTION_MOVE, 0.95f)
        PlayerState.nowPlaying.value = PlayerState.nowPlaying.value!!.copy(mediaId = "sub:s2", title = "Pier Lights")
        settle()
        touch(android.view.MotionEvent.ACTION_UP, 0.95f)
        org.junit.Assert.assertEquals("the next song's left alone", 1, seeks.size)
        com.saicmotor.media.ui.common.Playback.controller = null
    }

    /** Search opened and left again in the same moment: nothing's waiting to bring its keyboard up.  (It crashed.) */
    @Test fun search_left_at_once() {
        nightMode(true); playing()
        val a = launch()
        a.show(MainActivity.Destination.SEARCH)
        a.supportFragmentManager.executePendingTransactions()
        a.show(MainActivity.Destination.HOME)
        a.supportFragmentManager.executePendingTransactions()
        settle()
    }

    /** Lists still coming from the old server when another's set up aren't shown as the new one's. */
    @Test fun the_old_servers_lists_arent_kept_for_the_new_one() {
        val slow = Slow()
        Library.io = slow
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        fun ask(): () -> String {
            var got = ""
            scope.launch { got = Library.load("name") { serverName!! } }
            return { got }
        }
        val old = ask()
        Library.clearCache()
        slow.answer()
        org.junit.Assert.assertEquals("music.example.com", old())
        Library.source = object : LibrarySource by fake { override val serverName get() = "new.example.com" }
        val new = ask()
        slow.answer()
        org.junit.Assert.assertEquals("new.example.com", new())
    }

    /** An album where only some songs say which disc they're on: no "Disc 0". */
    @Test fun an_album_with_some_discs_unknown() {
        nightMode(true); playing()
        val songs = Sample.songs(21)
        Library.source = object : LibrarySource by fake {
            override fun album(id: String) = SubsonicAlbumDetail(Sample.albums[21], songs.mapIndexed { i, s -> s.copy(disc = if (i < 3) 0 else 1 + i / 7) })
        }
        val a = launch().apply { openAlbum("al21") }
        settle()
        val adapter = a.findViewById<androidx.recyclerview.widget.RecyclerView>(com.saicmotor.media.R.id.list).adapter as com.saicmotor.media.ui.common.RowsAdapter
        org.junit.Assert.assertEquals(listOf("Disc 1", "Disc 2"),
            adapter.currentList.filterIsInstance<com.saicmotor.media.ui.common.Row.Heading>().map { it.text })
    }
}