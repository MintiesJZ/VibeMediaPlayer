package shots

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.provider.Settings
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.saicmotor.common.CommandParcelable
import com.saicmotor.media.data.SubsonicSettings
import com.saicmotor.media.service.MediaService
import com.saicmotor.media.service.ResumeStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

/**
 * The real MediaService: the SAIC launcher's start-up commands, restoring the
 * saved queue without the network, steering-wheel skip / hold, previous, and
 * ignoring "play" while another app is playing.
 */
@RunWith(AndroidJUnit4::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [28], qualifiers = "w1920dp-h720dp-land-mdpi", shadows = [InstantAudioTrack::class])
class ServiceTest {

    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val looper get() = shadowOf(Looper.getMainLooper())

    @Before
    fun setUp() {
        // A fresh song cache: the app keeps one for as long as it runs, and the tests share one run.
        val cache = com.saicmotor.media.service.MediaCache::class.java.getDeclaredField("cache").apply { isAccessible = true }
        (cache.get(null) as? androidx.media3.datasource.cache.SimpleCache)?.release()
        cache.set(null, null)
        // Port 9 on this machine: refuses straight away, like no network.
        SubsonicSettings.save(app, SubsonicSettings.Config("http://127.0.0.1:9", "me", "secret"))
        // The launcher connected as it started (it does, but for after an update).
        MediaService.launcherConnected = true
    }

    // Helpers

    private fun service(): MediaService {
        val s = Robolectric.buildService(MediaService::class.java).create().get()
        looper.idle()
        return s
    }

    private fun MediaService.player(): ExoPlayer =
        MediaService::class.java.getDeclaredField("player").apply { isAccessible = true }.get(this) as ExoPlayer

    private fun MediaService.call(name: String, vararg args: Any?): Any? {
        val m = MediaService::class.java.declaredMethods.first { it.name == name && it.parameterCount == args.size }
        m.isAccessible = true
        return m.invoke(this, *args)
    }

    private fun idle(ms: Long) = looper.idleFor(Duration.ofMillis(ms))

    /** Runs the main thread until [done] (the restore reads its file on a background thread). */
    private fun waitFor(done: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!done() && System.currentTimeMillis() < until) { looper.idle(); Thread.sleep(5) }
        looper.idle()
    }

    /** The time a restore would take (it reads its file on a background thread), for when none is expected. */
    private fun settle() {
        repeat(40) { looper.idle(); Thread.sleep(5) }
        looper.idle()
    }

    private fun MediaService.restoredByLauncher(event: Int = CommandParcelable.SWITCH_SOURCE_ONLY_PLAY) {
        onStartCommand(launcherCommand(event), 0, 1)
        waitFor { player().mediaItemCount > 0 }
    }

    private fun item(i: Int) = ResumeStore.SavedItem("sub:s$i", "Song $i", "Artist", "Album", null, "al1", "ar1", 200_000L)

    /**
     * Where the saved song is carried on from here: it isn't on disk (there's
     * no server in these tests to have had it from), and a song that isn't
     * starts from its beginning: part-way needs all of it on disk, which
     * StreamingTest covers (aLongSongLeftEarlyCarriesOnWhereItWas).
     */
    private val FROM_ITS_BEGINNING = 0L

    /** What the app saves while playing: song 3 of 8, 42 s in. */
    private fun savePlayingState() {
        val store = ResumeStore(app)
        store.saveQueue(MediaService.ONLINE_ROOT, ResumeStore.QueueKind.BROWSE, MediaService.albumNodeId("al1"))
        store.saveItem(item(3), 42_000L)
        store.saveSnapshot((0 until 8).map(::item))
    }

    private fun launcherCommand(event: Int) = Intent()
        .setComponent(ComponentName(app, MediaService::class.java))
        .putExtra(CommandParcelable.COMMAND_KEY, CommandParcelable(event, "com.saicmotor.launcher", 0, -1))

    private fun key(code: Int, action: Int, downTime: Long, eventTime: Long) =
        KeyEvent(downTime, eventTime, action, code, 0)

    // Tests

    @Test
    fun settingsMoveToDeviceStorageOnce() {
        // As an older version left them: normal (credential-protected) storage.
        app.getSharedPreferences("subsonic_prefs", 0).edit()
            .putString("url", "https://old.example.com").putString("username", "me").putString("password", "pw").commit()
        app.getSharedPreferences("playback_settings", 0).edit().putString("startup_mode", "SHUFFLE_LIBRARY").commit()
        java.io.File(app.filesDir, "queue_snapshot.json").writeText("[]")
        com.saicmotor.media.data.Storage.context(app).getSharedPreferences("storage", 0).edit().clear().commit()
        com.saicmotor.media.data.Storage.migrate(app)
        assertEquals("https://old.example.com", SubsonicSettings.load(app).url)
        assertEquals(com.saicmotor.media.data.PlaybackSettings.StartupMode.SHUFFLE_LIBRARY,
            com.saicmotor.media.data.PlaybackSettings.startupMode(app))
        assertTrue(java.io.File(com.saicmotor.media.data.Storage.context(app).filesDir, "queue_snapshot.json").exists())
        assertFalse(java.io.File(app.filesDir, "queue_snapshot.json").exists())
        // Only once: later changes stay put.
        SubsonicSettings.save(app, SubsonicSettings.Config("https://new.example.com", "me", "pw"))
        com.saicmotor.media.data.Storage.migrate(app)
        assertEquals("https://new.example.com", SubsonicSettings.load(app).url)
        println("device storage: ${com.saicmotor.media.data.Storage.context(app).filesDir}")
    }

    /**
     * Navidrome knows a "player" by client name + User-Agent, and sends songs
     * in the transcoding set for that player.  Song downloads look like the
     * same player as the app's other requests, under the app's own name, and
     * don't ask for a format or bitrate: that's for the server's owner to set.
     */
    @Test
    fun songsAreFetchedAsTheSamePlayerAsTheLibrary() {
        val server = java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))
        val agents = java.util.Collections.synchronizedList(mutableListOf<String>())
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
        val serving = Thread {
            repeat(2) {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    var line = reader.readLine()
                    asked += line
                    val isStream = line.contains("/rest/stream")
                    while (!line.isNullOrEmpty()) {
                        if (line.startsWith("User-Agent:", ignoreCase = true)) agents += line.substringAfter(':').trim()
                        line = reader.readLine()
                    }
                    val body = if (isStream) "0123456789".toByteArray()
                               else """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"navidrome"}}""".toByteArray()
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(body); flush()
                    }
                }
            }
        }.apply { start() }
        val cfg = SubsonicSettings.Config("http://127.0.0.1:${server.localPort}", "me", "secret")
        SubsonicSettings.save(app, cfg)
        com.saicmotor.media.subsonic.SubsonicClient.ping(cfg)
        val uri = android.net.Uri.parse(com.saicmotor.media.subsonic.SubsonicClient.streamUrl(cfg, "x"))
        com.saicmotor.media.service.MediaCache.precache(app, "sub:x", uri) { }
        serving.join(5_000); server.close()
        println("User-Agents: $agents")
        assertEquals(2, agents.size)
        assertEquals("API and song requests must match", agents[0], agents[1])
        assertTrue("both under the app's name: $asked", asked.size == 2 && asked.all { "&c=VibeMediaPlayer&" in it })
        val stream = asked.single { "/rest/stream" in it }
        assertTrue("no format or bitrate asked for: $stream", "format=" !in stream && "maxBitRate" !in stream)
        assertTrue(com.saicmotor.media.service.MediaCache.isCached(app, "sub:x"))
    }

    /** Paused, then the volume changed: the launcher's "play" that comes with it is ignored. */
    @Test
    fun volumeChangeDoesNotUnpause() {
        val s = service()
        fun hardKey(code: Int) {
            app.sendBroadcast(Intent("com.saic.keyevent.hardkey.report").putExtra("android.intent.extra.hardkey.keycode", code))
            looper.idle()
        }
        fun cause() = s.call("launcherPlayCause").toString()
        assertEquals("NOT_KNOWN", cause())
        hardKey(297)                       // steering-wheel volume up
        assertEquals("VOLUME", cause())
        idle(1_200)
        assertEquals("a play long after is a real play", "NOT_KNOWN", cause())
        hardKey(298); idle(10); hardKey(301)   // volume, then the play/pause key
        assertEquals("play/pause pressed: play", "CENTRE_KEY", cause())
        idle(100); hardKey(297)            // play/pause, then volume
        assertEquals("the volume, just after play/pause", "VOLUME", cause())
    }

    /** The launcher's tile must use the cover bitmap, so the art URL isn't published as ALBUM_ART_URI. */
    @Test
    fun launcherGetsTheCoverBitmapNotAUrl() {
        savePlayingState()
        val s = service()
        s.restoredByLauncher()
        val meta = s.call("buildMetadata", s.player().currentMediaItem, null) as android.support.v4.media.MediaMetadataCompat
        assertEquals(null, meta.getString(android.support.v4.media.MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI))
        assertEquals("Song 3", meta.getString(android.support.v4.media.MediaMetadataCompat.METADATA_KEY_TITLE))
    }

    /** Plays that couldn't be reported (no signal) are kept, and sent once the server answers. */
    @Test
    fun scrobblesWaitForTheSignal() {
        val pending = com.saicmotor.media.service.PendingScrobbles(app)
        pending.add(com.saicmotor.media.service.PendingScrobbles.Play("a", 1L))
        pending.add(com.saicmotor.media.service.PendingScrobbles.Play("b", 2L))
        pending.add(com.saicmotor.media.service.PendingScrobbles.Play("a", 1L))   // same play twice: kept once
        assertEquals(listOf("a", "b"), com.saicmotor.media.service.PendingScrobbles(app).all().map { it.songId })
        val server = java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))
        val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
        val serving = Thread {
            repeat(2) {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    val first = reader.readLine()
                    Regex("[?&]id=([^&]+).*[?&]time=(\\d+)|[?&]time=(\\d+).*[?&]id=([^&]+)").find(first)?.let { seen += first }
                    var line = first
                    while (!line.isNullOrEmpty()) line = reader.readLine()
                    val body = """{"subsonic-response":{"status":"ok","version":"1.16.1"}}""".toByteArray()
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(body); flush()
                    }
                }
            }
        }.apply { start() }
        SubsonicSettings.save(app, SubsonicSettings.Config("http://127.0.0.1:${server.localPort}", "me", "secret"))
        val s = service()
        s.call("sendPendingScrobbles")
        serving.join(5_000); server.close()
        assertEquals(2, seen.size)
        assertTrue(seen[0].contains("id=a") && seen[0].contains("time=1") && seen[0].contains("submission=true"))
        assertTrue(com.saicmotor.media.service.PendingScrobbles(app).all().isEmpty())
    }

    @Test
    fun commandParcelMatchesTheFirmware() {
        // Written exactly as com.saicmotor.common.CommandParcelable in the launcher writes it.
        val p = Parcel.obtain()
        p.writeInt(32773); p.writeString("com.saicmotor.launcher"); p.writeInt(0); p.writeInt(-1); p.writeBundle(Bundle())
        p.setDataPosition(0)
        val c = CommandParcelable.CREATOR.createFromParcel(p)
        assertEquals(32773, c.event)
        assertEquals("com.saicmotor.launcher", c.targetPackage)
        assertEquals(0, c.targetType)
        assertEquals(-1, c.targetState)
        // And ours reads back the same way.
        val q = Parcel.obtain()
        CommandParcelable(16417, "com.saicmotor.media", 0, 1).writeToParcel(q, 0)
        q.setDataPosition(0)
        assertEquals(16417, q.readInt()); assertEquals("com.saicmotor.media", q.readString())
        assertEquals(0, q.readInt()); assertEquals(1, q.readInt())
        println("command parcel layout: OK")
    }

    @Test
    fun reportsMusicAvailableToTheLauncher() {
        service()
        assertEquals(1, Settings.System.getInt(app.contentResolver, "usb1AvailableStatus", -1))
        assertEquals(0, Settings.System.getInt(app.contentResolver, "onlineAvailableStatus", -1))
        val sent = generateSequence { shadowOf(app).nextStartedService }.toList()
        val toLauncher = sent.filter { it.component?.className == "com.saicmotor.launcher.model.LauncherService" }
            .mapNotNull {
                @Suppress("DEPRECATION")
                it.getParcelableExtra<CommandParcelable>(CommandParcelable.COMMAND_KEY)
            }
        val usb1 = toLauncher.first { it.event == 16417 && it.targetType == 0 }
        assertEquals(1, usb1.targetState)
        assertFalse("nothing for a hard-key app that isn't there",
            sent.any { it.component?.packageName == "com.saicmotor.hardkey" })
        println("availability sent: ${toLauncher.joinToString { "type ${it.targetType}=${it.targetState}" }}")
    }

    @Test
    fun launcherStartupPlayRestoresInstantlyWithoutNetwork() {
        savePlayingState()
        val s = service()
        s.restoredByLauncher()
        val p = s.player()
        assertEquals(8, p.mediaItemCount)
        assertEquals("sub:s3", p.currentMediaItem?.mediaId)
        assertEquals(FROM_ITS_BEGINNING, p.currentPosition)
        assertTrue("should be trying to play", p.playWhenReady)
        // The server can't be reached: we wait ("buffering"), not skip or error.
        idle(3_000)
        assertEquals("sub:s3", p.currentMediaItem?.mediaId)
        val state = s.call("buildPlaybackState") as PlaybackStateCompat
        println("state while the server is unreachable: ${state.state} speed ${state.playbackSpeed}, error=${p.playerError?.errorCodeName}")
        // Shown as playing (the car's tile shows anything else as paused), but not moving.
        assertEquals(PlaybackStateCompat.STATE_PLAYING, state.state)
        assertEquals(0f, state.playbackSpeed)
        println("launcher start-up restore: OK")
    }

    /**
     * While the head unit boots the app stays quiet: the launcher starts it
     * seconds before it asks for the music, and the car's own services are
     * still starting then.  Getting the queue ready meanwhile (1.0 – 1.0.15)
     * held them up: one missed the car's signals, the launcher's battery
     * diagram stayed orange for the drive, and the launcher asked later.
     */
    @Test
    fun theQueueWaitsForTheLauncherWhileTheCarStarts() {
        savePlayingState()
        val s = service()                  // started by the launcher as the head unit comes up
        idle(5_000)
        settle()
        val p = s.player()
        assertEquals("nothing loaded until the launcher asks", 0, p.mediaItemCount)
        assertEquals(androidx.media3.common.Player.STATE_IDLE, p.playbackState)
        val cache = com.saicmotor.media.service.MediaCache::class.java.getDeclaredField("cache").apply { isAccessible = true }
        fun askedOfTheCar() = shadowOf(app).boundServiceConnections.count { "CarVolume" in it.javaClass.name }
        assertEquals("the song cache isn't opened either", null, cache.get(null))
        assertEquals("and nothing's asked of the car's adapter service: it's still starting", 0, askedOfTheCar())
        s.restoredByLauncher()
        assertEquals("sub:s3", p.currentMediaItem?.mediaId)
        assertTrue(p.playWhenReady)
        assertEquals(FROM_ITS_BEGINNING, p.currentPosition)
        waitFor { cache.get(null) != null }
        assertTrue("the song cache is open now", cache.get(null) != null)
        assertEquals("and the car's volume can be reached", 1, askedOfTheCar())
        // The timing logged: the launcher asked, then the queue came back.
        fun field(name: String) = MediaService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(s)
        assertTrue((field("traceLauncherAt") as Long) in 0..(field("traceQueueAt") as Long))
        assertEquals(0, field("traceOnDiskPct"))
        s.call("finishTrace")
    }

    /**
     * If the launcher never asks, the car's volume is still reached once the
     * car has had time to start (for a volume key the launcher ignores).
     */
    @Test
    fun theCarsVolumeIsReachedOnceTheCarHasStarted() {
        fun askedOfTheCar() = shadowOf(app).boundServiceConnections.count { "CarVolume" in it.javaClass.name }
        val s = service()
        idle(20_000)
        assertEquals(0, askedOfTheCar())
        idle(6_000)
        assertEquals(1, askedOfTheCar())
        s.onDestroy()
    }

    /**
     * Every text colour is readable on every background it sits on, in both
     * skins: 4.5:1 or better (WCAG AA for normal text).  The third text
     * colour was 2.8 to 4.0:1 up to 1.0.19.
     */
    @Test
    fun textIsReadableInBothSkins() {
        val res = java.io.File(System.getProperty("app.manifest")!!).parentFile.resolve("res")
        fun colours(dir: String): Map<String, Int> {
            val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(res.resolve("$dir/colors.xml"))
            val nodes = doc.getElementsByTagName("color")
            return (0 until nodes.length).associate { i ->
                val e = nodes.item(i) as org.w3c.dom.Element
                e.getAttribute("name") to java.lang.Long.parseLong(e.textContent.trim().removePrefix("#"), 16).toInt()
            }
        }
        fun contrast(fg: Int, bg: Int): Double {
            fun lum(c: Int): Double {
                fun ch(v: Int) = (v / 255.0).let { if (it <= 0.03928) it / 12.92 else Math.pow((it + 0.055) / 1.055, 2.4) }
                return 0.2126 * ch(c shr 16 and 0xFF) + 0.7152 * ch(c shr 8 and 0xFF) + 0.0722 * ch(c and 0xFF)
            }
            val (a, b) = listOf(lum(fg), lum(bg)).sortedDescending()
            return (a + 0.05) / (b + 0.05)
        }
        val day = colours("values")
        for ((skin, colours) in listOf("day" to day, "night" to day + colours("values-night"))) {
            for (text in listOf("ink", "ink_2", "ink_3", "accent_ink")) for (bg in listOf("bg", "surface", "surface_hi")) {
                val ratio = contrast(colours.getValue(text), colours.getValue(bg))
                assertTrue("$skin: $text on $bg is ${"%.2f".format(ratio)}:1", ratio >= 4.5)
            }
            val onAccent = contrast(colours.getValue("on_accent"), colours.getValue("accent"))
            assertTrue("$skin: on_accent on accent is ${"%.2f".format(onAccent)}:1", onAccent >= 4.5)
        }
    }

    /**
     * The app is one process.  The launcher's browse services each had
     * their own up to 1.0.16 (as the stock app's do), and the launcher
     * starts two of them as the head unit boots: two more processes
     * starting just as the car's own services are.
     */
    @Test
    fun theAppIsOneProcess() {
        val manifest = java.io.File(System.getProperty("app.manifest")!!)
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifest)
        val android = "http://schemas.android.com/apk/res/android"
        for (tag in listOf("application", "service", "receiver", "activity", "provider")) {
            val nodes = doc.getElementsByTagName(tag)
            for (i in 0 until nodes.length) {
                val e = nodes.item(i) as org.w3c.dom.Element
                assertEquals("${e.getAttributeNS(android, "name")} in a process of its own", "", e.getAttributeNS(android, "process"))
            }
        }
    }

    /**
     * Nothing is read ahead of the launcher asking, so it's the server and
     * login as they are then that the queue is made for; and a song saved
     * without its queue (it isn't in it) doesn't start one: the queue
     * starts at the top.
     */
    @Test
    fun theQueueIsReadWhenTheLauncherAsks() {
        fun address(s: MediaService) = s.player().currentMediaItem?.localConfiguration?.uri.toString()
        savePlayingState()
        val s = service()
        SubsonicSettings.save(app, SubsonicSettings.Config("http://127.0.0.1:9", "someone", "secret"))
        s.restoredByLauncher()
        assertEquals("sub:s3", s.player().currentMediaItem?.mediaId)
        assertEquals(FROM_ITS_BEGINNING, s.player().currentPosition)
        assertTrue(address(s), "u=someone&" in address(s))
        s.onDestroy()

        ResumeStore(app).saveItem(item(99), 42_000L)
        val second = service()
        second.restoredByLauncher()
        assertEquals(8, second.player().mediaItemCount)
        assertEquals("sub:s0", second.player().currentMediaItem?.mediaId)
        assertEquals(0L, second.player().currentPosition)
        assertEquals((0 until 8).map { "sub:s$it" }, (0 until 8).map { second.player().getMediaItemAt(it).mediaId })
    }

    /**
     * The song to play is loading before the rest of the queue goes in
     * around it: on the head unit, as the car starts, a couple of hundred
     * songs (and telling the car about them) took half a second, and the
     * music waited for it.
     */
    @Test
    fun theSongToPlayIsLoadingBeforeTheRestOfTheQueueGoesIn() {
        savePlayingState()
        val s = service()
        val p = s.player()
        val seen = ArrayList<String>()
        p.addListener(object : androidx.media3.common.Player.Listener {
            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                val loading = p.playbackState != androidx.media3.common.Player.STATE_IDLE
                seen += "${timeline.windowCount} song(s), ${p.currentMediaItem?.mediaId} at ${p.currentMediaItemIndex}, ${if (loading) "loading" else "idle"}"
            }
        })
        s.restoredByLauncher()
        assertEquals("sub:s3 alone first: $seen", "1 song(s), sub:s3 at 0, idle", seen.first())
        assertTrue("loading by the time the others go in: $seen", seen.drop(1).all { it.endsWith("loading") })
        assertTrue("$seen", seen.last().startsWith("8 song(s), sub:s3 at 3"))
        // The queue's as it was saved, and the car's told once it's all in.
        assertEquals((0 until 8).map { "sub:s$it" }, (0 until p.mediaItemCount).map { p.getMediaItemAt(it).mediaId })
        assertEquals(FROM_ITS_BEGINNING, p.currentPosition)
        assertTrue(p.playWhenReady)
        assertEquals("sub:s3", ResumeStore(app).load()!!.item?.mediaId)
        idle(2_000)
        assertEquals("the queue's kept as it is", 8, ResumeStore(app).loadSnapshot().size)
    }

    /** Ogg (what Navidrome sends the car) is the first kind of file tried; the others are all still there. */
    @Test
    fun oggIsTheFirstKindOfFileTried() {
        val usual = androidx.media3.extractor.DefaultExtractorsFactory().createExtractors().map { it.javaClass }
        val ours = com.saicmotor.media.service.KnownDurationExtractors(androidx.media3.common.C.TIME_UNSET).createExtractors().map { it.javaClass }
        assertEquals(androidx.media3.extractor.ogg.OggExtractor::class.java, ours.first())
        assertEquals(usual.toSet(), ours.toSet())
        assertEquals(usual.size, ours.size)
        assertEquals("the rest in their usual order", usual.filter { it != ours.first() }, ours.drop(1))
    }

    /**
     * Woken from sleep, the car's services are already running: the queue
     * is got ready (paused) for the launcher's "play" a few seconds later.
     */
    @Test
    fun wokenFromSleepTheQueueIsReadyBeforeTheLauncherAsks() {
        savePlayingState()
        val s = service()
        idle(6 * 60_000)                   // asleep since the last drive
        assertEquals(0, s.player().mediaItemCount)
        s.onStartCommand(Intent(app, MediaService::class.java).setAction(MediaService.ACTION_BOOT_START), 0, 1)
        waitFor { s.player().mediaItemCount > 0 }
        val p = s.player()
        assertEquals("sub:s3", p.currentMediaItem?.mediaId)
        assertFalse("ready, but waiting for the launcher", p.playWhenReady)
        s.onStartCommand(launcherCommand(CommandParcelable.SWITCH_SOURCE_ONLY_PLAY), 0, 2)
        looper.idle()
        assertTrue(p.playWhenReady)
        assertEquals(FROM_ITS_BEGINNING, p.currentPosition)
        fun field(name: String) = MediaService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(s)
        assertTrue((field("traceQueueAt") as Long) in 0..(field("traceLauncherAt") as Long))
        s.call("finishTrace")
    }

    /** The launcher never asks (and hasn't been in touch): the app starts the music itself. */
    @Test
    fun bootFallbackPlaysIfTheLauncherNeverAsks() {
        savePlayingState()
        val s = service()
        s.onStartCommand(Intent(app, MediaService::class.java).setAction(MediaService.ACTION_BOOT_START), 0, 1)
        idle(24_000)
        settle()
        assertEquals("still quiet", 0, s.player().mediaItemCount)
        idle(2_000)
        waitFor { s.player().mediaItemCount > 0 }
        assertEquals("sub:s3", s.player().currentMediaItem?.mediaId)
        assertTrue(s.player().playWhenReady)
    }

    /**
     * The launcher asked what we can play but brought back another source
     * (the radio, paused as the car left it): the music stays quiet.
     * (LauncherStartupTest does it with the launcher's code.)
     */
    @Test
    fun bootFallbackLeavesAnotherSourceTheLauncherBroughtBack() {
        savePlayingState()
        val s = service()
        s.onStartCommand(launcherCommand(CommandParcelable.UPDATE_SOURCE_AVAILABLE), 0, 1)
        s.onStartCommand(Intent(app, MediaService::class.java).setAction(MediaService.ACTION_BOOT_START), 0, 2)
        idle(30_000)
        settle()
        assertFalse(s.player().playWhenReady)
        assertEquals("nothing loaded either", 0, s.player().mediaItemCount)
    }

    /**
     * The head unit comes up for a remote climate start (from the phone app),
     * with nobody in the car: the launcher's been in touch, but it brings the
     * last source back only once the car's switched on, 20 minutes later.
     * That's still the car starting: the music plays.  (Up to 1.0.21 it was
     * taken as an ordinary "pause", and nothing played.)
     */
    @Test
    fun switchedOnLongAfterTheHeadUnitCameUpStillPlays() {
        savePlayingState()
        val s = service()
        s.onStartCommand(launcherCommand(CommandParcelable.UPDATE_SOURCE_AVAILABLE), 0, 1)
        s.onStartCommand(Intent(app, MediaService::class.java).setAction(MediaService.ACTION_BOOT_START), 0, 2)
        idle(60_000)
        settle()
        assertEquals("quiet while the car's off", 0, s.player().mediaItemCount)
        idle(20 * 60_000)
        s.restoredByLauncher(CommandParcelable.SWITCH_SOURCE_ONLY_PAUSE)
        assertEquals("sub:s3", s.player().currentMediaItem?.mediaId)
        assertTrue("start-up always plays", s.player().playWhenReady)
    }

    /**
     * As the car's switched on after a remote climate start, its power
     * service still holds the speakers for a few milliseconds after the
     * launcher asks for the music: refused them, the start-up asks again
     * (twice a second, for 5 s), and plays once it's given them.
     */
    @Test
    fun theStartUpAsksAgainForTheSpeakersIfRefused() {
        val audio = shadowOf(app.getSystemService(android.media.AudioManager::class.java))
        savePlayingState()
        val s = service()
        audio.setNextFocusRequestResponse(android.media.AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        s.restoredByLauncher(CommandParcelable.SWITCH_SOURCE_ONLY_PAUSE)
        assertEquals("the queue's back", 8, s.player().mediaItemCount)
        assertFalse("refused the speakers: paused for now", s.player().playWhenReady)
        idle(1_200)
        assertFalse("still refused", s.player().playWhenReady)
        audio.setNextFocusRequestResponse(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        idle(600)
        assertTrue("given them on asking again: playing", s.player().playWhenReady)
    }

    /** Refused the speakers for longer than that (a phone call): it stops asking, and stays paused. */
    @Test
    fun theStartUpStopsAskingForTheSpeakersAfterAFewSeconds() {
        val audio = shadowOf(app.getSystemService(android.media.AudioManager::class.java))
        savePlayingState()
        val s = service()
        audio.setNextFocusRequestResponse(android.media.AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        s.restoredByLauncher(CommandParcelable.SWITCH_SOURCE_ONLY_PAUSE)
        idle(6_000)
        audio.setNextFocusRequestResponse(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        idle(3_000)
        assertFalse(s.player().playWhenReady)
        assertEquals(8, s.player().mediaItemCount)
    }

    /**
     * Started again later on (after an update, say, paused): a restore from
     * the launcher then isn't the car starting, so "paused" stays paused.
     */
    @Test
    fun aRestoreLaterOnIsntTakenForTheCarStarting() {
        savePlayingState()
        idle(6 * 60_000)
        val s = service()
        s.onStartCommand(launcherCommand(CommandParcelable.SWITCH_SOURCE_ONLY_PAUSE), 0, 1)
        settle()
        assertFalse(s.player().playWhenReady)
        assertEquals(0, s.player().mediaItemCount)
    }

    @Test
    fun networkProblemsAreWaitedOutOtherErrorsAreNot() {
        val policy = com.saicmotor.media.service.WaitForNetworkPolicy()
        val spec = androidx.media3.datasource.DataSpec(android.net.Uri.parse("http://x/rest/stream"))
        fun delay(e: java.io.IOException, count: Int = 1) = policy.getRetryDelayMsFor(
            androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo(
                androidx.media3.exoplayer.source.LoadEventInfo(1, spec, 0),
                androidx.media3.exoplayer.source.MediaLoadData(androidx.media3.common.C.DATA_TYPE_MEDIA),
                e, count))
        val noNetwork = androidx.media3.datasource.HttpDataSource.HttpDataSourceException(
            java.net.UnknownHostException("music.example.com"), spec,
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            androidx.media3.datasource.HttpDataSource.HttpDataSourceException.TYPE_OPEN)
        fun http(code: Int) = androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(
            code, null, null, emptyMap(), spec, ByteArray(0))
        assertEquals(1_000L, delay(noNetwork))
        assertEquals(1_000L, delay(noNetwork, 200))
        assertEquals(androidx.media3.common.C.TIME_UNSET, delay(noNetwork, 601))
        assertEquals(3_000L, delay(http(503)))
        assertEquals(androidx.media3.common.C.TIME_UNSET, delay(http(404)))
        assertEquals(androidx.media3.common.C.TIME_UNSET, delay(java.io.IOException("bad file"), 4))
        assertEquals(Int.MAX_VALUE, policy.getMinimumLoadableRetryCount(androidx.media3.common.C.DATA_TYPE_MEDIA))
        // What the log says about each: in words, never the address (it carries the login).
        val why = com.saicmotor.media.service.WaitForNetworkPolicy.Companion::reason
        assertEquals("the server's name wasn't found — no connection yet?", why(noNetwork))
        assertEquals("the server answered 503", why(http(503)))
        assertEquals("no answer from the server in time", why(java.io.IOException(java.net.SocketTimeoutException("http://x/rest/stream?u=me"))))
        assertEquals("the server refused the login (40)", why(java.io.IOException(com.saicmotor.media.service.SongRefused("s1", 40, "Wrong username or password"))))
        assertEquals("IOException", why(java.io.IOException("http://x/rest/stream?u=me")))
    }

    /** The launcher asks for "paused" when it last saw the music paused: start-up plays anyway. */
    @Test
    fun launcherStartupPauseStillPlays() {
        savePlayingState()
        val s = service()
        s.restoredByLauncher(CommandParcelable.SWITCH_SOURCE_ONLY_PAUSE)
        assertEquals(8, s.player().mediaItemCount)
        assertTrue(s.player().playWhenReady)
    }

    @Test
    fun startupStaysQuietWhenTheSettingIsNothing() {
        savePlayingState()
        com.saicmotor.media.data.PlaybackSettings.setStartupMode(app, com.saicmotor.media.data.PlaybackSettings.StartupMode.NOTHING)
        val s = service()
        s.restoredByLauncher(CommandParcelable.SWITCH_SOURCE_ONLY_PAUSE)
        assertEquals("loaded, ready to go", 8, s.player().mediaItemCount)
        assertFalse(s.player().playWhenReady)
    }

    /**
     * A stand-in for GitHub's site: asked for [path] it sends the caller on
     * to [sendsOnTo] (or answers 404 if that's null).  Returns its address.
     */
    private fun gitHubSendingOn(vararg sendsOnTo: Pair<String, String?>, asked: MutableList<String>? = null,
                                files: Map<String, String> = emptyMap()): String {
        val socket = java.net.ServerSocket(0, 10, java.net.InetAddress.getLoopbackAddress())
        val site = "http://127.0.0.1:${socket.localPort}"
        kotlin.concurrent.thread(isDaemon = true) {
            while (true) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                client.use {
                    val path = it.getInputStream().bufferedReader().readLine()?.split(' ')?.getOrNull(1)
                    if (path != null) asked?.add(path)
                    val to = sendsOnTo.firstOrNull { (from, _) -> from == path }?.second
                    val file = files[path]?.toByteArray()
                    val reply = when {
                        file != null -> "HTTP/1.1 200 OK\r\n"
                        to != null -> "HTTP/1.1 302 Found\r\nLocation: $site$to\r\n"
                        else -> "HTTP/1.1 404 Not Found\r\n"
                    }
                    it.getOutputStream().apply {
                        write("${reply}Content-Length: ${file?.size ?: 0}\r\nConnection: close\r\n\r\n".toByteArray())
                        file?.let { f -> write(f) }
                        flush()
                    }
                }
            }
        }
        return site
    }

    /**
     * The latest version is found from where GitHub's site sends "the latest
     * release" on to, not from GitHub's API, which only answers 60 times an
     * hour for everyone sharing an address (as on a phone network).
     */
    @Test
    fun updaterFindsTheLatestReleaseFromWhereGitHubSendsItOn() {
        val u = com.saicmotor.media.update.Updater
        val before = u.releases
        try {
            val site = gitHubSendingOn(
                "/Someone/App/releases/latest" to "/Someone/App/releases/tag/v3.4.5",
                "/Someone/Empty/releases/latest" to "/Someone/Empty/releases",        // nothing released: the list
                "/Old/Name/releases/latest" to "/Someone/App/releases/latest")        // the repository was renamed
            u.releases = "$site/Someone/App/releases"
            val latest = u.fetchLatest()
            assertEquals("3.4.5", latest.version)
            assertEquals("$site/Someone/App/releases/download/v3.4.5/VibeMediaPlayer-3.4.5-MG4-platform-signed.apk", latest.apkUrl)
            u.releases = "$site/Old/Name/releases"
            assertEquals("followed to its new name", "3.4.5", u.fetchLatest().version)
            u.releases = "$site/Someone/Empty/releases"
            assertTrue("nothing released", try { u.fetchLatest(); false } catch (_: java.io.FileNotFoundException) { true })
            u.releases = "$site/No/Such/releases"
            assertTrue("no such repository", try { u.fetchLatest(); false } catch (_: java.io.FileNotFoundException) { true })
        } finally {
            u.releases = before
        }
    }

    /**
     * A newer version found isn't installed until the driver says so: the
     * check says it's there and asks; only Install downloads it.  Not now
     * leaves it, and nothing's downloaded.
     */
    @Test
    fun updaterAsksBeforeInstallingANewerVersion() {
        val u = com.saicmotor.media.update.Updater
        val before = u.releases
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
        fun waitFor(what: String, ok: (com.saicmotor.media.update.Updater.Status) -> Boolean): com.saicmotor.media.update.Updater.Status {
            val until = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < until && !ok(u.status.value)) Thread.sleep(20)
            assertTrue("$what: ${u.status.value}", ok(u.status.value))
            return u.status.value
        }
        fun downloads() = asked.count { "/download/" in it && it.endsWith(".apk") }
        try {
            val installed = app.packageManager.getPackageInfo(app.packageName, 0).versionName
            val site = gitHubSendingOn("/Someone/App/releases/latest" to "/Someone/App/releases/tag/v99.0", asked = asked,
                files = mapOf("/Someone/App/releases/download/v99.0/changes.txt" to """
                    ## 99.0
                    - Plays faster.
                    ## 98.0
                    - Plays louder.
                    - Plays longer.
                    ## $installed
                    - What's installed already.
                    ## 1.0
                    - Long ago.
                    """.trimIndent()))
            u.releases = "$site/Someone/App/releases"

            u.check(app)
            val found = waitFor("a newer version is found") { it is com.saicmotor.media.update.Updater.Status.Available }
                as com.saicmotor.media.update.Updater.Status.Available
            assertEquals("99.0", found.version)
            assertEquals("what's new since the version installed, newest first", listOf(
                com.saicmotor.media.update.Updater.Change("99.0", listOf("- Plays faster.")),
                com.saicmotor.media.update.Updater.Change("98.0", listOf("- Plays louder.", "- Plays longer."))), found.changes)
            Thread.sleep(300)
            assertEquals("and only asked about, not downloaded", 0, downloads())

            u.notNow()
            assertEquals(com.saicmotor.media.update.Updater.Status.Idle, u.status.value)
            u.install(app)
            Thread.sleep(300)
            assertEquals("turned down: Install does nothing until it's found again", 0, downloads())
            assertEquals(com.saicmotor.media.update.Updater.Status.Idle, u.status.value)

            u.check(app)
            waitFor("found again") { it is com.saicmotor.media.update.Updater.Status.Available }
            u.install(app)
            // (This made-up GitHub has no file to download.)
            waitFor("Install downloads it") { it is com.saicmotor.media.update.Updater.Status.Failed }
            assertEquals(1, downloads())
            assertTrue(asked.last().endsWith("/Someone/App/releases/download/v99.0/VibeMediaPlayer-99.0-MG4-platform-signed.apk"))
        } finally {
            u.releases = before
            u.post(com.saicmotor.media.update.Updater.Status.Idle)
        }
    }

    /** What's new is read from the release's changes.txt: full releases newer than the one installed, up to the one offered. */
    @Test
    fun updaterReadsWhatsNew() {
        val u = com.saicmotor.media.update.Updater
        val text = """
            ## 2.1
            - Two-one.

            ## 2.1-pre1
            - A test build.
            ## 2.0.10
            - Two-oh-ten, first.
              Two-oh-ten, second.
            ## 2.0.9
            - Installed.
            ## 2.0.8
            - Older.
            """.trimIndent()
        assertEquals(listOf(
            com.saicmotor.media.update.Updater.Change("2.1", listOf("- Two-one.")),
            com.saicmotor.media.update.Updater.Change("2.0.10", listOf("- Two-oh-ten, first.", "Two-oh-ten, second."))),
            u.changesBetween(text, installed = "2.0.9", latest = "2.1"))
        assertEquals("a test build of the version offered is installed", listOf(com.saicmotor.media.update.Updater.Change("2.1", listOf("- Two-one."))),
            u.changesBetween(text, installed = "2.1-pre1", latest = "2.1"))
        assertEquals("nothing past the version offered", listOf("2.0.10"),
            u.changesBetween(text, installed = "2.0.9", latest = "2.0.10").map { it.version })
        assertEquals("not a list of changes", emptyList<Any>(), u.changesBetween("<html>Not Found</html>", "2.0.9", "2.1"))
        val many = (30 downTo 1).joinToString("\n") { "## 3.$it\n- Change $it." }
        assertEquals("only so many", 8, u.changesBetween(many, installed = "3.0", latest = "3.30").size)
    }

    @Test
    fun updaterReadsTheLatestReleaseAndComparesVersions() {
        // GitHub sends "the latest release" on to that release's page: its address says which it is.
        val u = com.saicmotor.media.update.Updater
        val r = u.latestFrom("https://github.com/${u.REPO}/releases/tag/v2.0.10")!!
        assertEquals("2.0.10", r.version)
        assertEquals("https://github.com/${u.REPO}/releases/download/v2.0.10/VibeMediaPlayer-2.0.10-MG4-platform-signed.apk", r.apkUrl)
        assertEquals("2.1", u.latestFrom("https://github.com/${u.REPO}/releases/tag/2.1/")!!.version)
        assertEquals("nothing published: sent to the list of releases", null, u.latestFrom("https://github.com/${u.REPO}/releases"))
        assertEquals("not a tag", null, u.latestFrom("https://github.com/${u.REPO}/releases/tag/../../x"))

        assertTrue(u.isNewer("2.0.10", "2.0.9"))
        assertTrue(u.isNewer("2.1", "2.0.9"))
        assertTrue(u.isNewer("3.0.0", "2.9.99"))
        assertFalse(u.isNewer("2.0.9", "2.0.9"))
        assertFalse(u.isNewer("2.0.9", "2.0.10"))
        assertFalse(u.isNewer("2.0", "2.0.0"))
        // A test build (a pre-release) comes before its version, and is replaced by it.
        assertTrue(u.isNewer("2.0.10", "2.0.10-pre1"))
        assertTrue(u.isNewer("2.0.10-pre2", "2.0.10-pre1"))
        assertTrue(u.isNewer("2.0.10-pre1", "2.0.9"))
        assertFalse(u.isNewer("2.0.10-pre1", "2.0.10"))
        assertFalse(u.isNewer("2.0.10-pre1", "2.0.10-pre1"))
        assertFalse("the latest release while a test build is installed", u.isNewer("2.0.9", "2.0.10-pre1"))
        assertEquals("2.0.10-pre1", u.latestFrom("https://github.com/${u.REPO}/releases/tag/v2.0.10-pre1")!!.version)
    }

    @Test
    fun afterAnUpdateTheAppComesBackOnlyIfTheUpdaterDidIt() {
        val receiver = com.saicmotor.media.boot.BootReceiver()
        val replaced = Intent(Intent.ACTION_MY_PACKAGE_REPLACED)
        val shadowApp = shadowOf(app)

        // Installed some other way (e.g. adb): nothing happens.
        receiver.onReceive(app, replaced)
        assertEquals(null, shadowApp.nextStartedActivity)

        // Installed by "Check for updates" while music was playing.
        com.saicmotor.media.data.Storage.prefs(app, "update").edit()
            .putLong("installing_at", System.currentTimeMillis() - 20_000)
            .putBoolean("was_playing", true).commit()
        receiver.onReceive(app, replaced)
        assertEquals("com.saicmotor.media.ui.activity.MainActivity", shadowApp.nextStartedActivity?.component?.className)
        assertEquals(MediaService.ACTION_RESUME_AFTER_UPDATE, shadowApp.nextStartedService?.action)
        // …once.
        receiver.onReceive(app, replaced)
        assertEquals(null, shadowApp.nextStartedActivity)
    }

    @Test
    fun playingCarriesOnAfterAnUpdate() {
        savePlayingState()
        val s = service()
        s.onStartCommand(Intent(app, MediaService::class.java).setAction(MediaService.ACTION_RESUME_AFTER_UPDATE), 0, 1)
        waitFor { s.player().mediaItemCount > 0 && s.player().playWhenReady }
        assertEquals(8, s.player().mediaItemCount)
        assertEquals(3, s.player().currentMediaItemIndex)
        assertTrue(s.player().playWhenReady)
    }

    private fun wheelKey(code: Int, down: Boolean, longPress: Boolean = false) {
        app.sendBroadcast(Intent("com.saic.keyevent.hardkey.report")
            .putExtra("android.intent.extra.hardkey.keycode", code)
            .putExtra("android.intent.extra.hardkey.down", down)
            .putExtra("android.intent.extra.hardkey.longpress", longPress))
        looper.idle()
    }

    @Test
    fun wheelKeyTheLauncherIgnoresAfterStarIsDoneHere() {
        savePlayingState()
        val s = service()
        s.restoredByLauncher(CommandParcelable.SWITCH_SOURCE_ONLY_PAUSE)
        s.call("userPause")
        assertFalse(s.player().playWhenReady)

        // A centre press on its own: the launcher acts on it (it isn't here), so we don't.
        wheelKey(301, true); wheelKey(301, false)
        idle(700)
        assertFalse("left to the launcher", s.player().playWhenReady)

        // STAR (its release never comes), then centre: the launcher ignores
        // that one, so the app plays.
        wheelKey(17, true)
        wheelKey(301, true); wheelKey(301, false)
        idle(700)
        assertTrue("played by the app", s.player().playWhenReady)

        // The launcher counts afresh after that: the next press is its own again.
        wheelKey(301, true); wheelKey(301, false)
        idle(700)
        assertTrue(s.player().playWhenReady)
    }

    /** Stands in for YouTube: another app with its own player. */
    private class FakeOtherPlayer(var playing: Boolean = true) : MediaService.OtherPlayer {
        val calls = mutableListOf<String>()
        override val packageName = "org.smarttube.stable"
        override val isPlaying get() = playing
        override fun play()  { calls += "play";  playing = true }
        override fun pause() { calls += "pause"; playing = false }
    }

    @Test
    fun centreKeyControlsTheAppBeingWatchedThenTheMusicOnceItsClosed() {
        savePlayingState()
        val s = service()
        s.restoredByLauncher(CommandParcelable.SWITCH_SOURCE_ONLY_PAUSE)
        s.call("userPause")
        val youtube = FakeOtherPlayer()
        s.otherPlayerForTest = youtube
        idle(1_000)

        // Back (STAR), then centre: the launcher ignores it, the app passes it to YouTube.
        wheelKey(17, true); wheelKey(301, true); wheelKey(301, false)
        idle(700)
        assertEquals(listOf("pause"), youtube.calls)
        wheelKey(17, true); wheelKey(301, true); wheelKey(301, false)
        idle(700)
        assertEquals(listOf("pause", "play"), youtube.calls)
        assertFalse("the music stays paused", s.player().playWhenReady)

        // YouTube closed: the centre key is the music's again.
        s.otherPlayerForTest = null
        wheelKey(17, true); wheelKey(301, true); wheelKey(301, false)
        idle(700)
        assertTrue(s.player().playWhenReady)
    }

    @Test
    fun skipKeysLeaveThePausedQueueAloneWhileAnotherAppIsWatched() {
        savePlayingState()
        val s = service()
        s.restoredByLauncher(CommandParcelable.SWITCH_SOURCE_ONLY_PAUSE)
        s.call("userPause")
        s.otherPlayerForTest = FakeOtherPlayer()
        idle(1_000)
        val index = s.player().currentMediaItemIndex
        wheelKey(17, true); wheelKey(300, true); wheelKey(300, false)
        idle(700)
        assertEquals(index, s.player().currentMediaItemIndex)
        assertFalse(s.player().playWhenReady)
    }

    @Test
    fun wheelKeyAfterStarIsLeftAloneIfTheLauncherActs() {
        savePlayingState()
        val s = service()
        s.restoredByLauncher(CommandParcelable.SWITCH_SOURCE_ONLY_PAUSE)
        wheelKey(17, true)
        wheelKey(300, true); wheelKey(300, false)
        // The launcher skipped after all (a command arrives in time).
        s.onStartCommand(launcherCommand(CommandParcelable.SWITCH_SOURCE_ONLY_PLAY), 0, 1)
        val index = s.player().currentMediaItemIndex
        idle(700)
        assertEquals("not skipped twice", index, s.player().currentMediaItemIndex)
    }

    /**
     * After an update the launcher still sends the wheel's keys to the old
     * version's session, which is gone: it connects to the app once, as it
     * starts (1.0.24-pre11 in the car: "next" did nothing).  The app does
     * them, while the music has the speakers, until the launcher connects.
     */
    @Test
    fun wheelKeysStillWorkAfterAnUpdate() {
        MediaService.launcherConnected = false
        savePlayingState()
        val s = service()
        s.onStartCommand(Intent(app, MediaService::class.java).setAction(MediaService.ACTION_RESUME_AFTER_UPDATE), 0, 1)
        waitFor { s.player().mediaItemCount > 0 && s.player().playWhenReady }
        val index = s.player().currentMediaItemIndex

        wheelKey(300, true); wheelKey(300, false)
        idle(700)
        assertEquals("skipped by the app", index + 1, s.player().currentMediaItemIndex)
        wheelKey(301, true); wheelKey(301, false)
        idle(700)
        assertFalse("paused by the app", s.player().playWhenReady)
        wheelKey(301, true); wheelKey(301, false)
        idle(700)
        assertTrue("played by the app", s.player().playWhenReady)

        // The launcher starting again connects to its browse services: the keys are its own.
        Robolectric.buildService(com.saicmotor.media.mbs.Usb1MediaBrowserService::class.java).get()
            .onGetRoot("com.saicmotor.launcher", 1000, null)
        wheelKey(301, true); wheelKey(301, false)
        idle(700)
        assertTrue("left to the launcher", s.player().playWhenReady)
    }

    /** The radio takes the speakers after an update: the wheel's keys are its, not the music's. */
    @Test
    fun wheelKeysAfterAnUpdateAreLeftAloneOnceAnotherAppHasTheSpeakers() {
        MediaService.launcherConnected = false
        savePlayingState()
        val s = service()
        s.onStartCommand(Intent(app, MediaService::class.java).setAction(MediaService.ACTION_RESUME_AFTER_UPDATE), 0, 1)
        waitFor { s.player().mediaItemCount > 0 && s.player().playWhenReady }
        val focus = MediaService::class.java.getDeclaredField("mediaFocusListener").apply { isAccessible = true }
            .get(s) as android.media.AudioManager.OnAudioFocusChangeListener
        focus.onAudioFocusChange(android.media.AudioManager.AUDIOFOCUS_LOSS)
        looper.idle()
        val index = s.player().currentMediaItemIndex

        wheelKey(301, true); wheelKey(301, false)
        wheelKey(300, true); wheelKey(300, false)
        idle(700)
        assertFalse("still paused under the radio", s.player().playWhenReady)
        assertEquals("not skipped", index, s.player().currentMediaItemIndex)
    }

    // MG4Dash

    private val audioManager get() = app.getSystemService(android.media.AudioManager::class.java)

    private fun mg4DashRuns(yes: Boolean) {
        val mg4Dash = android.app.ActivityManager.RunningAppProcessInfo("app.mg4dash", 4321, arrayOf("app.mg4dash"))
        shadowOf(app.getSystemService(android.app.ActivityManager::class.java))
            .setProcesses(if (yes) listOf(mg4Dash) else emptyList())
    }

    private fun <T> MediaService.field(name: String): T {
        @Suppress("UNCHECKED_CAST")
        return MediaService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this) as T
    }

    /** The AudioManager that has the speakers, and what its last request was told to call. */
    private fun MediaService.speakersAskedThrough(): android.media.AudioManager = field("mediaFocusAudio")
    private fun android.media.AudioManager.lastListener() = shadowOf(this).lastAudioFocusRequest.listener

    /** The name Android is given with a request (what MG4Dash hears). */
    private fun android.media.AudioManager.nameGiven(): String {
        val context = android.media.AudioManager::class.java.getDeclaredMethod("getContext")
            .apply { isAccessible = true }.invoke(this) as android.content.Context
        return android.content.Context::class.java.getMethod("getOpPackageName").invoke(context) as String
    }

    /**
     * MG4Dash takes the app's own name for the car's USB player, and puts the
     * radio on when there's no USB stick (1.0.24).  So with MG4Dash running
     * the speakers are asked for a second time, under a name it leaves alone.
     * The first request losing them to the second doesn't pause the music;
     * the radio taking them does, and playing again asks under both again.
     */
    @Test
    fun mg4DashHearsASecondName() {
        mg4DashRuns(true)
        savePlayingState()
        val s = service()
        s.restoredByLauncher()
        val own = audioManager.lastListener()
        assertEquals("the launcher's told our own name first", s.field<Any>("mediaFocusListener"), own)
        assertEquals(app.packageName, audioManager.nameGiven())
        val second = s.speakersAskedThrough()
        assertEquals("then MG4Dash another", "android", second.nameGiven())

        own.onAudioFocusChange(android.media.AudioManager.AUDIOFOCUS_LOSS)
        looper.idle()
        assertTrue("still playing: it went to ourselves", s.player().playWhenReady)
        second.lastListener().onAudioFocusChange(android.media.AudioManager.AUDIOFOCUS_LOSS)
        looper.idle()
        assertFalse("the radio took them", s.player().playWhenReady)

        val before = second.lastListener()
        s.onStartCommand(launcherCommand(CommandParcelable.SWITCH_SOURCE_ONLY), 0, 1)
        looper.idle()
        assertTrue("played again", s.player().playWhenReady)
        assertTrue("asked under the second name again", second.lastListener() !== before)
    }

    /** MG4Dash starting (or restarting) while the music plays hears the second name then. */
    @Test
    fun mg4DashStartingLaterHearsTheSecondNameToo() {
        mg4DashRuns(false)
        savePlayingState()
        val s = service()
        s.restoredByLauncher()
        assertEquals("without MG4Dash, only our own name", app.packageName, s.speakersAskedThrough().nameGiven())

        mg4DashRuns(true)
        val browse = Robolectric.buildService(com.saicmotor.media.mbs.Usb1MediaBrowserService::class.java).get()
        assertNotNull(browse.onGetRoot("app.mg4dash", 1000, null))
        val second = s.speakersAskedThrough()
        assertEquals("android", second.nameGiven())

        val before = second.lastListener()
        browse.onGetRoot("app.mg4dash", 1000, null)
        assertTrue("restarted: asked again", second.lastListener() !== before)
        before.onAudioFocusChange(android.media.AudioManager.AUDIOFOCUS_LOSS)
        looper.idle()
        assertTrue("the old request losing them changes nothing", s.player().playWhenReady)
    }

    /** MG4Dash connecting while the music hasn't the speakers (the radio has) doesn't take them. */
    @Test
    fun mg4DashConnectingLeavesTheRadioAlone() {
        mg4DashRuns(true)
        savePlayingState()
        val s = service()
        s.restoredByLauncher()
        val second = s.speakersAskedThrough()
        val last = second.lastListener()
        last.onAudioFocusChange(android.media.AudioManager.AUDIOFOCUS_LOSS)
        Robolectric.buildService(com.saicmotor.media.mbs.Usb1MediaBrowserService::class.java).get()
            .onGetRoot("app.mg4dash", 1000, null)
        looper.idle()
        assertTrue("didn't ask", second.lastListener() === last)
        assertFalse(s.player().playWhenReady)
    }
    /** The first volume press after STAR: the launcher drops it, so the app turns the volume itself. */
    @Test
    fun volumeKeyTheLauncherIgnoresAfterStarIsDoneHere() {
        val s = service()
        val steps = java.util.Collections.synchronizedList(mutableListOf<String>())
        s.volumeStepperForTest = com.saicmotor.media.service.VolumeStepper { up ->
            steps += if (up) "up" else "down"; true
        }
        idle(1_000)

        // A press on its own is the launcher's.
        wheelKey(297, true); wheelKey(297, false)
        idle(400)
        assertEquals(emptyList<String>(), steps.toList())

        // STAR (its release never comes), then volume down: the launcher drops it.
        wheelKey(17, true); wheelKey(298, true); wheelKey(298, false)
        idle(400)
        waitFor { steps.isNotEmpty() }
        assertEquals(listOf("down"), steps.toList())

        // The launcher counts afresh after that: the next press is its own again.
        wheelKey(297, true); wheelKey(297, false)
        idle(400)
        assertEquals(listOf("down"), steps.toList())

        // STAR, then up, but the car's volume changed anyway (the launcher did
        // act): not turned up twice.
        wheelKey(17, true); wheelKey(297, true); wheelKey(297, false)
        app.contentResolver.notifyChange(
            android.net.Uri.parse("content://settings/global/android.car.VOLUME_GROUP/0"), null)
        idle(400)
        assertEquals(listOf("down"), steps.toList())

        // STAR, then a volume key held down: the launcher still handles that.
        wheelKey(17, true); wheelKey(297, true); wheelKey(297, true, longPress = true); wheelKey(297, false)
        idle(400)
        assertEquals(listOf("down"), steps.toList())

        // And another short one after STAR: up.
        wheelKey(17, true); wheelKey(297, true); wheelKey(297, false)
        idle(400)
        waitFor { steps.size == 2 }
        assertEquals(listOf("down", "up"), steps.toList())
    }

    /** An Ogg page (Ogg's checksum isn't checked by the player, so it's left at 0). */
    private fun oggPage(type: Int, granule: Long, seq: Int, packet: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val head = java.nio.ByteBuffer.allocate(27).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        head.put("OggS".toByteArray()).put(0).put(type.toByte()).putLong(granule)
            .putInt(0x1234).putInt(seq).putInt(0).put(1.toByte())
        out.write(head.array()); out.write(packet.size); out.write(packet)
        return out.toByteArray()
    }

    /**
     * A song still streaming (transcoded: no length) gets its duration from
     * the server's metadata, so a dropped connection carries on where it was
     * instead of restarting the song (ExoPlayer restarts streams it can't
     * tell the duration of, taking them for live radio).
     */
    /** A short Ogg Opus stream, as Navidrome sends the car (transcoded). */
    private fun opusStream(): ByteArray {
        val le = { n: Int -> java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(n).array() }
        val opusHead = "OpusHead".toByteArray() + byteArrayOf(1, 2, 0x38, 0x01) + le(48_000) + byteArrayOf(0, 0, 0)
        val opusTags = "OpusTags".toByteArray() + le(4) + "test".toByteArray() + le(0)
        val audio = ByteArray(40) { if (it == 0) 0xFC.toByte() else 0 }
        return oggPage(2, 0, 0, opusHead) + oggPage(0, 0, 1, opusTags) +
            (0 until 5).fold(ByteArray(0)) { acc, i -> acc + oggPage(0, 960L * (i + 1), 2 + i, audio) }
    }

    @Test
    fun streamingSongKnowsItsLength() {
        val stream = opusStream()

        fun durationSeen(factory: androidx.media3.extractor.ExtractorsFactory): Long? {
            val source = androidx.media3.datasource.ByteArrayDataSource(stream)
            val uri = android.net.Uri.parse("https://music.example.com/rest/stream?id=s1")
            source.open(androidx.media3.datasource.DataSpec(uri))
            // Length unknown, as for a transcoded stream.
            val input = androidx.media3.extractor.DefaultExtractorInput(source, 0, androidx.media3.common.C.LENGTH_UNSET.toLong())
            val extractor = factory.createExtractors(uri, emptyMap()).first { input.resetPeekPosition(); it.sniff(input) }
            input.resetPeekPosition()
            var seen: Long? = null
            extractor.init(object : androidx.media3.extractor.ExtractorOutput {
                override fun track(id: Int, type: Int) = androidx.media3.extractor.DummyTrackOutput()
                override fun endTracks() {}
                override fun seekMap(seekMap: androidx.media3.extractor.SeekMap) { seen = seekMap.durationUs }
            })
            val position = androidx.media3.extractor.PositionHolder()
            repeat(50) {
                if (seen == null && extractor.read(input, position) == androidx.media3.extractor.Extractor.RESULT_END_OF_INPUT) return seen
            }
            return seen
        }

        assertEquals("on its own, the player can't tell how long the stream is",
            androidx.media3.common.C.TIME_UNSET, durationSeen(androidx.media3.extractor.DefaultExtractorsFactory()))
        assertEquals("with the song's length from the server", 237_000_000L,
            durationSeen(com.saicmotor.media.service.KnownDurationExtractors(237_000_000L)))
    }

    /**
     * The player itself: a song streaming from the server (no length, like a
     * transcoded one) gets its length from the song's details, isn't taken
     * for live radio, starts from its beginning (not part-way: it isn't on
     * disk), and holding a skip key doesn't start it over or skip past what
     * has come.
     */
    @Test
    fun streamingSongIsNotLiveRadioAndIsntSkippedPastWhatsCome() {
        val stream = opusStream()
        val server = java.net.ServerSocket(0, 20, java.net.InetAddress.getByName("127.0.0.1"))
        Thread {
            try {
                while (true) {
                    val socket = server.accept()
                    Thread {
                        socket.use {
                            val reader = it.getInputStream().bufferedReader()
                            val request = reader.readLine().orEmpty()
                            var line = reader.readLine()
                            while (!line.isNullOrEmpty()) line = reader.readLine()
                            val out = it.getOutputStream()
                            if (request.contains("/rest/stream")) {
                                // No Content-Length: the connection closing ends it:
                                // and it's kept open, the song still on its way.
                                out.write("HTTP/1.1 200 OK\r\nContent-Type: audio/ogg\r\nConnection: close\r\n\r\n".toByteArray())
                                out.write(stream, 0, stream.size / 2)
                                out.flush()
                                Thread.sleep(60_000)
                            } else {
                                val body = """{"subsonic-response":{"status":"ok","version":"1.16.1"}}""".toByteArray()
                                out.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                out.write(body)
                            }
                            out.flush()
                        }
                    }.start()
                }
            } catch (_: Exception) {}
        }.apply { isDaemon = true; start() }
        SubsonicSettings.save(app, SubsonicSettings.Config("http://127.0.0.1:${server.localPort}", "me", "secret"))
        savePlayingState()
        val s = service()
        s.restoredByLauncher(CommandParcelable.SWITCH_SOURCE_ONLY_PLAY)
        val p = s.player()
        waitFor { p.duration != androidx.media3.common.C.TIME_UNSET }
        assertEquals("the song's length, from its details", 200_000L, p.duration)
        assertFalse("not taken for live radio", p.isCurrentMediaItemLive)
        assertTrue("taken as a stream", com.saicmotor.media.service.StreamedSongs.contains(p.currentMediaItem?.mediaId))
        assertTrue("from its beginning: ${p.currentPosition}", p.currentPosition < 5_000)
        val before = p.currentPosition
        assertFalse("fast forward refused: it hasn't come that far", s.call("seekBy", 10_000L) as Boolean)
        assertTrue("not started over or moved", p.currentPosition in before until before + 2_000)
        server.close()
    }

    private fun sessionCallback(s: MediaService) =
        Class.forName("com.saicmotor.media.service.MediaService\$SessionCallback")
            .getDeclaredConstructor(MediaService::class.java).apply { isAccessible = true }
            .newInstance(s) as android.support.v4.media.session.MediaSessionCompat.Callback

    /** Quick presses of the centre key: the launcher's "play" (which waits a moment) doesn't undo a pause after it. */
    @Test
    fun quickPlayThenPauseStaysPaused() {
        savePlayingState()
        val s = service()
        s.restoredByLauncher(CommandParcelable.SWITCH_SOURCE_ONLY_PAUSE)
        s.call("userPause")
        idle(1_500)
        val launcher = sessionCallback(s)
        s.callerForTest = "com.saicmotor.launcher"

        launcher.onPlay(); idle(100); launcher.onPause(); idle(500)
        assertFalse("the later pause wins", s.player().playWhenReady)
        launcher.onPlay(); idle(400)
        assertTrue("a play on its own plays", s.player().playWhenReady)

        // Just paused, so the sound still going is the music's own, fading out:
        // not another app playing.
        shadowOf(app.getSystemService(android.media.AudioManager::class.java)).setIsMusicActive(true)
        launcher.onPause(); idle(100); launcher.onPlay(); idle(400)
        assertTrue("plays again", s.player().playWhenReady)
        // Long after the pause, sound is another app's: it keeps the music quiet.
        launcher.onPause(); idle(1_500); launcher.onPlay(); idle(400)
        assertFalse(s.player().playWhenReady)
        s.callerForTest = null
    }

    /**
     * The launcher's "play" for the centre key is acted on at once (it decides
     * play or pause by the state it sees, so a quick second press then pauses),
     * and a volume press just after a pause doesn't play.  (LauncherWheelTest
     * does the same with the launcher's own code.)
     */
    @Test
    fun centreKeyPlaysAtOnceAndVolumeAfterAPauseDoesnt() {
        savePlayingState()
        val s = service()
        s.restoredByLauncher(CommandParcelable.SWITCH_SOURCE_ONLY_PAUSE)
        s.call("userPause")
        idle(1_500)
        val launcher = sessionCallback(s)
        s.callerForTest = "com.saicmotor.launcher"

        // Centre key: reported as it's pressed; the launcher acts when it's let go.
        wheelKey(301, true); idle(100); wheelKey(301, false)
        launcher.onPlay(); looper.idle()
        assertTrue("playing at once", s.player().playWhenReady)
        // A second press: the launcher sees it playing and pauses.
        idle(100); wheelKey(301, true); idle(100); wheelKey(301, false)
        launcher.onPause(); idle(500)
        assertFalse(s.player().playWhenReady)

        // Volume up 150 ms later: the launcher sends "play" with it.
        idle(150); wheelKey(297, true); idle(100); wheelKey(297, false)
        launcher.onPlay(); idle(500)
        assertFalse("still paused", s.player().playWhenReady)
        s.callerForTest = null
    }

    /**
     * Quick taps on the launcher's play/pause button (no key reports with
     * them): it sends "play" each time while the music still shows paused, so
     * the second is the pause.  (LauncherWheelTest does it with the launcher's code.)
     */
    @Test
    fun quickTapsOfTheLaunchersButtonEachCount() {
        savePlayingState()
        val s = service()
        s.restoredByLauncher(CommandParcelable.SWITCH_SOURCE_ONLY_PAUSE)
        s.call("userPause")
        idle(1_500)
        val launcher = sessionCallback(s)
        s.callerForTest = "com.saicmotor.launcher"
        launcher.onPlay(); idle(150); launcher.onPlay(); idle(500)
        assertFalse("played then paused", s.player().playWhenReady)
        launcher.onPlay(); idle(500)
        assertTrue("a tap on its own plays", s.player().playWhenReady)
        s.callerForTest = null
    }

    /** Navidrome too busy for a cover ("429"): asked again a moment later, then given up on. */
    @Test
    fun busyCoverRequestsAreAskedAgain() {
        val server = java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val replies = java.util.concurrent.LinkedBlockingQueue(listOf(429, 429, 200, 429, 429, 429))
        val hits = java.util.concurrent.atomic.AtomicInteger()
        Thread {
            try {
                while (true) server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    var line = reader.readLine()
                    while (!line.isNullOrEmpty()) line = reader.readLine()
                    hits.incrementAndGet()
                    val code = replies.poll() ?: 200
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 $code X\r\nContent-Length: 1\r\nConnection: close\r\n\r\nx".toByteArray())
                        flush()
                    }
                }
            } catch (_: Exception) {}
        }.apply { isDaemon = true; start() }
        val client = okhttp3.OkHttpClient.Builder()
            .addInterceptor(com.saicmotor.media.data.RetryWhenBusy(listOf(10L, 10L))).build()
        fun get() = client.newCall(okhttp3.Request.Builder()
            .url("http://127.0.0.1:${server.localPort}/rest/getCoverArt?id=al-1").build()).execute()
        get().use { assertEquals(200, it.code) }
        assertEquals("busy twice, then the cover", 3, hits.get())
        get().use { assertEquals("still busy after two more tries: given up", 429, it.code) }
        assertEquals(6, hits.get())
        server.close()
    }

    /** The calls that turn the car's volume: the same ones the launcher makes (from the firmware). */
    @Test
    fun carVolumeCallsTheCarAdapterServiceLikeTheLauncher() {
        val calls = mutableListOf<String>()
        val audio = object : android.os.Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface("com.saicmotor.carapi.audio.ICarAudioService")
                calls += "audio $code ${data.readInt()}"
                reply?.writeNoException()
                return true
            }
        }
        val adapter = object : android.os.Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface("com.saicmotor.carapi.ICarAdapterService")
                calls += "adapter $code ${data.readInt()}"
                reply?.writeNoException()
                reply?.writeStrongBinder(audio)
                return true
            }
        }
        shadowOf(app).setComponentNameAndServiceForBindServiceForIntent(
            Intent("com.saicmotor.caradapter.CarAdapterService").setPackage("com.saicmotor.caradapter"),
            ComponentName("com.saicmotor.caradapter", "com.saicmotor.caradapter.service.CarAdapterService"),
            adapter)
        val volume = com.saicmotor.media.service.CarVolume(app)
        assertFalse("not connected yet", volume.step(true))
        volume.connect()
        looper.idle()
        assertTrue(volume.step(true))
        assertTrue(volume.step(false))
        // queryClient(10) once, then ICarAudioService.volumeUp / volumeDown with the hard-key flag.
        assertEquals(listOf("adapter 1 10", "audio 42 1024", "audio 43 1024"), calls)
        volume.disconnect()
        assertFalse(volume.step(true))
    }

    @Test
    fun skipKeysPressSkipsHoldSeeksAndPreviousRestartsTheSong() {
        savePlayingState()
        val s = service()
        s.onDiskForTest = { true }         // (a song that isn't, and hasn't loaded, can't be skipped ahead in)
        s.restoredByLauncher()
        val p = s.player()
        val handle = { e: KeyEvent -> s.call("handleMediaKey", e); idle(1) }

        // Short press of next: next song.
        var t = SystemClock.uptimeMillis()
        handle(key(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_DOWN, t, t))
        idle(150)
        handle(key(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_UP, t, t + 150))
        assertEquals("sub:s4", p.currentMediaItem?.mediaId)

        // Hold next for ~1.7 s: fast forward 5 s every half second, then stop.
        t = SystemClock.uptimeMillis()
        handle(key(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_DOWN, t, t))
        idle(1_700)
        val held = p.currentPosition
        handle(key(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_UP, t, t + 1_700))
        idle(2_000)
        assertEquals("still the same song", "sub:s4", p.currentMediaItem?.mediaId)
        assertTrue("fast-forwarded ($held ms)", held >= 15_000)
        assertEquals("stopped when let go", held, p.currentPosition)
        println("held next for 1.7 s → ${held / 1000} s in")

        // Press and release arriving together, but held 1 s: one 10 s jump.
        t = SystemClock.uptimeMillis()
        handle(key(KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.ACTION_UP, t - 1_000, t))
        assertEquals(held - 10_000, p.currentPosition)

        // Previous, well into the song: back to its start.
        t = SystemClock.uptimeMillis()
        handle(key(KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.ACTION_DOWN, t, t))
        handle(key(KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.ACTION_UP, t, t + 100))
        assertEquals("sub:s4", p.currentMediaItem?.mediaId)
        assertEquals(0L, p.currentPosition)
        // Previous again, at the start: the song before.
        t = SystemClock.uptimeMillis()
        handle(key(KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.ACTION_DOWN, t, t))
        handle(key(KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.ACTION_UP, t, t + 100))
        assertEquals("sub:s3", p.currentMediaItem?.mediaId)
        println("skip / hold / previous: OK")
    }

    @Test
    fun launcherFastForwardRunsUntilStopped() {
        savePlayingState()
        val s = service()
        s.onDiskForTest = { true }         // (a song that isn't, and hasn't loaded, can't be skipped ahead in)
        s.restoredByLauncher()
        val p = s.player()
        val start = p.currentPosition
        s.call("startFastSeek", true)      // what onFastForward does
        idle(1_200)
        s.call("handleCustomAction", MediaService.ACTION_STOP_FAST_FORWARD, null)
        val stopped = p.currentPosition
        idle(2_000)
        assertTrue(stopped - start >= 10_000)
        assertEquals(stopped, p.currentPosition)
    }

    @Test
    fun playFromOtherAppsIsIgnoredWhileSomethingElsePlays() {
        val s = service()
        val audio = shadowOf(app.getSystemService(android.media.AudioManager::class.java))
        audio.setIsMusicActive(true)
        assertTrue("launcher's volume-key play while YouTube plays", s.call("externalPlayBlocked", "com.saicmotor.launcher") as Boolean)
        assertFalse("our own screen can always play", s.call("externalPlayBlocked", app.packageName) as Boolean)
        audio.setIsMusicActive(false)
        assertFalse(s.call("externalPlayBlocked", "com.saicmotor.launcher") as Boolean)
    }

    @Test
    fun repeatStaysOffAndTheQueueIsSaved() {
        savePlayingState()
        val s = service()
        s.restoredByLauncher()
        val p = s.player()
        p.repeatMode = androidx.media3.common.Player.REPEAT_MODE_ALL
        idle(10)
        assertEquals(androidx.media3.common.Player.REPEAT_MODE_OFF, p.repeatMode)
        // Skip on, and the saved queue follows.
        p.seekToNextMediaItem()
        idle(1_500)
        val snapshot = ResumeStore(app).loadSnapshot()
        assertEquals(8, snapshot.size)
        assertNotNull(snapshot.firstOrNull { it.mediaId == "sub:s4" })
        assertEquals(200_000L, snapshot[0].durationMs)
    }

    // Carrying on after stopping unexpectedly

    /** Playing, some minutes into a drive (well past start-up). */
    private fun playingMidDrive(): MediaService {
        savePlayingState()
        val s = service()
        s.restoredByLauncher()
        idle(6 * 60_000)
        assertTrue(s.player().playWhenReady)
        assertNotNull("noted as playing", ResumeStore(app).loadPlaying())
        return s
    }

    /**
     * The app stops without warning: gone, with what it had written down
     * left as it was.  (Stopping it is the only way to end its threads here,
     * and that takes its note away, as a crash wouldn't: it's put back.)
     */
    private fun MediaService.crash() {
        val store = ResumeStore(app)
        val note = store.loadPlaying()
        onDestroy()
        store.savePlaying(note)
    }

    /** Android starts the app again a few seconds later; nothing asks it to play. */
    private fun startedAgain(carriesOn: Boolean = true): MediaService {
        idle(3_000)
        val s = service()
        if (carriesOn) waitFor { s.player().mediaItemCount > 0 } else settle()
        idle(1_000)
        return s
    }

    /** It carries on where it was.  (It came back silent, until play was pressed.) */
    @Test
    fun musicCarriesOnAfterTheAppStopsUnexpectedly() {
        playingMidDrive().crash()
        val s = startedAgain()
        assertTrue("playing again", s.player().playWhenReady)
        assertEquals(3, s.player().currentMediaItemIndex)
        assertEquals(FROM_ITS_BEGINNING, s.player().currentPosition)
    }

    /** Paused music stays off: there's nothing to carry on. */
    @Test
    fun pausedMusicIsntCarriedOnAfterTheAppStops() {
        val first = playingMidDrive()
        sessionCallback(first).onPause()
        idle(500)
        assertEquals("no longer noted as playing", null, ResumeStore(app).loadPlaying())
        first.crash()
        assertFalse(startedAgain(carriesOn = false).player().playWhenReady)
    }

    /** Stopped on purpose (not a crash): nothing's carried on. */
    @Test
    fun stoppedOnPurposeIsntCarriedOn() {
        playingMidDrive().onDestroy()
        assertFalse(startedAgain(carriesOn = false).player().playWhenReady)
    }

    /**
     * The car switched off as the music played, and started again: that's a
     * start-up, for the launcher and the start-up setting to decide: the
     * music waits to be asked.
     */
    @Test
    fun theCarStartingAgainIsntTakenForTheAppStopping() {
        // A new run of the head unit…
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 7)
        playingMidDrive().crash()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 8)
        assertFalse("a new run of the head unit", startedAgain(carriesOn = false).player().playWhenReady)
        // …whose clock starts again (were its count not kept)…
        val store = ResumeStore(app)
        store.savePlaying(ResumeStore.Playing(SystemClock.elapsedRealtime() + 3_600_000, 8, 0))
        val second = startedAgain(carriesOn = false)
        assertFalse("last seen playing later than now", second.player().playWhenReady)
        second.onDestroy()
        // …and playing long ago isn't "just now".
        store.savePlaying(ResumeStore.Playing(SystemClock.elapsedRealtime() - 10 * 60_000, 8, 0))
        assertFalse("long ago", startedAgain(carriesOn = false).player().playWhenReady)
    }

    /** After an update the updater carries on (BootReceiver), not this. */
    @Test
    fun anUpdateIsntTakenForTheAppStopping() {
        playingMidDrive().crash()
        val store = ResumeStore(app)
        store.savePlaying(store.loadPlaying()!!.copy(version = 12345))   // noted by another version of the app
        assertFalse(startedAgain(carriesOn = false).player().playWhenReady)
    }

    /**
     * It stops again soon after carrying on: the song may be why, so the
     * next one is played; a third time, it's left paused.  After a quiet
     * while it's carried on as the first time.
     */
    @Test
    fun stoppingAgainMovesOnToTheNextSongThenLeavesItPaused() {
        playingMidDrive().crash()
        val second = startedAgain()
        assertEquals(3, second.player().currentMediaItemIndex)
        second.crash()
        val third = startedAgain()
        assertTrue("playing", third.player().playWhenReady)
        assertEquals("the next song", 4, third.player().currentMediaItemIndex)
        assertEquals("from its start", 0L, third.player().currentPosition)
        third.crash()
        val fourth = startedAgain()
        assertFalse("left paused", fourth.player().playWhenReady)
        assertEquals("with the queue back", 4, fourth.player().currentMediaItemIndex)
        // Play pressed: fine for a quarter of an hour, then it stops once more.
        sessionCallback(fourth).onPlay()
        idle(15 * 60_000)
        assertTrue(fourth.player().playWhenReady)
        fourth.crash()
        val fifth = startedAgain()
        assertTrue("carried on", fifth.player().playWhenReady)
        assertEquals(4, fifth.player().currentMediaItemIndex)
    }

    // Who may browse

    /**
     * Browsing is for the car's own apps: the launcher and the system's
     * screens, which run as the system user, as this app does: what's
     * handed out carries the Navidrome login (in the cover addresses).  Any
     * other app on the head unit is turned away.  (Anyone was let in.)
     */
    @Test
    fun onlyTheCarsOwnAppsMayBrowse() {
        val s = service()
        assertNotNull("the launcher", s.onGetRoot("com.saicmotor.launcher", 1000, null))
        assertNotNull("the same, as the head unit's second user", s.onGetRoot("com.saicmotor.launcher", 1_001_000, null))
        assertNotNull("this app", s.onGetRoot(app.packageName, android.os.Process.myUid(), null))
        assertEquals("another app", null, s.onGetRoot("org.example.player", 10_123, null))
        assertEquals("another app, second user", null, s.onGetRoot("org.example.player", 1_010_123, null))

        // The services the launcher itself connects to.
        val forLauncher = Robolectric.buildService(com.saicmotor.media.mbs.Usb1MediaBrowserService::class.java).get()
        assertNotNull("the launcher", forLauncher.onGetRoot("com.saicmotor.launcher", 1000, null))
        assertNotNull("the system's screens", forLauncher.onGetRoot("com.android.systemui", 1000, null))
        assertEquals("another app", null, forLauncher.onGetRoot("org.example.player", 10_123, null))
    }

    /**
     * Two requests for the same list at one of the launcher's browse
     * services, before the first is answered (the launcher connects to the
     * same one twice, milliseconds apart, as the car starts): both are
     * answered.  A second subscription to the same list replaced the first's
     * answer, which then never came.
     */
    @Test
    fun theLaunchersBrowseServicesAnswerEveryRequest() {
        val s = service()
        shadowOf(app).setComponentNameAndServiceForBindService(
            ComponentName(app, MediaService::class.java),
            s.onBind(Intent(androidx.media.MediaBrowserServiceCompat.SERVICE_INTERFACE)))
        shadowOf(app.packageManager).setPackagesForUid(android.os.Process.myUid(), app.packageName)
        val proxy = Robolectric.buildService(com.saicmotor.media.mbs.Usb1MediaBrowserService::class.java).create().get()
        settle()
        val connected = com.saicmotor.media.mbs.LauncherProxyService::class.java.getDeclaredField("mediaBrowser")
            .apply { isAccessible = true }.get(proxy) as android.support.v4.media.MediaBrowserCompat
        assertTrue("connected to the player", connected.isConnected)

        val makeResult = androidx.media.MediaBrowserServiceCompat.Result::class.java.getDeclaredConstructor(Any::class.java)
            .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val asks = (1..2).map { makeResult.newInstance("ask $it") as
            androidx.media.MediaBrowserServiceCompat.Result<MutableList<android.support.v4.media.MediaBrowserCompat.MediaItem>> }
        asks.forEach { proxy.onLoadChildren(MediaService.ONLINE_ROOT, it) }
        settle()
        val answered = androidx.media.MediaBrowserServiceCompat.Result::class.java.getDeclaredField("mSendResultCalled")
            .apply { isAccessible = true }
        assertEquals(listOf(true, true), asks.map { answered.getBoolean(it) })
    }

    /** The car's menus list genres as "1 album", "3 albums" (it was "1 albums"). */
    @Test
    fun genresSayHowManyAlbumsInWords() {
        val s = service()
        val genres = listOf(com.saicmotor.media.subsonic.SubsonicGenre("Jazz", 1, 9), com.saicmotor.media.subsonic.SubsonicGenre("Pop", 3, 30))
        @Suppress("UNCHECKED_CAST")
        val listed = MediaService::class.java.declaredMethods.first { it.name == "genreItems" }.apply { isAccessible = true }
            .invoke(s, genres) as List<android.support.v4.media.MediaBrowserCompat.MediaItem>
        assertEquals(listOf("1 album", "3 albums"), listed.map { it.description.subtitle.toString() })
    }

    /** The launcher's browse services say which they are in the log (they said nothing: ": connected to the player"). */
    @Test
    fun theBrowseServicesNameThemselvesInTheLog() {
        val forLauncher = Robolectric.buildService(com.saicmotor.media.mbs.Usb1MediaBrowserService::class.java).get()
        val callback = com.saicmotor.media.mbs.LauncherProxyService::class.java.getDeclaredField("connectionCallback")
            .apply { isAccessible = true }.get(forLauncher) as android.support.v4.media.MediaBrowserCompat.ConnectionCallback
        callback.onConnectionFailed()
        val said = org.robolectric.shadows.ShadowLog.getLogsForTag("CarMedia.Launcher").map { it.msg }
        assertTrue(said.toString(), "Usb1MediaBrowserService: couldn't connect to the player" in said)
    }

    /**
     * The songs handed out when browsing don't say where they're streamed
     * from (that address carries the login): the player works it out itself.
     */
    @Test
    fun songsHandedOutDontSayWhereTheyreStreamedFrom() {
        val s = service()
        val cfg = SubsonicSettings.load(app)
        val song = com.saicmotor.media.subsonic.SubsonicSong("s1", "Song 1", "Artist", "Album", 200_000L, null, "al1", "ar1")
        @Suppress("UNCHECKED_CAST")
        val handedOut = (MediaService::class.java.declaredMethods.first { it.name == "songItems" }.apply { isAccessible = true }
            .invoke(s, cfg, listOf(song)) as List<android.support.v4.media.MediaBrowserCompat.MediaItem>).single()
        val extras = handedOut.description.extras!!
        val said = extras.keySet().map { "$it=${extras.get(it)}" } + listOf("${handedOut.description.mediaUri}", "${handedOut.description.iconUri}")
        assertTrue("no stream address, user name or token: $said", said.none { "/rest/stream" in it || "u=me" in it || "&t=" in it })

        // …and the player still knows where to get it.
        val playable = MediaService::class.java.declaredMethods.first { it.name == "resolveMediaItem" && it.parameterCount == 3 }
            .apply { isAccessible = true }.invoke(s, "sub:s1", extras, null) as androidx.media3.common.MediaItem
        val from = playable.localConfiguration!!.uri.toString()
        assertTrue(from, from.startsWith("http://127.0.0.1:9/rest/stream") && "id=s1" in from)
    }

    /**
     * A widget button does what it says once: the 2x1 and 2x2 widgets
     * listen for the same buttons, and a press used to reach both (play /
     * pause twice, so nothing happened; next skipped two songs).
     */
    @Test
    fun aWidgetButtonActsOnce() {
        service()
        val manager = android.appwidget.AppWidgetManager.getInstance(app)
        val widgets = shadowOf(manager)
        val small = widgets.createWidget(com.saicmotor.media.widget.MediaWidgetProvider_2x1::class.java, com.saicmotor.media.R.layout.widget_2x1)
        val large = widgets.createWidget(com.saicmotor.media.widget.MediaWidgetProvider_2x2::class.java, com.saicmotor.media.R.layout.widget_2x2)
        com.saicmotor.media.widget.WidgetUpdater.pushAll(app, "Song 1", "Artist", isPlaying = false)
        for (widget in listOf(small, large)) {
            for ((button, action) in listOf(com.saicmotor.media.R.id.btn_next to MediaService.ACTION_NEXT,
                                            com.saicmotor.media.R.id.btn_play_pause to MediaService.ACTION_PLAY_PAUSE)) {
                while (shadowOf(app).nextStartedService != null) Unit
                widgetButton(widgets, widget, button).send()
                looper.idle()
                val started = generateSequence { shadowOf(app).nextStartedService }.map { it.action }.toList()
                assertEquals("widget $widget", listOf(action), started)
            }
        }
    }

    /**
     * Adding a widget while a song plays: it shows the song, and so do the
     * others.  (A widget added made every widget blank: "nothing playing".)
     */
    @Test
    fun aWidgetAddedShowsWhatsPlaying() {
        val manager = android.appwidget.AppWidgetManager.getInstance(app)
        val widgets = shadowOf(manager)
        val first = widgets.createWidget(com.saicmotor.media.widget.MediaWidgetProvider_2x1::class.java, com.saicmotor.media.R.layout.widget_2x1)
        com.saicmotor.media.widget.WidgetUpdater.pushAll(app, "Song 1", "Artist", isPlaying = true)
        val added = widgets.createWidget(com.saicmotor.media.widget.MediaWidgetProvider_2x2::class.java, com.saicmotor.media.R.layout.widget_2x2)
        looper.idle()
        for (widget in listOf(first, added)) {
            val title = widgets.getViewFor(widget).findViewById<android.widget.TextView>(com.saicmotor.media.R.id.widget_title).text
            assertEquals("widget $widget", "Song 1", title.toString())
        }
    }

    /** What pressing [button] on widget [id] sends (Robolectric doesn't click through RemoteViews). */
    private fun widgetButton(widgets: org.robolectric.shadows.ShadowAppWidgetManager, id: Int, button: Int): android.app.PendingIntent {
        val info = (org.robolectric.shadows.ShadowAppWidgetManager::class.java.getDeclaredField("widgetInfos")
            .apply { isAccessible = true }.get(widgets) as Map<*, *>)[id]!!
        val views = info.javaClass.getDeclaredField("lastRemoteViews").apply { isAccessible = true }.get(info) as android.widget.RemoteViews
        val actions = android.widget.RemoteViews::class.java.getDeclaredField("mActions").apply { isAccessible = true }.get(views) as List<*>
        val click = actions.filterNotNull().first { a ->
            a.javaClass.simpleName == "SetOnClickPendingIntent" &&
                generateSequence<Class<*>>(a.javaClass) { it.superclass }.firstNotNullOf { c ->
                    c.declaredFields.firstOrNull { it.name == "viewId" } }.apply { isAccessible = true }.getInt(a) == button
        }
        return click.javaClass.getDeclaredField("pendingIntent").apply { isAccessible = true }.get(click) as android.app.PendingIntent
    }
}
