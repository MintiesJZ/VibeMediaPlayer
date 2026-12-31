package shots

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.media.MediaFormat
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import androidx.media3.datasource.DataSpec
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.saicmotor.common.CommandParcelable
import com.saicmotor.media.data.SubsonicSettings
import com.saicmotor.media.service.MediaCache
import com.saicmotor.media.service.MediaService
import com.saicmotor.media.service.ResumeStore
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.shadows.ShadowMediaCodecList
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Songs really playing, from a made-up Navidrome (see [FakeNavidrome]) that
 * misbehaves the way a car's connection does.  A stand-in Opus decoder notes
 * every packet it's given, so the tests can tell exactly what was heard.
 */
@RunWith(AndroidJUnit4::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [28], qualifiers = "w1920dp-h720dp-land-mdpi", shadows = [InstantAudioTrack::class])
class StreamingTest {

    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val looper get() = shadowOf(Looper.getMainLooper())
    private lateinit var server: FakeNavidrome
    /** (song number, packet number) of everything the decoder was given, in order. */
    private val heard = CopyOnWriteArrayList<Pair<Int, Int>>()

    @Before
    fun setUp() {
        freshCache()
        server = FakeNavidrome()
        SubsonicSettings.save(app, SubsonicSettings.Config(server.url, "me", "secret"))
        val format = MediaFormat().apply { setString(MediaFormat.KEY_MIME, "audio/opus") }
        ShadowMediaCodecList.addCodec(
            MediaCodecInfoBuilder.newBuilder().setName("fake.opus").setIsEncoder(false)
                .setCapabilities(MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                    .setMediaFormat(format).setIsEncoder(false).build())
                .build())
        // Media3 remembers the decoders it found: earlier tests looked before this one was there.
        androidx.media3.exoplayer.mediacodec.MediaCodecUtil.clearDecoderInfoCache()
        ShadowMediaCodec.addDecoder("fake.opus", ShadowMediaCodec.CodecConfig(64 * 1024, 64 * 1024) { input, output ->
            OggOpus.label(input)?.let { heard += it }
            input.position(input.limit())
            output.put(ByteArray(3840))   // 20 ms of 48 kHz stereo
        })
    }

    @After
    fun tearDown() = server.close()

    // Helpers

    private fun MediaService.player(): ExoPlayer =
        MediaService::class.java.getDeclaredField("player").apply { isAccessible = true }.get(this) as ExoPlayer

    /** A new song cache, as a new process opens it (the app keeps one for as long as it runs). */
    private fun freshCache() {
        val field = MediaCache::class.java.getDeclaredField("cache").apply { isAccessible = true }
        (field.get(null) as? androidx.media3.datasource.cache.SimpleCache)?.release()
        field.set(null, null)
    }

    /** The service, started by the launcher as the car comes on, playing the queue last saved. */
    private fun startService(): MediaService {
        val s = Robolectric.buildService(MediaService::class.java).create().get()
        looper.idle()
        s.onStartCommand(Intent().setComponent(ComponentName(app, MediaService::class.java))
            .putExtra(CommandParcelable.COMMAND_KEY,
                CommandParcelable(CommandParcelable.SWITCH_SOURCE_ONLY_PLAY, "com.saicmotor.launcher", 0, -1)), 0, 1)
        return s
    }

    /** The server's songs as an album queue, saved as the app saves it, then played from the first. */
    private fun startPlaying(): MediaService {
        val store = ResumeStore(app)
        val items = server.songs.values.map {
            ResumeStore.SavedItem("sub:${it.id}", it.title, "Artist", "Album", null, "al1", "ar1", it.listedSeconds * 1_000L)
        }
        store.saveQueue(MediaService.ONLINE_ROOT, ResumeStore.QueueKind.BROWSE, MediaService.albumNodeId("al1"))
        store.saveItem(items.first(), 0L)
        store.saveSnapshot(items)
        return startService()
    }

    private fun packets(song: Int) = server.songs.values.elementAt(song).seconds * 1000 / OggOpus.PACKET_MS

    /** Song [song] played right to its end. */
    private fun heardAll(song: Int) = heard.any { it.first == song && it.second == packets(song) - 1 }

    /**
     * Lets the car run for up to [ms] on its clock (stopping early once [until]),
     * noting which song was playing when; [during] gets the time so far.
     */
    private fun drive(s: MediaService, ms: Long, until: () -> Boolean = { false },
                      during: (Long) -> Unit = {}): List<Pair<Long, String?>> {
        val start = SystemClock.elapsedRealtime()
        val songs = ArrayList<Pair<Long, String?>>()
        while (SystemClock.elapsedRealtime() - start < ms && !until()) {
            looper.idleFor(Duration.ofMillis(20))
            Thread.sleep(2)
            val t = SystemClock.elapsedRealtime() - start
            during(t)
            val id = s.player().currentMediaItem?.mediaId
            if (songs.lastOrNull()?.second != id) songs += t to id
        }
        return songs
    }

    /** What the decoder got of [song], in order: every packet once, from the first, is the whole song. */
    private fun assertHeardWhole(song: Int) =
        assertEquals("song $song heard once, start to end, nothing missed or repeated",
            (0 until packets(song)).toList(), heard.filter { it.first == song }.map { it.second })

    private fun streamRequests(song: Int) = server.streamRequests(server.songs.keys.elementAt(song))

    /** The song as it is in the song cache. */
    private fun kept(song: Int): ByteArray {
        val mediaId = "sub:" + server.songs.keys.elementAt(song)
        val length = MediaCache.cachedBytesFromStart(app, mediaId)
        if (length == 0L) return ByteArray(0)
        val source = MediaCache.dataSourceFactory(app).createDataSource()
        source.open(DataSpec.Builder().setUri(Uri.parse("http://127.0.0.1:9/")).setKey(MediaCache.keyFor(mediaId))
            .setLength(length).build())
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = source.read(buffer, 0, buffer.size)
            if (n == androidx.media3.common.C.RESULT_END_OF_INPUT) break
            out.write(buffer, 0, n)
        }
        source.close()
        return out.toByteArray()
    }

    /** The whole song is in the cache, the same as the server's (but for the serial number each transcode gets). */
    private fun assertKeptWhole(song: Int) {
        val original = server.songs.values.elementAt(song).opus
        assertEquals("song $song kept whole", original.size, kept(song).size)
        assertArrayEquals("song $song kept as sent", OggOpus.withSerial(original, 0), OggOpus.withSerial(kept(song), 0))
        assertEquals(1.0f, MediaCache.cachedFraction(app, "sub:" + server.songs.keys.elementAt(song)))
    }

    /**
     * What's in the song cache for [song] is the song (as far as it goes): a
     * piece the player and the look-ahead both wanted at once may be missing,
     * but nothing in it is anything else.
     */
    private fun assertKeptIsTheSong(song: Int) {
        val original = server.songs.values.elementAt(song).opus
        val kept = kept(song)
        assertTrue("song $song: ${kept.size} bytes kept of ${original.size}", kept.size <= original.size)
        val serialAndChecksum = HashSet<Int>()
        var i = 0
        while (i + 27 <= original.size) {
            for (k in 14..17) serialAndChecksum += i + k
            for (k in 22..25) serialAndChecksum += i + k
            val segments = original[i + 26].toInt() and 0xFF
            i += 27 + segments + (0 until segments).sumOf { original[i + 27 + it].toInt() and 0xFF }
        }
        for (k in kept.indices) if (k !in serialAndChecksum && kept[k] != original[k]) {
            throw AssertionError("song $song: what's kept differs from the song at byte $k")
        }
    }

    // Tests

    /**
     * Every song is kept as it plays, whether the look-ahead downloaded it or
     * the player streamed it, and none is downloaded twice.  (The player's
     * songs weren't kept (ExoPlayer doesn't keep a stream of unknown length)
     * so the look-ahead then downloaded each next song a second time.  And
     * where the two overlapped, both fetched the song and a piece went
     * unkept.)
     */
    @Test
    fun everySongIsKeptAndNoneDownloadedTwice() {
        server.addSongs(3, seconds = 10)
        val s = startPlaying()
        drive(s, 60_000, until = { heardAll(2) })
        for (song in 0..2) {
            assertHeardWhole(song)
            assertKeptWhole(song)
            assertEquals("song $song fetched once: ${streamRequests(song).map { it.range }}", 1, streamRequests(song).size)
        }
        s.onDestroy()
    }

    /**
     * The connection drops part-way through a song still streaming (Wi-Fi to
     * mobile data leaving home): it carries on from where it was, not from
     * the start, and the song is still kept whole.
     */
    @Test
    fun aDroppedConnectionCarriesOnWhereItWas() {
        server.addSongs(2, seconds = 10)
        server.plan = { song, attempt -> if (song == 0 && attempt == 1) FakeNavidrome.Reply.CutAfter(100_000) else FakeNavidrome.Reply.Whole }
        val s = startPlaying()
        drive(s, 60_000, until = { heardAll(1) })
        assertHeardWhole(0)
        assertHeardWhole(1)
        // Part-way, not from the start: how far depends on how much the player
        // had read when the connection was reset (what hadn't been is lost).
        val again = streamRequests(0)[1]
        assertTrue("asked to carry on from part-way: ${again.range}", again.range!!.removePrefix("bytes=").substringBefore('-').toInt() in 1..100_000)
        assertKeptWhole(0)
        s.onDestroy()
    }

    /**
     * The next song comes up (a skip, or a slow signal) while the look-ahead
     * is still downloading it: the player takes it from that download, so
     * it's fetched once and kept whole.  (The player used to fetch it again
     * alongside; a piece read while the look-ahead still held it went unkept,
     * and on a slow signal the two shared the connection.)
     */
    @Test
    fun aSongStillDownloadingWhenSkippedToIsFetchedOnceAndKeptWhole() {
        // A long first song: the player doesn't get on to the next one itself
        // for a while (it loads up to ten minutes ahead).  The next is long
        // enough that the download doesn't hold all of it (what's on disk is
        // read from there).
        server.addSongs(1, seconds = 1_800)
        server.addSongs(1, seconds = 100)
        server.addSongs(1, seconds = 20)
        // The look-ahead's download of song 1 gets going, then stalls for a moment.
        server.plan = { song, attempt -> if (song == 1 && attempt == 1) FakeNavidrome.Reply.StallAfter(120_000, 3_000) else FakeNavidrome.Reply.Whole }
        val s = startPlaying()
        drive(s, 30_000, until = { streamRequests(1).firstOrNull()?.sent?.get() ?: 0 >= 120_000 })
        assertEquals("the look-ahead's downloading it", 1, streamRequests(1).size)
        s.player().seekToNextMediaItem()   // skipped to while it's downloading
        drive(s, 60_000, until = { heardAll(1) })
        println("song 1 requests: ${streamRequests(1).map { "${it.range} ${it.sent.get()}" }}")
        assertHeardWhole(1)
        assertKeptWhole(1)
        assertEquals("fetched once", 1, streamRequests(1).size)
        s.onDestroy()
    }

    /**
     * The same with most of the song in already: the start of it is read
     * from disk, where the look-ahead saves it in pieces as they come, and
     * the rest taken from the download.  (Nothing was on disk until the whole
     * song was in, and the download holds only its latest piece or two: the
     * song was fetched again from the start alongside it.)
     */
    @Test
    fun aSongMostlyDownloadedWhenSkippedToIsFetchedOnce() {
        server.addSongs(1, seconds = 1_800)   // long: the player doesn't get to the next one itself meanwhile
        server.addSongs(1, seconds = 100)
        server.addSongs(1, seconds = 20)
        server.plan = { song, attempt -> if (song == 1 && attempt == 1) FakeNavidrome.Reply.StallAfter(1_300_000, 3_000) else FakeNavidrome.Reply.Whole }
        val s = startPlaying()
        drive(s, 60_000, until = { streamRequests(1).firstOrNull()?.sent?.get() ?: 0 >= 1_300_000 })
        assertEquals("the look-ahead's downloading it", 1, streamRequests(1).size)
        val id = "sub:${server.songs.values.elementAt(1).id}"
        val until = System.currentTimeMillis() + 1_500
        while (MediaCache.cachedBytesFromStart(app, id) < 1_048_576 && System.currentTimeMillis() < until) Thread.sleep(10)
        println("on disk ${MediaCache.cachedBytesFromStart(app, id)} of the ${streamRequests(1)[0].sent.get()} sent so far")
        s.player().seekToNextMediaItem()
        drive(s, 60_000, until = { heardAll(1) })
        println("song 1 requests: ${streamRequests(1).map { "${it.range} ${it.sent.get()}" }}")
        assertHeardWhole(1)
        assertKeptWhole(1)
        assertEquals("fetched once", 1, streamRequests(1).size)
        s.onDestroy()
    }
    /**
     * The connection drops while the player's taking the song from the
     * look-ahead's download: once the server's back, the player fetches the
     * rest itself, and the song's still heard and kept whole.
     */
    @Test
    fun aDownloadCutOffWhileItsSongPlaysIsCarriedOn() {
        server.addSongs(1, seconds = 1_800)   // long: the player doesn't get to the next one itself meanwhile
        server.addSongs(2, seconds = 20)
        server.plan = { song, attempt -> if (song == 1 && attempt == 1) FakeNavidrome.Reply.StallAfter(120_000, 3_000) else FakeNavidrome.Reply.Whole }
        val s = startPlaying()
        drive(s, 30_000, until = { streamRequests(1).firstOrNull()?.sent?.get() ?: 0 >= 120_000 })
        s.player().seekToNextMediaItem()
        drive(s, 90_000, until = { heardAll(1) }, during = { t ->
            if (t in 2_000 until 2_020) server.goDown()      // a dead spot, as the download stalls
            if (t in 12_000 until 12_020) server.comeBack()
        })
        println("song 1 requests: ${streamRequests(1).map { "${it.range} ${it.sent.get()}" }}")
        assertHeardWhole(1)
        assertKeptWhole(1)
        val again = streamRequests(1).last()
        assertTrue("carried on from part-way: ${again.range}", (again.range?.removePrefix("bytes=")?.substringBefore('-')?.toInt() ?: 0) >= 100_000)
        s.onDestroy()
    }

    /**
     * A weak signal (about twice what the music needs): the songs play
     * through their changes without stopping to load.
     */
    @Test
    fun aWeakSignalPlaysThroughSongChanges() {
        server.addSongs(4, seconds = 20)
        server.bytesPerSecond = 200_000
        val s = startPlaying()
        var started = false
        val stalls = ArrayList<String>()
        drive(s, 240_000, until = { heardAll(3) }, during = { t ->
            val p = s.player()
            if (p.isPlaying) started = true
            if (started && p.playWhenReady && p.playbackState == Player.STATE_BUFFERING)
                stalls += "$t ms: song ${p.currentMediaItemIndex} at ${p.currentPosition} ms"
        })
        println("stalls (${stalls.size} ticks): ${stalls.take(20)}")
        for (song in 0..3) assertHeardWhole(song)
        assertTrue("stopped to load ${stalls.size * 20} ms: ${stalls.take(5)}", stalls.size * 20 <= 200)
        s.onDestroy()
    }

    /** No server for a while mid-song (a dead spot): the song waits, then carries on. */
    @Test
    fun aDeadSpotIsWaitedOut() {
        server.addSongs(2, seconds = 10)
        server.plan = { song, attempt -> if (song == 0 && attempt == 1) FakeNavidrome.Reply.StallAfter(60_000, 3_000) else FakeNavidrome.Reply.Whole }
        val s = startPlaying()
        drive(s, 60_000, until = { heardAll(1) }, during = { t ->
            if (t in 1_000 until 1_020) server.goDown()
            if (t in 11_000 until 11_020) server.comeBack()
        })
        assertHeardWhole(0)
        assertHeardWhole(1)
        assertKeptWhole(0)
        s.onDestroy()
    }

    /**
     * Navidrome sends an error message instead of the song (as Subsonic
     * errors come: HTTP 200, JSON).  It's never kept as the song: the song
     * plays once the server sends it.  (It used to be kept, and the song then
     * failed every time, after half a minute of silence.)
     */
    @Test
    fun anErrorMessageIsNeverKeptAsTheSong() {
        server.addSongs(3, seconds = 10)
        server.plan = { song, attempt -> if (song == 1 && attempt == 1) FakeNavidrome.Reply.SubsonicError(0, "Error transcoding") else FakeNavidrome.Reply.Whole }
        val s = startPlaying()
        drive(s, 60_000, until = { heardAll(2) })
        assertHeardWhole(1)
        assertKeptIsTheSong(1)
        s.onDestroy()
    }

    /** A song the server doesn't have (a queue saved before the library changed) is skipped straight away. */
    @Test
    fun aSongTheServerDoesntHaveIsSkippedStraightAway() {
        server.addSongs(3, seconds = 10)
        server.plan = { song, _ -> if (song == 1) FakeNavidrome.Reply.SubsonicError(70, "Song not found") else FakeNavidrome.Reply.Whole }
        val s = startPlaying()
        val songs = drive(s, 60_000, until = { heardAll(2) })
        val ids = server.songs.keys.map { "sub:$it" }
        // Song 0 ends at 10 s; song 2 follows it straight away, not after
        // half a minute of trying song 1.
        val reached2 = songs.first { it.second == ids[2] }.first
        assertTrue("song 2 at $reached2 ms", reached2 < 13_000)
        assertHeardWhole(0)
        assertHeardWhole(2)
        assertTrue("not asked for again and again: ${streamRequests(1).size}", streamRequests(1).size <= 2)
        assertEquals("nothing kept for it", 0L, MediaCache.cachedBytesFromStart(app, ids[1]))
        s.onDestroy()
    }

    /**
     * The same, when the error comes for a later song (loaded ahead) while
     * one plays: that one plays on, and the missing song leaves the queue.
     */
    @Test
    fun aLaterSongTheServerDoesntHaveLeavesTheQueue() {
        server.addSongs(3, seconds = 10)
        val s = startPlaying()
        drive(s, 1_000)
        val ids = server.songs.keys.map { "sub:$it" }
        val error = androidx.media3.exoplayer.ExoPlaybackException.createForSource(
            com.saicmotor.media.service.SongRefused(server.songs.keys.elementAt(2), 70, "error 70: Song not found"),
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        MediaService::class.java.getDeclaredMethod("recoverFromError", androidx.media3.common.PlaybackException::class.java)
            .apply { isAccessible = true }.invoke(s, error)
        val p = s.player()
        assertEquals(listOf(ids[0], ids[1]), (0 until p.mediaItemCount).map { p.getMediaItemAt(it).mediaId })
        assertEquals("song 0 plays on", ids[0], p.currentMediaItem?.mediaId)
        s.onDestroy()
    }

    /**
     * The server refuses the login (the password was changed on it): the car
     * says so and stays on the song (not skipping through the queue) and
     * plays it once the new password is put in Settings.
     */
    @Test
    fun aRefusedLoginIsShownAndPlaysOnceFixed() {
        server.addSongs(2, seconds = 10)
        server.password = "changed"
        val s = startPlaying()
        val first = "sub:" + server.songs.keys.first()
        val songs = drive(s, 20_000)
        assertEquals("stays on the song", listOf(first), songs.mapNotNull { it.second }.distinct())
        assertTrue("nothing plays", heard.isEmpty())
        val session = MediaService::class.java.getDeclaredField("session").apply { isAccessible = true }
            .get(s) as android.support.v4.media.session.MediaSessionCompat
        assertEquals(app.getString(com.saicmotor.media.R.string.error_auth_title),
            session.controller.playbackState.errorMessage?.toString())
        // Fixed in Settings (as the settings screen saves it).
        SubsonicSettings.save(app, SubsonicSettings.Config(server.url, "me", "changed"))
        com.saicmotor.media.subsonic.SubsonicClient.invalidateCache()
        drive(s, 30_000, until = { heardAll(0) })
        assertHeardWhole(0)
        s.onDestroy()
    }

    /** Navidrome at its limit of transcodes ("429, try again in 5 s"): the song waits, then plays; nothing's skipped. */
    @Test
    fun aBusyServerIsWaitedFor() {
        server.addSongs(2, seconds = 10)
        server.plan = { song, attempt -> if (song == 0 && attempt <= 2) FakeNavidrome.Reply.Busy else FakeNavidrome.Reply.Whole }
        val s = startPlaying()
        drive(s, 60_000, until = { heardAll(1) })
        assertHeardWhole(0)
        assertHeardWhole(1)
        assertEquals(3, streamRequests(0).size)
        s.onDestroy()
    }

    /** No server when the car starts: the song starts as soon as it's back. */
    @Test
    fun startsAsSoonAsTheServerIsBack() {
        server.addSongs(1, seconds = 10)
        server.goDown()
        val s = startPlaying()
        val start = SystemClock.elapsedRealtime()
        drive(s, 30_000, until = { heard.isNotEmpty() }, during = { t -> if (t in 8_000 until 8_020) server.comeBack() })
        val startedAt = SystemClock.elapsedRealtime() - start
        assertTrue("started ${startedAt - 8_000} ms after the server was back", startedAt in 8_000..11_000)
        drive(s, 30_000, until = { heardAll(0) })
        assertHeardWhole(0)
        s.onDestroy()
    }

    /**
     * The car's switched off part-way through a song that streamed (not
     * downloaded ahead), and starts again with no signal: the song carries on
     * from the song cache.
     */
    @Test
    fun theSongPlayingIsKeptForWhenTheCarStartsAgain() {
        server.addSongs(2, seconds = 30)
        val first = startPlaying()
        drive(first, 3_000)
        first.player().pause()
        drive(first, 500)
        val at = ResumeStore(app).load()!!.positionMs   // where the app noted it was
        assertTrue("part-way through song 0 ($at ms)", at > 1_000)
        first.onDestroy()
        freshCache()
        server.goDown()
        heard.clear()
        val s = startService()
        drive(s, 20_000, until = { heardAll(0) })
        val song0 = heard.filter { it.first == 0 }.map { it.second }
        assertTrue("played without the server", song0.isNotEmpty())
        assertTrue("from where it was (${at} ms), not the start: packet ${song0.first()}", song0.first() * OggOpus.PACKET_MS >= at - 1_000)
        assertEquals("to the end", packets(0) - 1, song0.last())
        s.onDestroy()
    }

    /**
     * Switched off while the song was still downloading (a weak signal), and
     * started again with no signal: what there is of it plays straight away,
     * from its beginning.  (Carrying on part-way takes all of the song on
     * disk: a place in one that's part there is found by reading it from
     * the top, and if it weren't there yet the music would wait in silence
     * for the song to come down that far.)
     */
    @Test
    fun aSongPartlyDownloadedStartsFromItsBeginningWhenTheCarStartsAgain() {
        server.addSongs(2, seconds = 300)
        server.bytesPerSecond = 1_000_000
        val id = server.songs.keys.first()
        val first = startPlaying()
        drive(first, 10_000, until = { heard.size >= 500 })
        first.player().pause()
        drive(first, 500)
        val at = ResumeStore(app).load()!!.positionMs
        assertTrue("part-way through song 0 ($at ms)", at > 1_000)
        first.onDestroy()
        freshCache()
        assertTrue("part of it is on disk", MediaCache.cachedBytesFromStart(app, "sub:$id") > 0 && !MediaCache.isCached(app, "sub:$id"))
        freshCache()
        server.goDown()
        heard.clear()
        val s = startService()
        // Up to 60 s on the test's clock (it stops once it's heard): 5 s is
        // half a second of real time, and the release build's runner was once
        // too slow for it; 20 s was once too little in WSL (1.0.25).
        drive(s, 60_000, until = { heard.size >= 100 })
        assertTrue("played without the server", heard.size >= 100)
        assertEquals("from its beginning", 0 to 0, heard.first())
        s.onDestroy()
    }

    // Other sounds, pausing, and what's reported

    private val audio get() = shadowOf(app.getSystemService(android.media.AudioManager::class.java))

    /** What the car tells the app about the speakers (AudioManager.AUDIOFOCUS_…). */
    private fun MediaService.speakers(change: Int) =
        (MediaService::class.java.getDeclaredField("mediaFocusListener").apply { isAccessible = true }.get(this)
            as android.media.AudioManager.OnAudioFocusChangeListener).onAudioFocusChange(change)

    /** The play / pause button of the widgets and the notification. */
    private fun MediaService.playPauseButton() {
        onStartCommand(Intent(app, MediaService::class.java).setAction(MediaService.ACTION_PLAY_PAUSE), 0, 2)
    }

    /** One song, still loading: its first part has come, then the connection stalls for a moment. */
    private fun startLoading(): MediaService {
        server.addSongs(1, seconds = 30)
        server.plan = { _, attempt -> if (attempt == 1) FakeNavidrome.Reply.StallAfter(20_000, 2_000) else FakeNavidrome.Reply.Whole }
        val s = startPlaying()
        drive(s, 20_000, until = { (streamRequests(0).firstOrNull()?.sent?.get() ?: 0) >= 20_000 })
        drive(s, 500)
        assertTrue("still loading", s.player().playWhenReady && !s.player().isPlaying)
        return s
    }

    /**
     * The radio (or YouTube) takes the speakers while a song is still
     * loading: the music stays off.  (It wasn't "playing" yet, so it wasn't
     * paused: it started once it had loaded, and took the speakers back.)
     */
    @Test
    fun aSongStillLoadingStaysOffWhenTheRadioTakesOver() {
        val s = startLoading()
        val asked = audio.lastAudioFocusRequest
        s.speakers(android.media.AudioManager.AUDIOFOCUS_LOSS)
        drive(s, 40_000, until = { heardAll(0) })
        assertTrue("paused", !s.player().playWhenReady)
        assertTrue("not played over the radio", !heardAll(0))
        assertTrue("the speakers weren't taken back", audio.lastAudioFocusRequest === asked)
        s.onDestroy()
    }

    /** A call (or a navigation prompt) while a song is still loading: it waits for the call to end. */
    @Test
    fun aSongStillLoadingWaitsForACallToEnd() {
        val s = startLoading()
        s.speakers(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        drive(s, 40_000, until = { heardAll(0) })
        assertTrue("held during the call", !s.player().playWhenReady && !heardAll(0))
        s.speakers(android.media.AudioManager.AUDIOFOCUS_GAIN)
        drive(s, 40_000, until = { heardAll(0) })
        assertHeardWhole(0)
        s.onDestroy()
    }

    /**
     * Play pressed during a call: the car is asked for the speakers again,
     * and says no, so the music stays off until the call ends.  (It wasn't
     * asked: the music played over the call.)
     */
    @Test
    fun playPressedDuringACallWaitsForTheCallToEnd() {
        server.addSongs(1, seconds = 30)
        val s = startPlaying()
        drive(s, 20_000, until = { s.player().isPlaying })
        s.speakers(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        drive(s, 500)
        assertTrue("paused for the call", !s.player().playWhenReady)
        val asked = audio.lastAudioFocusRequest
        audio.setNextFocusRequestResponse(android.media.AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        s.playPauseButton()
        drive(s, 500)
        assertTrue("asked for the speakers again", audio.lastAudioFocusRequest !== asked)
        assertTrue("refused: still paused", !s.player().playWhenReady)
        audio.setNextFocusRequestResponse(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        s.speakers(android.media.AudioManager.AUDIOFOCUS_GAIN)
        drive(s, 500)
        assertTrue("carries on after the call", s.player().playWhenReady)
        s.onDestroy()
    }

    /** Playing, then interrupted by a prompt that hands the speakers back while [sounding]. */
    private fun promptStillSounding(): MediaService {
        server.addSongs(1, seconds = 60)
        val s = startPlaying()
        drive(s, 20_000, until = { s.player().isPlaying })
        s.speakers(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        sounding(true)
        drive(s, 500)
        s.speakers(android.media.AudioManager.AUDIOFOCUS_GAIN)
        drive(s, 1_000)
        assertTrue("not over its last words", !s.player().playWhenReady)
        return s
    }

    /** Something other than the music can be heard. */
    private fun sounding(on: Boolean) = audio.setIsMusicActive(on)

    /**
     * The phone's assistant gives the speakers back before its last words
     * are out: the music carries on after them.  (It was looked at once, as
     * the speakers came back, and stayed paused for good.)
     */
    @Test
    fun theMusicCarriesOnAfterAPromptsLastWords() {
        val s = promptStillSounding()
        sounding(false)
        drive(s, 500)
        assertTrue("carries on", s.player().playWhenReady)
        s.onDestroy()
    }

    /** Something that plays on after a prompt was started meanwhile: the music leaves it be, also once it ends. */
    @Test
    fun somethingStartedDuringAPromptIsLeftBe() {
        val s = promptStillSounding()
        drive(s, 12_000)
        assertTrue("not over it", !s.player().playWhenReady)
        sounding(false)
        drive(s, 1_000)
        assertTrue("nor long after", !s.player().playWhenReady)
        s.playPauseButton()
        assertTrue("plays when asked", s.player().playWhenReady)
        s.onDestroy()
    }

    /** Paused, or the speakers taken for good, during a prompt's last words: the music stays off. */
    @Test
    fun pausedDuringAPromptsLastWordsStaysPaused() {
        val s = promptStillSounding()
        s.controls().onPause()
        sounding(false)
        drive(s, 1_000)
        assertTrue("paused stays paused", !s.player().playWhenReady)
        s.playPauseButton()
        s.speakers(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        sounding(true)
        s.speakers(android.media.AudioManager.AUDIOFOCUS_GAIN)
        drive(s, 500)
        s.speakers(android.media.AudioManager.AUDIOFOCUS_LOSS)
        sounding(false)
        drive(s, 1_000)
        assertTrue("and off for the radio", !s.player().playWhenReady)
        s.onDestroy()
    }

    /** The play / pause button while a song is still loading pauses it (it did nothing: the song wasn't "playing" yet). */
    @Test
    fun thePauseButtonPausesASongStillLoading() {
        val s = startLoading()
        s.playPauseButton()
        drive(s, 500)
        assertTrue("paused", !s.player().playWhenReady)
        drive(s, 30_000, until = { heardAll(0) })
        assertTrue("stays paused once it's loaded", !heardAll(0))
        s.playPauseButton()
        drive(s, 40_000, until = { heardAll(0) })
        assertHeardWhole(0)
        s.onDestroy()
    }

    /**
     * Paused by the driver, then the song can't be loaded: trying again
     * leaves it paused.  (Trying again also pressed play, so the music
     * started by itself once the server was fine.)
     */
    @Test
    fun pausedMusicStaysPausedWhenTheSongFailsToLoad() {
        server.addSongs(1, seconds = 60)
        var broken = true
        server.plan = { _, attempt -> when {
            attempt == 1 -> FakeNavidrome.Reply.CutAfter(150_000)
            broken       -> FakeNavidrome.Reply.Status(404)
            else         -> FakeNavidrome.Reply.Whole } }
        val s = startPlaying()
        drive(s, 20_000, until = { s.player().isPlaying })
        s.playPauseButton()
        drive(s, 300)
        assertTrue("paused", !s.player().playWhenReady)
        drive(s, 25_000, until = { s.player().playerError != null })
        broken = false
        drive(s, 40_000, until = { s.player().playWhenReady })
        assertTrue("still paused, with the server fine again", !s.player().playWhenReady)
        s.playPauseButton()
        drive(s, 60_000, until = { heardAll(0) })
        assertTrue("plays when asked", heardAll(0))
        s.onDestroy()
    }

    /**
     * The next songs can't be fetched for a while (a dead spot) as the one
     * playing carries on from what's in hand: they're tried until they come.
     * (Each was given up on after five tries, until the app restarted: the
     * songs straight after a dead spot were never downloaded ahead.)
     */
    @Test
    fun theNextSongsAreDownloadedOnceADeadSpotEnds() {
        server.addSongs(1, seconds = 1_800)   // long: the player doesn't get to the next one itself meanwhile
        server.addSongs(2, seconds = 20)
        var blocked = true
        server.plan = { song, _ -> if (song >= 1 && blocked) FakeNavidrome.Reply.CutAfter(0) else FakeNavidrome.Reply.Whole }
        val s = startPlaying()
        drive(s, 120_000, until = { streamRequests(1).size >= 8 })
        assertTrue("tried more than five times: ${streamRequests(1).size}", streamRequests(1).size >= 8)
        blocked = false
        fun kept(song: Int) = MediaCache.isCached(app, "sub:" + server.songs.keys.elementAt(song))
        drive(s, 40_000, until = { kept(1) && kept(2) })
        assertEquals("still on the long song", 0, s.player().currentMediaItemIndex)
        assertKeptWhole(1)
        assertKeptWhole(2)
        s.onDestroy()
    }

    /**
     * The car starts again three quarters through a song: the play isn't
     * reported to Navidrome a second time.  (It was, at every start past
     * half-way: one listen counted twice.)
     */
    @Test
    fun aPlayIsntReportedAgainWhenTheCarStartsPartWayThrough() {
        server.addSongs(1, seconds = 900)
        val first = startPlaying()
        drive(first, 200_000, until = { heardAll(0) })
        first.onDestroy()
        freshCache(); heard.clear()
        val item = server.songs.values.first().let {
            ResumeStore.SavedItem("sub:${it.id}", it.title, "Artist", "Album", null, "al1", "ar1", it.seconds * 1_000L)
        }
        ResumeStore(app).saveItem(item, 700_000L)
        val reported = server.scrobbles(true).size
        val s = startService()
        var playingAtATick = false
        drive(s, 14_000, during = { t -> if (t in 5_000..11_000 && s.player().isPlaying) playingAtATick = true })
        assertTrue("carried on part-way: ${heard.firstOrNull()}", (heard.firstOrNull()?.second ?: 0) >= 34_000)
        assertTrue("was playing when plays are looked at", playingAtATick)
        assertEquals("not reported again", reported, server.scrobbles(true).size)
        s.onDestroy()
    }

    /**
     * A song chosen and left in its first minutes, long enough that it used
     * to be only part downloaded by then: it's all on disk, so it carries on
     * from where it was when the car starts again (with no signal, here).
     * (Only part there, it can't be picked up part-way: it started over.)
     */
    /**
     * A song that began as a stream (it wasn't downloaded when it came up)
     * can be skipped through, forwards and back.  The player only learns
     * its way around a song as it starts loading it, and a stream has no
     * length to find a place by, so skipping was refused (it would have
     * started the song over); now any place in it is found by reading it
     * again from the top, from disk.  (In the car: skipping on past the
     * songs downloaded ahead, then holding the skip key.)
     */
    @Test
    fun aSongThatBeganAsAStreamCanBeSkippedThrough() {
        server.addSongs(2, seconds = 300)
        val id = server.songs.keys.first()
        val s = startPlaying()
        val p = s.player()
        drive(s, 60_000, until = { heard.size >= 100 && MediaCache.isCached(app, "sub:$id") })
        assertTrue("downloaded", MediaCache.isCached(app, "sub:$id"))
        heard.clear()
        assertTrue("skipped ahead", s.seekBy(120_000L))
        // Held: on it goes, 5 s at a time.
        assertTrue(s.seekBy(5_000L))
        assertTrue(s.seekBy(5_000L))
        drive(s, 60_000, until = { heard.count { it.first == 0 } >= 100 })
        var song0 = heard.filter { it.first == 0 }.map { it.second }
        assertTrue("played on", song0.size >= 100)
        assertTrue("from two minutes further on, not from the start: packet ${song0.min()}",
            song0.min() * OggOpus.PACKET_MS >= 120_000 && song0.last() * OggOpus.PACKET_MS >= 130_000)
        // (What it was given between the three skips is in there too.)
        assertTrue("in order from there", song0.zipWithNext().count { (a, b) -> b != a + 1 } <= 2)
        // And back again.
        val was = song0.last() * OggOpus.PACKET_MS
        heard.clear()
        assertTrue("skipped back", s.seekBy(-60_000L))
        drive(s, 60_000, until = { heard.count { it.first == 0 } >= 100 })
        song0 = heard.filter { it.first == 0 }.map { it.second }
        assertTrue("played on", song0.size >= 100)
        assertTrue("from a minute back (it was at $was ms), not from the start: packet ${song0.first()}",
            song0.first() * OggOpus.PACKET_MS in was - 70_000..was - 50_000)
        assertInOrder(song0)
        assertTrue(p.playWhenReady)
        assertEquals("nothing fetched again", 1, server.streamRequests(id).size)
        assertEquals("the same song, the same queue", "sub:$id", p.currentMediaItem?.mediaId)
        assertEquals(2, p.mediaItemCount)
        s.onDestroy()
    }

    /**
     * A song that's still downloading (a weak signal: the car in the garage
     * on mobile data, a song taking over a minute to come) can be skipped
     * through as far as it's come in.  Holding the skip key goes that far
     * and stops there; it used to be refused until the whole song was down.
     */
    @Test
    fun aSongStillDownloadingIsSkippedThroughAsFarAsItsCome() {
        server.addSongs(2, seconds = 300)
        server.bytesPerSecond = 1_000_000
        val id = server.songs.keys.first()
        val s = startPlaying()
        val p = s.player()
        // Paused, so the download gets ahead of the music (here the music
        // plays as fast as it comes).
        drive(s, 10_000, until = { heard.size >= 100 })
        p.pause()
        drive(s, 60_000, until = { p.bufferedPosition - p.currentPosition >= 60_000 })
        assertTrue("still downloading", !MediaCache.isCached(app, "sub:$id"))
        var was = p.currentPosition
        heard.clear()
        assertTrue("skipped ahead", s.seekBy(20_000L))
        drive(s, 500)
        assertTrue("20 s on from $was ms: ${p.currentPosition}", p.currentPosition in was + 19_000..was + 21_000)
        assertTrue("and that's what plays next: packet ${heard.firstOrNull()?.second}",
            heard.isNotEmpty() && heard.first().second * OggOpus.PACKET_MS in was + 19_000..was + 21_000)
        assertEquals("without asking the server again", 1, server.streamRequests(id).size)

        // Further than it's come in: as far as it has, and the held key stops.
        val come = p.bufferedPosition
        assertTrue("no further than it's downloaded", !s.seekBy(200_000L))
        drive(s, 500)
        assertTrue("as far as it had come ($come ms): ${p.currentPosition}", p.currentPosition in come - 5_000..come)

        // Back, the key held (one step straight after another): read again
        // from the top, from disk.
        was = p.currentPosition
        heard.clear()
        assertTrue("skipped back", s.seekBy(-20_000L))
        assertTrue(s.seekBy(-5_000L))
        assertTrue(s.seekBy(-5_000L))
        p.play()
        drive(s, 10_000, until = { heard.size >= 100 })
        assertTrue("30 s back from $was ms, not from the start: packet ${heard.first().second}",
            heard.first().second * OggOpus.PACKET_MS in was - 31_000..was - 29_000)
        assertInOrder(heard.map { it.second })

        // The rest still comes, and all of it is kept: in the one reply
        // from the server: skipping back didn't drop the download (the
        // reply is held open while the player reads again from the top).
        drive(s, 120_000, until = { MediaCache.isCached(app, "sub:$id") })
        println("requests: ${server.streamRequests(id).map { "${it.range} ${it.sent.get()}" }}")
        assertKeptWhole(0)
        assertEquals("asked for once", 1, server.streamRequests(id).size)
        assertTrue(p.playWhenReady)
        assertEquals("the same song", "sub:$id", p.currentMediaItem?.mediaId)
        s.onDestroy()
    }

    /**
     * The reply is only held open for the song that's playing to come back
     * to: one left for the next song, or still coming when the app stops,
     * is hung up on at once (held, it would go on coming for nothing).
     */
    @Test
    fun aSongLeftWhileItsStillComingIsHungUpOnAtOnce() {
        server.addSongs(3, seconds = 300)
        server.bytesPerSecond = 300_000
        val ids = server.songs.keys.toList()
        val s = startPlaying()
        val p = s.player()
        drive(s, 10_000, until = { heard.size >= 100 })
        p.pause()
        fun hungUpSoon(id: String): Boolean {
            val until = System.currentTimeMillis() + 1_500      // well inside the time a reply is held
            while (System.currentTimeMillis() < until && server.streamRequests(id).none { it.hungUp }) drive(s, 100)
            return server.streamRequests(id).any { it.hungUp }
        }
        assertTrue("still coming", !MediaCache.isCached(app, "sub:${ids[0]}"))
        p.seekToNextMediaItem()
        assertTrue("the song left is hung up on", hungUpSoon(ids[0]))

        // The song that's now playing: skipped back in (its reply is held)…
        drive(s, 20_000, until = { p.bufferedPosition >= 30_000 })
        assertTrue(s.seekBy(10_000L))
        assertTrue(s.seekBy(-5_000L))
        assertTrue("still coming", !MediaCache.isCached(app, "sub:${ids[1]}"))
        // …and the app stops.
        s.onDestroy()
        val until = System.currentTimeMillis() + 1_500
        while (System.currentTimeMillis() < until && server.streamRequests(ids[1]).none { it.hungUp }) Thread.sleep(20)
        assertTrue("nothing's left open when the app stops", server.streamRequests(ids[1]).all { it.hungUp })
    }

    /**
     * Holding a skip key in a song doesn't ask the server for the next song
     * at every step.  The player gets the next song ready ahead of its turn
     * and starts that over at each skip within the one playing: a request
     * each time, hung up on half a second later: in the car, on mobile
     * data, they queued up behind each other and the next song took 13 s to
     * start.  It's asked for once the skipping has stopped.
     */
    @Test
    fun holdingASkipKeyDoesntAskForTheNextSongAtEveryStep() {
        server.addSongs(1, seconds = 30)
        server.addSongs(2, seconds = 300)
        server.bytesPerSecond = 200_000                       // the next song takes a while to come
        val ids = server.songs.keys.toList()
        val s = startPlaying()
        val p = s.player()
        drive(s, 10_000, until = { heard.size >= 50 })
        // Paused: nothing is downloaded ahead, so it's the player that gets the next song ready.
        p.pause()
        drive(s, 60_000, until = { MediaCache.isCached(app, "sub:${ids[0]}") && server.streamRequests(ids[1]).isNotEmpty() })
        assertEquals("the next song is being got ready", 1, server.streamRequests(ids[1]).size)
        repeat(6) {
            assertTrue(s.seekBy(2_000L))
            drive(s, 500)                                     // (well under half a second of real time)
        }
        assertEquals("not asked for again while the key's held", 1, server.streamRequests(ids[1]).size)
        val until = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < until && server.streamRequests(ids[1]).size < 2) drive(s, 100)
        drive(s, 2_000)
        assertEquals("asked for once more, when the skipping stopped", 2, server.streamRequests(ids[1]).size)
        p.play()
        p.seekToNextMediaItem()
        heard.clear()
        drive(s, 20_000, until = { heard.count { it.first == 1 } >= 100 })
        assertTrue("and it plays when its turn comes", heard.count { it.first == 1 } >= 100)
        s.onDestroy()
    }

    /**
     * A song that hasn't begun to arrive isn't skipped ahead in: the player
     * would take the place asked for as where to start, and wait in silence
     * for the song to come down that far.  It plays from its beginning.
     */
    @Test
    fun aSongThatHasntLoadedYetIsntSkippedAheadIn() {
        server.addSongs(2, seconds = 300)
        server.plan = { song, attempt -> if (song == 0 && attempt == 1) FakeNavidrome.Reply.StallAfter(0, 2_000) else FakeNavidrome.Reply.Whole }
        val s = startPlaying()
        val p = s.player()
        drive(s, 200)
        assertTrue("nothing of it has come yet", heard.isEmpty())
        assertTrue("skipping ahead is refused", !s.seekBy(5_000L))
        assertTrue(!s.seekBy(5_000L))
        assertEquals(0L, p.currentPosition)
        drive(s, 60_000, until = { heard.size >= 100 })
        assertTrue("it plays", heard.size >= 100)
        assertEquals("from its beginning", 0 to 0, heard.first())
        s.onDestroy()
    }

    private fun MediaService.seekBy(ms: Long): Boolean =
        MediaService::class.java.getDeclaredMethod("seekBy", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(this, ms) as Boolean

    /** Packets as the decoder got them: each the one after the last, none twice and none missed. */
    private fun assertInOrder(packets: List<Int>) {
        val wrong = packets.zipWithNext().firstOrNull { (a, b) -> b != a + 1 }
        assertTrue("in order, nothing missed or twice: $wrong", wrong == null)
    }

    @Test
    fun aLongSongLeftEarlyCarriesOnWhereItWas() {
        server.addSongs(1, seconds = 400)
        val first = startPlaying()
        drive(first, 60_000, until = { heard.size >= 400 })
        first.player().pause()
        drive(first, 3_000)
        val at = ResumeStore(app).load()!!.positionMs
        first.onDestroy()
        freshCache()
        assertTrue("all of it is on disk", MediaCache.isCached(app, "sub:" + server.songs.keys.first()))
        freshCache()
        server.goDown()
        heard.clear()
        val s = startService()
        drive(s, 120_000, until = { heardAll(0) })
        val song0 = heard.filter { it.first == 0 }.map { it.second }
        assertTrue("played", song0.isNotEmpty())
        assertTrue("from where it was ($at ms), not the start: packet ${song0.first()}",
            at > 2_000 && song0.first() * OggOpus.PACKET_MS >= at - 1_000)
        assertEquals("to the end", packets(0) - 1, song0.last())
        s.onDestroy()
    }

    /**
     * The server ends a song early without an error (a transcode that died):
     * the next time it comes up, the look-ahead asks for the rest first, and
     * the whole song plays.  (What came was kept as the whole song, which
     * then stopped short every time.)
     */
    @Test
    fun aSongTheServerCutShortIsWholeNextTime() {
        server.addSongs(3, seconds = 20)
        server.plan = { song, attempt -> if (song == 1 && attempt == 1) FakeNavidrome.Reply.EndAfter(100_000) else FakeNavidrome.Reply.Whole }
        val first = startPlaying()
        drive(first, 60_000, until = { heardAll(2) })
        assertTrue("cut short the first time", !heardAll(1))
        first.onDestroy()
        freshCache(); heard.clear()
        val s = startPlaying()
        drive(s, 60_000, until = { heardAll(2) })
        assertHeardWhole(1)
        assertKeptWhole(1)
        assertEquals("only the rest was asked for", "bytes=100000-", streamRequests(1).last().range)
        s.onDestroy()
    }

    /**
     * Navidrome lists a song as longer than it is (the length is from its
     * tags, which can be wrong): the server's asked once whether there's more
     * (and isn't again) and with no signal the music plays through the song
     * and on.  (Taken for a song the server had cut short, it was fetched
     * again from the server at every play, and with no signal the music
     * stopped for good at the song's end.)
     */
    @Test
    fun aSongListedAsLongerThanItIsIsAskedAboutOnce() {
        server.addSongs(1, seconds = 20)
        server.addSongs(1, seconds = 20, listedSeconds = 45)
        server.addSongs(1, seconds = 20)
        fun run() {
            freshCache(); heard.clear()
            val s = startPlaying()
            drive(s, 60_000, until = { heardAll(2) })
            assertTrue("played through: ${heard.groupBy { it.first }.mapValues { it.value.size }}", heardAll(0) && heardAll(1) && heardAll(2))
            s.onDestroy()
        }
        // Found short of its listed length, and the server's asked about the
        // rest (once it's been read ahead, or the next time it comes up).
        run()
        run()
        val asked = streamRequests(1).map { it.range }
        assertEquals("fetched, then asked about once: $asked", 2, asked.size)
        assertTrue("for the rest: $asked", asked.last()?.startsWith("bytes=") == true)
        assertKeptWhole(1)
        run()
        assertEquals("not asked again", 2, streamRequests(1).size)
        server.goDown()
        run()                                   // no signal: through it and on
    }

    /**
     * No server for a long time (a long drive with no coverage, the songs
     * in hand all played): the music comes back when the server does.  (After
     * a quarter of an hour of errors it gave up for good.)
     */
    @Test
    fun aLongOutageIsWaitedOutHoweverLong() {
        server.addSongs(1, seconds = 20)
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        val online = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        shadowOf(online).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, online)   // a signal, but no server
        server.goDown()
        val s = startPlaying()
        val errors = ArrayList<Long>()
        s.player().addListener(object : Player.Listener {
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) { errors += SystemClock.elapsedRealtime() }
        })
        // The car's clock in big steps: an hour and more of trying.
        fun wait(minutes: Int, until: () -> Boolean) {
            val end = SystemClock.elapsedRealtime() + minutes * 60_000L
            while (SystemClock.elapsedRealtime() < end && !until()) { looper.idleFor(Duration.ofMillis(500)); Thread.sleep(2) }
        }
        wait(180) { errors.size >= 3 && errors.last() - errors.first() > 16 * 60_000L }
        assertTrue("errors over more than a quarter of an hour: ${errors.map { (it - errors.first()) / 60_000 }} min",
            errors.size >= 3 && errors.last() - errors.first() > 16 * 60_000L)
        wait(1) { false }
        server.comeBack()
        wait(30) { heardAll(0) }
        assertHeardWhole(0)
        s.onDestroy()
    }

    /** …but a song that comes up in the ordinary way is still to be reported, from its start. */
    @Test
    fun aSongThatComesUpIsStillToBeReported() {
        server.addSongs(2, seconds = 20)
        val s = startPlaying()
        val reported = MediaService::class.java.getDeclaredField("playReported").apply { isAccessible = true }
        val atEachSong = ArrayList<String>()
        s.player().addListener(object : Player.Listener {
            override fun onMediaItemTransition(item: androidx.media3.common.MediaItem?, reason: Int) {
                atEachSong += "song ${s.player().currentMediaItemIndex}: reported=${reported.getBoolean(s)}"
            }
        })
        drive(s, 60_000, until = { heardAll(1) })
        assertEquals("song 1: reported=false", atEachSong.last())
        s.onDestroy()
    }

    /**
     * Two choices of music, the first still being fetched when the second
     * is made: the second plays.  (The first, arriving later, replaced it.)
     */
    @Test
    fun theLatestChoiceOfMusicWins() {
        server.addSongs(4, seconds = 30)
        val ids = server.songs.keys.toList()
        val s = Robolectric.buildService(MediaService::class.java).create().get()
        looper.idle()
        val answer = java.util.concurrent.CountDownLatch(1)
        val first = java.util.concurrent.atomic.AtomicBoolean(true)
        server.beforeAlbum = { if (first.getAndSet(false)) answer.await(10, java.util.concurrent.TimeUnit.SECONDS) }
        val playAll = MediaService::class.java.getDeclaredMethod("handleCustomAction", String::class.java, android.os.Bundle::class.java)
            .apply { isAccessible = true }
        fun choose(song: Int) = playAll.invoke(s, MediaService.ACTION_PLAY_ALL, android.os.Bundle().apply {
            putString(MediaService.EXTRA_PARENT_ID, MediaService.albumNodeId("al1"))
            putString(MediaService.EXTRA_START_ID, "sub:${ids[song]}")
            putBoolean(MediaService.EXTRA_SHUFFLE, false)
        })
        choose(0)                                  // slow to come
        drive(s, 500)
        choose(2)
        drive(s, 5_000, until = { s.player().currentMediaItem?.mediaId == "sub:${ids[2]}" })
        assertEquals("sub:${ids[2]}", s.player().currentMediaItem?.mediaId)
        answer.countDown()                         // the first choice's songs arrive
        drive(s, 2_000)
        assertEquals("the latest choice", "sub:${ids[2]}", s.player().currentMediaItem?.mediaId)
        s.onDestroy()
    }

    // Skipping, choosing and starting again after things went wrong

    private fun MediaService.press(action: String) {
        onStartCommand(Intent(app, MediaService::class.java).setAction(action), 0, 3)
    }

    /** What the screens' and the car's controls call. */
    private fun MediaService.controls() =
        Class.forName("com.saicmotor.media.service.MediaService\$SessionCallback")
            .getDeclaredConstructor(MediaService::class.java).apply { isAccessible = true }
            .newInstance(this) as android.support.v4.media.session.MediaSessionCompat.Callback

    /** A song tapped in Up next. */
    private fun MediaService.tapUpNext(index: Int) = controls().onSkipToQueueItem(index.toLong())

    private fun MediaService.call(name: String): Any? =
        MediaService::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(this)

    private val MediaService.current get() = player().currentMediaItem?.mediaId?.removePrefix("sub:")

    /** The songs saved as a library shuffle, played from the first. */
    private fun startLibraryShuffle(): MediaService {
        val queue = server.songs.values.map {
            ResumeStore.SavedItem("sub:${it.id}", it.title, "Artist", "Album", null, "al1", "ar1", it.listedSeconds * 1_000L)
        }
        ResumeStore(app).run {
            saveQueue(MediaService.ONLINE_ROOT, ResumeStore.QueueKind.LIBRARY, null)
            saveItem(queue.first(), 0L)
            saveSnapshot(queue)
        }
        return startService()
    }

    /** The album chosen, from [song] (its songs come from the server). */
    private fun MediaService.chooseAlbumFrom(song: Int) {
        MediaService::class.java.getDeclaredMethod("handleCustomAction", String::class.java, android.os.Bundle::class.java)
            .apply { isAccessible = true }
            .invoke(this, MediaService.ACTION_PLAY_ALL, android.os.Bundle().apply {
                putString(MediaService.EXTRA_PARENT_ID, MediaService.albumNodeId("al1"))
                putString(MediaService.EXTRA_START_ID, "sub:" + server.songs.keys.elementAt(song))
                putBoolean(MediaService.EXTRA_SHUFFLE, false)
            })
    }

    /**
     * A song that won't play is tried a few more times, further and further
     * apart: skipping past it plays the next one at once.  (The player had
     * stopped with the error, and a skip only moved it to the other song,
     * silent until the next of those tries.)
     */
    @Test
    fun skippingPastASongThatWontPlayDoesntWait() {
        server.addSongs(2, seconds = 10)
        server.plan = { song, _ -> if (song == 0) FakeNavidrome.Reply.Status(404) else FakeNavidrome.Reply.Whole }
        val s = startPlaying()
        drive(s, 20_000, until = { s.player().playerError != null })
        drive(s, 4_000)                                        // tried again after 3 s: the next is 6 s later
        assertTrue("song 0 won't play", s.player().playerError != null && heard.isEmpty())
        s.press(MediaService.ACTION_NEXT)
        drive(s, 2_000, until = { heard.isNotEmpty() })
        assertEquals("the next song, at once", 1 to 0, heard.firstOrNull())
        s.onDestroy()
    }

    /**
     * No signal for a quarter of an hour, on a song that isn't on disk:
     * skipping to one that is plays it.  (Silence, until the signal was back.)
     */
    @Test
    fun skippingToASongOnDiskPlaysItWithNoSignal() {
        server.addSongs(2, seconds = 10)
        val id = server.songs.keys.elementAt(1)
        MediaCache.precache(app, "sub:$id",
            Uri.parse(com.saicmotor.media.subsonic.SubsonicClient.streamUrl(SubsonicSettings.load(app), id))) { }
        server.goDown()
        val s = startPlaying()
        val end = SystemClock.elapsedRealtime() + 60 * 60_000L
        while (SystemClock.elapsedRealtime() < end && s.player().playerError == null) { looper.idleFor(Duration.ofMillis(500)); Thread.sleep(2) }
        assertTrue("song 0 can't be had", s.player().playerError != null && heard.isEmpty())
        s.press(MediaService.ACTION_NEXT)
        drive(s, 20_000, until = { heardAll(1) })
        assertHeardWhole(1)
        s.onDestroy()
    }

    /**
     * The last song won't play and is given up on: previous goes back to the
     * one before, and plays it.  (Nothing did, until play was pressed.)
     */
    @Test
    fun previousPlaysAfterTheLastSongIsGivenUpOn() {
        server.addSongs(2, seconds = 10)
        server.plan = { song, _ -> if (song == 1) FakeNavidrome.Reply.Status(404) else FakeNavidrome.Reply.Whole }
        val s = startPlaying()
        drive(s, 120_000, until = { heardAll(0) && s.player().playerError != null })
        drive(s, 60_000)
        assertEquals("on the last song", 1, s.player().currentMediaItemIndex)
        assertTrue("given up on", s.player().playerError != null)
        heard.clear()
        s.press(MediaService.ACTION_PREVIOUS)
        drive(s, 20_000, until = { heardAll(0) })
        assertHeardWhole(0)
        s.onDestroy()
    }

    /**
     * The queue had played to its end when the car was switched off: it
     * starts again from the top, as pressing play does.  (It started at the
     * end of the last song, so nothing played.)
     */
    @Test
    fun aQueueThatHadFinishedStartsFromTheTop() {
        server.addSongs(2, seconds = 20)
        val first = startPlaying()
        drive(first, 60_000, until = { heardAll(1) })
        first.onDestroy()
        freshCache()
        heard.clear()
        // As the app leaves it: the last song, at its end.  (The stand-in
        // for the speakers never says it has finished.)
        val last = server.songs.values.last()
        ResumeStore(app).saveItem(
            ResumeStore.SavedItem("sub:${last.id}", last.title, "Artist", "Album", null, "al1", "ar1", 20_000L), 20_000L)
        val s = startService()
        drive(s, 60_000, until = { heardAll(1) })
        assertHeardWhole(0)
        assertHeardWhole(1)
        s.onDestroy()
    }

    /** An album slow to come, then a song tapped in Up next: that song plays on.  (The album replaced it.) */
    @Test
    fun aSongTappedInUpNextIsntReplacedByAnEarlierChoice() {
        server.addSongs(4, seconds = 60)
        val ids = server.songs.keys.toList()
        val s = startPlaying()
        drive(s, 10_000, until = { heard.isNotEmpty() })
        val answer = java.util.concurrent.CountDownLatch(1)
        server.beforeAlbum = { answer.await(20, java.util.concurrent.TimeUnit.SECONDS) }
        s.chooseAlbumFrom(3)
        drive(s, 500)
        s.tapUpNext(2)
        drive(s, 1_000)
        assertEquals("sub:${ids[2]}", s.player().currentMediaItem?.mediaId)
        answer.countDown()
        drive(s, 3_000)
        assertEquals("the latest choice", "sub:${ids[2]}", s.player().currentMediaItem?.mediaId)
        s.onDestroy()
    }

    /** An album slow to come, then pause: it's there when it comes, but paused.  (It started playing by itself.) */
    @Test
    fun pausePressedWhileAChoiceIsComingKeepsItPaused() {
        server.addSongs(4, seconds = 60)
        val ids = server.songs.keys.toList()
        val s = startPlaying()
        drive(s, 10_000, until = { heard.isNotEmpty() })
        val answer = java.util.concurrent.CountDownLatch(1)
        server.beforeAlbum = { answer.await(20, java.util.concurrent.TimeUnit.SECONDS) }
        s.chooseAlbumFrom(3)
        drive(s, 500)
        s.playPauseButton()
        drive(s, 500)
        assertTrue("paused", !s.player().playWhenReady)
        answer.countDown()
        drive(s, 3_000)
        assertEquals("the album's there", "sub:${ids[3]}", s.player().currentMediaItem?.mediaId)
        assertTrue("still paused", !s.player().playWhenReady)
        s.playPauseButton()
        drive(s, 10_000, until = { heard.any { it.first == 3 } })
        assertTrue("plays when asked", heard.any { it.first == 3 })
        s.onDestroy()
    }

    /** The same with the radio taking the speakers: they're not taken back from it when the album comes. */
    @Test
    fun aChoiceStillComingDoesntTakeTheSpeakersBackFromTheRadio() {
        server.addSongs(4, seconds = 60)
        val s = startPlaying()
        drive(s, 10_000, until = { heard.isNotEmpty() })
        val answer = java.util.concurrent.CountDownLatch(1)
        server.beforeAlbum = { answer.await(20, java.util.concurrent.TimeUnit.SECONDS) }
        s.chooseAlbumFrom(3)
        drive(s, 500)
        val asked = audio.lastAudioFocusRequest
        s.speakers(android.media.AudioManager.AUDIOFOCUS_LOSS)
        answer.countDown()
        drive(s, 3_000)
        assertTrue("the radio plays on", !s.player().playWhenReady && audio.lastAudioFocusRequest === asked)
        s.onDestroy()
    }

    /**
     * A long library shuffle drops the songs long since played as it adds
     * more: Up next still marks the song that's playing.  (It marked another,
     * until the song changed.)
     */
    @Test
    fun upNextMarksTheSongPlayingAfterOldOnesAreDropped() {
        server.addSongs(160, seconds = 1, prefix = "old")
        server.addSongs(10, seconds = 60, prefix = "now")
        val queue = server.songs.values.map {
            ResumeStore.SavedItem("sub:${it.id}", it.title, "Artist", "Album", null, "al1", "ar1", it.listedSeconds * 1_000L)
        }
        server.addSongs(5, seconds = 1, prefix = "more")
        val answer = java.util.concurrent.CountDownLatch(1)
        server.beforeRandomSongs = { answer.await(20, java.util.concurrent.TimeUnit.SECONDS) }
        ResumeStore(app).run {
            saveQueue(MediaService.ONLINE_ROOT, ResumeStore.QueueKind.LIBRARY, null)
            saveItem(queue[160], 0L)
            saveSnapshot(queue)
        }
        val s = startService()
        drive(s, 20_000, until = { heard.size >= 50 })
        assertEquals(160, s.player().currentMediaItemIndex)
        answer.countDown()
        drive(s, 10_000, until = { s.player().currentMediaItemIndex != 160 })
        val session = MediaService::class.java.getDeclaredField("session").apply { isAccessible = true }
            .get(s) as android.support.v4.media.session.MediaSessionCompat
        assertEquals("the same song", "sub:now0", s.player().currentMediaItem?.mediaId)
        assertEquals("with old ones dropped", 25, s.player().currentMediaItemIndex)
        // (Songs in Up next go by their place in the queue.)
        assertEquals("the song marked", 25L, session.controller.playbackState.activeQueueItemId)
        s.onDestroy()
    }

    /**
     * No signal as a song starts (the car just switched on, say), so its
     * cover can't be had: it goes to the car once there's a signal, during
     * that song.  (It wasn't asked for again until the next song.)
     */
    @Test
    fun aCoverThatCouldntBeHadComesDuringItsSong() {
        coil.Coil.setImageLoader((app as com.saicmotor.media.MyApplication).newImageLoader())
        val song = server.addSongs(1, seconds = 600).single()
        val cover = com.saicmotor.media.subsonic.SubsonicClient.coverArtUrl(SubsonicSettings.load(app), "al-${song.id}", 600)
        val item = ResumeStore.SavedItem("sub:${song.id}", song.title, "Artist", "Album", cover, "al1", "ar1", 600_000L)
        ResumeStore(app).run {
            saveQueue(MediaService.ONLINE_ROOT, ResumeStore.QueueKind.BROWSE, MediaService.albumNodeId("al1"))
            saveItem(item, 0L)
            saveSnapshot(listOf(item))
        }
        server.goDown()
        val s = startService()
        val art = MediaService::class.java.getDeclaredField("sessionArt").apply { isAccessible = true }
        drive(s, 20_000)
        assertEquals("no cover yet", null, art.get(s))
        server.comeBack()
        drive(s, 60_000, until = { art.get(s) != null })
        assertTrue("the cover", art.get(s) != null)
        assertEquals("the same song", "sub:${song.id}", s.player().currentMediaItem?.mediaId)
        s.onDestroy()
    }

    /**
     * Music chosen with no signal plays once there is one: an album, then
     * Shuffle all.  (The server was asked once: nothing happened, then or
     * later.)
     */
    @Test
    fun musicChosenWithNoSignalPlaysOnceThereIsOne() {
        server.addSongs(4, seconds = 60)
        val ids = server.songs.keys.toList()
        val s = startPlaying()
        drive(s, 10_000, until = { heard.isNotEmpty() })
        server.goDown()
        s.chooseAlbumFrom(3)
        drive(s, 8_000)
        assertEquals("the music goes on meanwhile", ids[0], s.current)
        server.comeBack()
        drive(s, 20_000, until = { heard.any { it.first == 3 } })
        assertEquals("the album", ids[3], s.current)
        server.goDown()
        s.controls().onPlayFromMediaId(MediaService.SHUFFLE_ALL_ID, android.os.Bundle())
        drive(s, 8_000)
        server.comeBack()
        drive(s, 20_000, until = { s.current != ids[3] })
        assertEquals("the library", ids[0], s.current)   // (its random songs come in order)
        assertTrue("playing", s.player().playWhenReady)
        s.onDestroy()
    }

    /** A whole library shuffled, played to its end with no signal: it goes on once there is one.  (Silence, for good.) */
    @Test
    fun aLibraryShuffleGoesOnOnceThereIsASignal() {
        server.addSongs(2, seconds = 10)
        val s = startLibraryShuffle()
        drive(s, 60_000, until = { heardAll(1) })
        server.goDown()
        heard.clear()
        s.call("onQueueEnded")      // (the stand-in for the speakers never says it has finished)
        drive(s, 15_000)
        server.comeBack()
        drive(s, 40_000, until = { heardAll(0) })
        assertTrue("music again", heardAll(0))
        s.onDestroy()
    }

    /**
     * Set to shuffle the library as the car starts, and an album was playing
     * when it was switched off: with no signal yet, it carries on with the
     * shuffle the album replaced, from the next song on disk.  (Silence,
     * until there was a signal to deal a new one: 41 s in the car.)
     */
    @Test
    fun afterAnAlbumTheShuffleStartsWithNoSignal() {
        server.addSongs(5, seconds = 20)
        val ids = server.songs.keys.toList()
        val first = startLibraryShuffle()
        drive(first, 15_000, until = { MediaCache.isCached(app, "sub:${ids[1]}") })
        assertEquals("on its first song", ids[0], first.current)
        first.chooseAlbumFrom(4)
        drive(first, 10_000, until = { heard.any { it.first == 4 } })
        drive(first, 2_000)
        assertEquals("the album was playing", ResumeStore.QueueKind.BROWSE, ResumeStore(app).load()!!.kind)
        first.onDestroy()
        freshCache()
        heard.clear()
        server.goDown()
        com.saicmotor.media.data.PlaybackSettings.setStartupMode(app, com.saicmotor.media.data.PlaybackSettings.StartupMode.SHUFFLE_LIBRARY)
        try {
            val s = startService()
            drive(s, 5_000, until = { heard.isNotEmpty() })
            assertEquals("the shuffle's next song, at once", 1 to 0, heard.firstOrNull())
            drive(s, 2_000)
            assertEquals("a shuffle again", ResumeStore.QueueKind.LIBRARY, ResumeStore(app).load()!!.kind)
            s.onDestroy()
        } finally {
            com.saicmotor.media.data.PlaybackSettings.setStartupMode(app, com.saicmotor.media.data.PlaybackSettings.StartupMode.RESUME)
        }
    }

    /** The radio comes on as a library shuffle's next songs are on their way: they don't take the speakers back from it. */
    @Test
    fun aLibraryShufflesNextSongsDontPlayOverTheRadio() {
        server.addSongs(2, seconds = 10)
        val s = startLibraryShuffle()
        drive(s, 60_000, until = { heardAll(1) })
        val answer = java.util.concurrent.CountDownLatch(1)
        server.beforeRandomSongs = { answer.await(20, java.util.concurrent.TimeUnit.SECONDS) }
        s.call("onQueueEnded")
        drive(s, 300)
        val asked = audio.lastAudioFocusRequest
        s.speakers(android.media.AudioManager.AUDIOFOCUS_LOSS)
        answer.countDown()
        drive(s, 3_000)
        assertTrue("the radio plays on", !s.player().playWhenReady && audio.lastAudioFocusRequest === asked)
        s.onDestroy()
    }

    /** Stopped (another of the car's apps can ask for it): nothing starts by itself, and next and play work from there. */
    @Test
    fun stoppedMusicStaysOffUntilPlayIsPressed() {
        server.addSongs(3, seconds = 30)
        val ids = server.songs.keys.toList()
        val s = startPlaying()
        drive(s, 10_000, until = { heard.isNotEmpty() })
        val answer = java.util.concurrent.CountDownLatch(1)
        server.beforeAlbum = { answer.await(20, java.util.concurrent.TimeUnit.SECONDS) }
        s.chooseAlbumFrom(0)
        drive(s, 300)
        s.controls().onStop()
        answer.countDown()
        drive(s, 3_000)
        assertTrue("an album still on its way doesn't start it", !s.player().playWhenReady)
        s.controls().onStop()
        s.speakers(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        s.speakers(android.media.AudioManager.AUDIOFOCUS_GAIN)
        drive(s, 500)
        assertTrue("nor does a navigation prompt", !s.player().playWhenReady)
        s.press(MediaService.ACTION_NEXT)
        drive(s, 500)
        assertEquals(ids[1], s.current)
        s.playPauseButton()
        drive(s, 20_000, until = { heard.any { it.first == 1 } })
        assertTrue("plays when asked", heard.any { it.first == 1 })
        s.onDestroy()
    }

    /** The copy of a song on disk is damaged: it's fetched again, and plays.  (It failed every time, after half a minute of silence.) */
    @Test
    fun aDamagedCopyIsFetchedAgain() {
        server.addSongs(2, seconds = 10)
        val id = server.songs.keys.first()
        MediaCache.precache(app, "sub:$id",
            Uri.parse(com.saicmotor.media.subsonic.SubsonicClient.streamUrl(SubsonicSettings.load(app), id))) { }
        assertKeptWhole(0)
        val cache = MediaCache::class.java.getDeclaredField("cache").apply { isAccessible = true }.get(null)
            as androidx.media3.datasource.cache.SimpleCache
        for (piece in cache.getCachedSpans(MediaCache.keyFor("sub:$id"))) piece.file!!.run { writeBytes(ByteArray(length().toInt())) }
        val s = startPlaying()
        val songs = drive(s, 60_000, until = { s.current == server.songs.keys.last() })
        assertTrue("straight away: $songs", songs.last().first < 14_000)
        assertHeardWhole(0)
        assertKeptWhole(0)
        s.onDestroy()
    }

    /** A kind of file the player can't read (with nothing transcoded, say) is skipped straight away.  (After half a minute of silence.) */
    @Test
    fun aSongThePlayerCantReadIsSkippedStraightAway() {
        server.addSongs(3, seconds = 10)
        server.plan = { song, _ -> if (song == 1) FakeNavidrome.Reply.Unreadable(300_000) else FakeNavidrome.Reply.Whole }
        val s = startPlaying()
        val songs = drive(s, 90_000, until = { heardAll(2) })
        assertHeardWhole(0)
        assertHeardWhole(2)
        val reached2 = songs.first { it.second == "sub:" + server.songs.keys.last() }.first
        assertTrue("song 2 at $reached2 ms", reached2 < 14_000)
        assertTrue("not asked for again and again: ${streamRequests(1).size}", streamRequests(1).size <= 3)
        s.onDestroy()
    }

    /** The server sends nothing at all for a song once (its transcoder died at once): it plays the next time it's asked. */
    @Test
    fun anEmptyReplyIsntTakenForTheSong() {
        server.addSongs(3, seconds = 10)
        server.plan = { song, attempt -> if (song == 1 && attempt == 1) FakeNavidrome.Reply.EndAfter(0) else FakeNavidrome.Reply.Whole }
        val s = startPlaying()
        drive(s, 90_000, until = { heardAll(2) })
        assertHeardWhole(1)
        s.onDestroy()
    }

    /** Put back paused, and played later: the play's reported as when it was played.  (As when the queue was put back.) */
    @Test
    fun aPlayIsReportedAsWhenItWasPlayed() {
        server.addSongs(1, seconds = 20)
        com.saicmotor.media.data.PlaybackSettings.setStartupMode(app, com.saicmotor.media.data.PlaybackSettings.StartupMode.NOTHING)
        try {
            val s = startPlaying()
            drive(s, 5_000, until = { s.player().mediaItemCount > 0 })
            assertTrue("put back paused", !s.player().playWhenReady)
            Thread.sleep(50)
            val played = System.currentTimeMillis()
            s.playPauseButton()
            drive(s, 40_000, until = { server.scrobbles(submission = true).isNotEmpty() })
            val time = server.requests.first { it.endpoint == "scrobble" && it.params["submission"] == "true" }.params["time"]!!.toLong()
            assertTrue("${played - time} ms before it was played", time >= played)
            s.onDestroy()
        } finally {
            com.saicmotor.media.data.PlaybackSettings.setStartupMode(app, com.saicmotor.media.data.PlaybackSettings.StartupMode.RESUME)
        }
    }

    /**
     * Everything by an artist, on a poor signal: an album that didn't come
     * is asked for again, not left out, and they're asked for a few at a
     * time.  (One after another: with a dozen albums, most of ten seconds
     * on mobile data before anything played.)
     */
    @Test
    fun everythingByAnArtistIsAllThere() {
        for (n in 1..6) server.albums["al-$n"] = server.addSongs(2, seconds = 10, prefix = "artist${n}x")
        val asking = java.util.concurrent.atomic.AtomicInteger()
        val most = java.util.concurrent.atomic.AtomicInteger()
        val dropped = java.util.concurrent.atomic.AtomicBoolean()
        server.beforeAlbum = { id ->
            most.accumulateAndGet(asking.incrementAndGet()) { a, b -> maxOf(a, b) }
            Thread.sleep(150)
            asking.decrementAndGet()
            if (id == "al-4" && !dropped.getAndSet(true)) throw java.io.IOException("the connection dropped")
        }
        val s = Robolectric.buildService(MediaService::class.java).create().get()
        looper.idle()
        MediaService::class.java.getDeclaredMethod("handleCustomAction", String::class.java, android.os.Bundle::class.java)
            .apply { isAccessible = true }
            .invoke(s, MediaService.ACTION_PLAY_ALL, android.os.Bundle().apply {
                putString(MediaService.EXTRA_PARENT_ID, MediaService.artistSongsNodeId("ar1"))
                putBoolean(MediaService.EXTRA_SHUFFLE, false)
            })
        drive(s, 60_000, until = { s.player().mediaItemCount > 0 })
        assertEquals("all of them, in order", server.songs.keys.map { "sub:$it" },
            (0 until s.player().mediaItemCount).map { s.player().getMediaItemAt(it).mediaId })
        assertTrue("a few at a time: ${most.get()}", most.get() in 2..4)
        s.onDestroy()
    }

    /**
     * A song fast-forwarded nearly to its end, with a next one the player
     * can't read: the one after plays.  (The player waited for it, "playing"
     * in silence, until another key was pressed.)
     */
    @Test
    fun aSongSkippedNearlyToItsEndDoesntWaitForOneThatWontCome() {
        server.transcodeCached = true   // (one still streaming is skipped to 3 s short of its end)
        server.addSongs(3, seconds = 20)
        server.plan = { song, _ -> if (song == 1) FakeNavidrome.Reply.Unreadable(60_000) else FakeNavidrome.Reply.Whole }
        val s = startPlaying()
        drive(s, 20_000, until = { heard.isNotEmpty() && s.player().bufferedPosition >= 19_000 })
        s.controls().onSeekTo(19_000)
        val songs = drive(s, 30_000, until = { heard.any { it.first == 2 } })
        assertTrue("the song after: $songs", heard.any { it.first == 2 })
        s.onDestroy()
    }
}
