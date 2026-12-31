# VibeMediaPlayer: MG4 build

A fork of lkernan/CarMediaPlayer for the MG4 (SAIC head unit, firmware
`1100 SWI131 R27 09.08.24`).  It **replaces the stock media app**
(`com.saicmotor.media`, shared system UID, signed with the AOSP test platform
key) and plays **only from a Navidrome server**.  It was called
CarMediaPlayer itself up to 1.0.15 ("vibe": it's written with Claude); the
repository is MintiesJZ/VibeMediaPlayer, and GitHub sends the old address on.

## Releases

- A release is the signed APK, published as a GitHub release on this repo:
  tag `v<versionName>`, the APK attached as
  `VibeMediaPlayer-<versionName>-MG4-platform-signed.apk`.  (The first full
  release after 1.0.15 carries it as `CarMediaPlayer-…` too, the name
  versions up to 1.0.16-pre2 ask for, so they can update onto it; the
  workflow stops doing that by itself after that release.)  The **Release**
  workflow (`.github/workflows/release.yml`) does this by itself when a push
  to `master` carries a versionName that has no release yet: it builds, runs
  the tests, signs with the AOSP test key (downloaded, checked against the
  pinned SHA-256s) and publishes, with the version commit's message as the
  notes, and `changes.txt` attached: "## <version>" and its notes, this
  release's then the full releases' before it (from GitHub's API, in the
  workflow).  Don't publish by hand.  Settings → *Check for updates*
  (`update/Updater.kt`) offers the latest release (installed if the driver
  presses Install), so bump the version only in a commit that's ready to go
  out.  The GitHub release is the delivery: don't send the APK separately,
  just say the version is on its way and check that the workflow published
  it.
- *Check for updates* finds the latest version from where github.com sends
  `…/releases/latest` on to (`…/releases/tag/v<versionName>`) and fetches
  the APK by its name from `…/releases/download/<tag>/`: **the tag and the
  APK's name must stay as they are**.  (Not GitHub's API: it answers only
  60 times an hour for everyone behind one address, which a phone network
  shares between many customers.)
- Bump `versionCode` (+1) and `versionName` in **both** `app/build.gradle` and
  `tools/buildcheck/app/build.gradle`.  versionName goes 1.0 → 1.0.1 → 1.1 …
  and must keep rising (Check for updates compares names).  versionCode
  carries on from the alpha versions (1.0 is 2000000018) and must keep
  rising too, or the head unit refuses the update.
- **Test builds** (pre-releases): a versionName with a "-" in it,
  `1.0.16-pre1` (then `-pre2`, then `1.0.16` itself; versionCode +1 each
  time), is published by the workflow as a GitHub pre-release.  *Check for
  updates* doesn't offer it (GitHub's "latest release" leaves pre-releases
  out): it's installed by hand, from the APK on the release's page.  Once
  the version itself is released, *Check for updates* on the test build
  installs it (`Updater.isNewer`).
- The version commit's message is the release's notes (the workflow drops
  the title line): **short, plain dot points only**: a few words each,
  one per change, no explanations (e.g. "- Autoplay when car starts.").
- Commit to `master`.  Changes are never pushed to lkernan/CarMediaPlayer
  (the upstream project).
- Commit messages end with the `Co-Authored-By: Claude …` line and nothing
  after it: **no `Claude-Session:` line** (the owner doesn't want the
  session's address in the history).
- Bug reports come as a logcat from the car, sometimes with Navidrome server
  logs.  The app logs under tag `CarMedia`; the SAIC launcher logs as
  `MediaView`, `SwcManager`, `LauncherService`, `HardKeyService`.  Keep
  the wording of the app's log lines as it is (em dashes included): the
  owner's log tools read them, to hide song titles.
- The repo is public: never commit logcats, server logs, server addresses,
  usernames, passwords, personal emails, place names or the signing keys.
  Tests and screenshots use made-up data (`music.example.com`, invented
  artists and albums).

## Build, test, sign

`tools/buildcheck` builds the app's sources with the same dependencies as
`app/build.gradle` and runs the Robolectric tests in `tools/buildcheck/tests`
(66 service tests, 56 streaming tests, 3 for `LiveDownload`, 46 screenshot tests →
`tools/buildcheck/app/build/shots`, 19 for voice search (`VoiceTest`)).
What only the car can show (its launcher, the wheel, start-up) is checked in
the car, over Wireless ADB.  (Up to 1.0.25 there were tests with the
launcher's and SmartTube's own code, and against a real Navidrome, skipped
unless their APKs or a server were given; they're in the history.)
Needs JDK 17, Gradle 8.x, Android SDK platform 34 + build-tools 34, NDK
27.3.13750724 and CMake 3.31.5 (`local.properties` with `sdk.dir=...`).  The
first build downloads whisper.cpp and Whisper's model ("Voice search").

```
cd tools/buildcheck
gradle :app:testDebugUnitTest :app:assembleRelease
tools/sign.sh <keys-dir> <out-dir>    # from the repo root
```

Keys: `platform.pk8` + `platform.x509.pem` from AOSP
`build/target/product/security` (github.com/aosp-mirror/platform_build).
Signer SHA-256 must be `c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8`.
Never commit keys (`app/keys/` is ignored).

All the test classes must keep the same `@Config(sdk=[28], qualifiers=...,
shadows=[InstantAudioTrack])`, or Robolectric fails with
FileSystemAlreadyExistsException when run together.  Each test starts with a
fresh song cache (`MediaCache` keeps one for the whole run).

The streaming tests (`StreamingTest`) really play songs from a made-up
Navidrome (`FakeNavidrome`: transcoded Ogg Opus sent chunked with no length,
ranges ignored, errors as HTTP 200 + JSON; it can cut, stall, end early or go
down).  A stand-in Opus decoder notes every packet it's given, so a test sees
exactly what was heard; `InstantAudioTrack` replaces Robolectric's AudioTrack,
which calls a method Android 9 doesn't have and stops playback.  Media3 caches
the decoder list, so it's cleared per test.  Positions follow real time while
the looper follows the test's clock, so check packets heard, not positions.
The test clock also runs faster than the server, so a song change can catch
the look-ahead mid-download where in the car it wouldn't (the player then
follows that download, as on a weak signal), and a download paced to be slow
must still outrun the music on that clock.

The launcher finds the app's service as the first in the package, and
Android lists them in manifest order: MediaService must stay the first
service in the manifest (`mediaServiceIsTheFirstServiceInTheManifest`).

## Screens

`DESIGN.md` holds the look: the colours and why, the type, sizes for a car
screen.  Every text colour must stay 4.5:1 or better on its backgrounds in
both skins (`textIsReadableInBothSkins`).

The widgets' buttons go straight to MediaService, as the notification's do
(up to 1.0.22 they were a broadcast, which both the 2x1 and the 2x2
widget's receivers heard: play / pause twice, next two songs), and a widget
added is shown what the others show (`WidgetUpdater.refresh`).

## Lyrics

- The Lyrics page (`ui/lyrics`, the speech bubble in the top bar) shows what
  Navidrome has for the song playing (`getLyricsBySongId`, from the song's
  tags, a file beside it or a plugin).  Nothing's asked of any other
  service: that would send it the song titles.
- Navidrome can send several: the first with times is shown, else the first.
  Its `offset` is taken off each line's time (OpenSubsonic: positive means
  the words come sooner).
- Timed: the line being sung is lit and kept in view, though not for 8 s
  after the page is touched, and tapping a line goes to it (as far as the
  song's come in, `seekInSong`).  Not timed: plain, scrolled by hand.
- Never log the words, or commit real ones: the tests' are made up.

## Voice search

- The head unit has no speech recogniser (nothing answers
  `RecognizerIntent`), so the app carries its own: whisper.cpp with
  Whisper's base.en model (q8_0, ~82 MB, in the APK's assets uncompressed,
  read straight from them).  Both are pinned by version and SHA-256 in
  `app/voice.gradle` (the model, downloaded at build time into
  `build/whisper-assets`, never committed) and `app/src/main/cpp/CMakeLists.txt`
  (whisper.cpp).  `voice.gradle` is shared by both builds.
- Up to 1.0.24-pre7 it was the tiny.en model (~31 MB): in the car it heard
  "Slipknot" as "Slip not", "Slipk Noth", "Slipkk", "Slick Knot", and it
  said most names twice.  On spoken clips on the PC (app's settings) base
  said nothing twice, got names tiny didn't ("Marilyn Manson", "Gorillaz"),
  and took ~1.7× as long, writing half as many tokens.  The speed notes
  below were timed with tiny.
- Native code is built for **arm64-v8a only**: the app shares the system UID
  with apps that carry arm64 libraries, and a shared UID runs one ABI.  NDK
  27.3.13750724 and CMake 3.31.5 are the ones on GitHub's ubuntu-24.04
  runner.
- The microphone is the car's "Built-In Mic" (`AudioSource.MIC`, 16 kHz
  mono).  RECORD_AUDIO is granted to a system-UID app without asking.
- The mic button: the music pauses while it listens (the mic would hear it)
  and carries on afterwards, or as Search is left (`musicOn`: up to 1.0.25
  it stayed paused then, the activity having let go of the player before
  the microphone had stopped); listening ends after 0.9 s of quiet following
  speech, 6 s with none, 10 s at most, or the mic pressed again
  (`EndPointer`).  Only a clip with speech in it goes to Whisper, however
  it ended: given one with no words, it makes some up (1.0.24-pre1, the mic
  pressed on and off: "WTF").  Whisper's model loads while you speak; it's
  told the library's most played and newest artists and albums as a hint
  (`Voice.hint`), and what it heard is tidied into the search
  (`VoiceText.search`: noises, "play …", what Whisper "hears" in
  silence, "Thank you." and the like, and anything but letters and numbers
  at either end: base puts "•" before a name, 1.0.24-pre8).
- Speed (timed on the head unit with whisper.cpp's own whisper-cli, a 3.5 s
  clip): Whisper's encoder works on 30 s of sound however short the clip, so
  it's told the clip's length (`audio_context` in `voice.c`, 384 frames =
  7.7 s at least: below that it sometimes went on making words up): 5.8 s
  of encoding → 1.1 s.  No retries "warmer" when it doesn't like what it
  heard (`temperature_inc` 0): with the shorter context it did, 3.5–8 s
  more.  2 threads: the head unit's two Cortex-A72s; the four A35s only
  hold them up (2 threads encode about as fast as 6, and write the words
  faster).  In all 8.1 s → 3.2 s; 1.0.24-pre1 took 7.1 s on a 3.2 s search.
- With base, most of the time is the hint: Whisper reads it before it
  writes a word.  Timed on the head unit with the app's own settings (a
  harness with `voice.c`'s, not whisper-cli: its `-mc 0` drops the prompt
  altogether, which is how 3.2 s was once taken for base's time), q5_1, a
  3.5 s clip: no hint 2.8 s, 300 characters 3.9 s, 600 (`Voice.hint`'s
  most) 4.8 s, and the app ~0.5 s more (5.2–5.5 s in the car, -pre11 and
  -pre12).  The hint stays at 600: without it, on spoken clips, base heard
  "Pull it for my Valentine", "Gorillis", "7 dust", "sleep not".  q8_0 is
  quicker on the head unit's A72s than q5_1 (no dot-product instructions to
  unpack q5 with): 3.5 s with the 600-character hint (no hint 2.2 s), and
  the same words on 48 of 52 spoken clips on the PC, the rest no worse
  ("Harborlights", "Kin" for "Kan").  So since -pre13 it's q8_0 (~22 MB
  more APK).  The thread running Whisper keeps to the fastest cores, and
  the ones it starts inherit that (`keep_to_fastest_cores` in `voice.c`,
  from each core's top speed): ~0.3 s on the bench.  Flash attention is
  whisper.cpp's default already.
- Whisper's model is let go of (~210 MB) once Search isn't on screen
  (`SearchFragment.onStop`), the app in the background included.
- Told only a few seconds of sound, Whisper sometimes says what it heard
  again and again until it runs out of words (1.0.24-pre2: "Bullet for My
  Valentine, Bullet for My Valentine, …" in the box, and 4.2 s).  Only the
  whole 30 s never did it, in 28 spoken clips on the PC; every shorter
  context did sometimes, and more often with the hint.  So Whisper is
  stopped once its words start over (`stop_repeats` in `voice.c`: the last
  few tokens the same as the ones before them) and `VoiceText.search`
  keeps the first time (`once`), also when the copies aren't quite the
  same (-pre5: "Slipk Noth, Slip Noth").
- Whisper mishears names it wasn't told to expect (1.0.24-pre2: "Bullet
  Form My Valentine"), and the server only finds a search with every word
  in one name.  So when what was heard finds nothing, a voice search looks
  for the library's name a few letters out from it, about one in four at
  most (one in five missed "Marrelin Manson", -pre10), spaces aside
  (Whisper splits a name it doesn't know: "Slipk Noth")
  (`Voice.lookUp`, `VoiceText.closest`: the artists, and the albums
  Whisper's hinted), and the box shows what it searched for.  "… by …" is
  the album or song, as said or as the library names it; else the artist
  as the library names them, and of what the server finds for them, the
  album or song closest to what was said (1.0.24-pre5: "… by a Slipknot",
  the song misheard), or else the artist.  Of the artist's own, a title
  about one letter in three out still counts (-pre8: "Weight and Bleed"),
  and if none the server sends for the artist's name is that close (it
  sends 50 songs at most), it looks among theirs that the longer words said
  find.  What was heard finding
  something, but nothing by that name, is the same: "Slip not" (-pre6, for
  "Slipknot") found the one album with "not" in it.  What that found is shown without asking the server again
  (`heardFound`).  Typed searches are left as typed.
- The log says how long it took, never what was said (tag `CarMedia.Voice`):
  the model loading, the wait for it and for the library's names, Whisper
  itself (threads, frames), and in all.
- `Voice.microphone`, `Voice.speech` and `Voice.music` are swapped for fakes
  in the tests; Whisper itself only runs in the car.

## How the car talks to the app (learned from the firmware)

- **Launcher mode commands**: the launcher calls `startService` on
  MediaService with extra `"command"` = a
  `com.saicmotor.common.CommandParcelable` (int event, String pkg, int type,
  int state, Bundle).  Events: 32769 switch source, 32773 play, 32774 pause,
  16417 source available (types USB1 0, USB2 1, BT 2, ONLINE 3; state 1/0).
  See `common/CommandParcelable.kt`, `service/SaicModeBridge.kt`.
- **Start-up**: the launcher restores the last source ~10–15 s after boot and
  retries every 3 s about 5 times, then falls back to radio.  The app must
  report availability (Settings.System `usb1AvailableStatus` etc. + event
  16417 to LauncherService), which `SaicModeBridge.reportAvailable` does.
  (The launcher also names a `com.saicmotor.hardkey` HardKeyService, but
  that app isn't on this firmware.)
  The last source is recorded from the audio-focus bundle
  `key_car_source_type=6` (→ type 0).
  It restores only once the car's power is on (`power status = 3` in its
  log, `PMS_PWR_MODE=3` in the car's): in a normal start-up that's as the
  head unit comes up.  For a remote climate start from the phone app the
  head unit comes up with nobody in the car: the launcher tries every 3 s
  with `system state = false` and sends nothing, and the restore comes as
  the car's switched on (`PMS_PWR_MODE` 6 then 3), minutes later.  Until
  then the car's power service holds the speakers (`USAGE_POWER`), and it
  lets go of them ~8 ms *after* the restore reaches the app (logged once),
  so the start-up, refused them, asks again twice a second for 5 s
  (`askAgainForTheSpeakers`).  32773 / 32774 only ever came from this
  restore (`launchSourceLastMode`) in the logs.
- **Direct boot**: user storage unlocks ~25 s after boot, too late for the
  launcher.  MediaService, the four `mbs` browse services and BootReceiver are
  `directBootAware`; everything they read is in device-protected storage
  (`data/Storage.kt`).  Widgets can't be updated until unlock.
- **Steering wheel** (broadcast `com.saic.keyevent.hardkey.report`, extras
  `android.intent.extra.hardkey.keycode/down/longpress`): 300/299 next/prev,
  301 centre = play/pause, 297/298 volume.  The launcher acts on a key when
  it's let go; the reports come as it's pressed.  It picks play or pause for
  the centre key by the session's state, and calls `play()` on any volume
  press if the session isn't PLAYING.  So a launcher "play" while paused is
  judged by the latest key reported (`launcherPlayCause`): the centre key →
  acted on at once (if it waited, a quick second press saw "paused" and sent
  "play" again); a volume change → ignored; neither (e.g. the launcher's
  play/pause button) → wait 250 ms for a late report, and a pause that
  comes meanwhile drops it (`pauseCommands`), as does another "play" (the
  button tapped again, `waitingLauncherPlay`).  For
  ~1 s after a pause the music's own sound is still fading out, so it doesn't
  count as another app playing (`OWN_SOUND_FADE_MS`).
  Holding left/right: the launcher sends fastForward/rewind then
  `__STOP_FAST_FORWARD__`.
- **STAR key (17)**: its release is never reported (the system intercepts
  it).  The launcher's SwcManager counts keys held (`mCallPress`) and only
  acts when a release brings the count to 0, resetting it after each
  release, so the first wheel key after a STAR press is ignored.  The app
  mirrors the count (`mirrorLauncherKeyCount`) and, if the launcher hasn't
  acted within 500 ms, does what the launcher would have done
  (`coverIgnoredKey`).  Volume keys are lost the same way: after 300 ms
  with no change to the car's volume, the app turns it itself
  (`coverIgnoredVolumeKey`, `CarVolume`, the launcher's own call:
  CarAdapterService queryClient(10) → ICarAudioService volumeUp/volumeDown
  with flag 1024, which picks the volume in use and shows the volume bar).
  A held key still works for the launcher; only a short press is lost.
  The driver has STAR mapped to Back (Button Mapper) and uses it all the
  time, e.g. to leave YouTube.
- **Wheel keys while YouTube is open**: the launcher keeps sending them to
  us (its source), as "play" for the centre key.  The centre key plays /
  pauses the app being watched (`wheelTarget`: the app that took the
  speakers, playing or paused, until its session goes away when it's
  closed); next / previous / seek do nothing then.  Otherwise the keys are
  the music's.
- **Launcher now-playing tile** (`MediaView`): uses `METADATA_KEY_ALBUM_ART_URI`
  via Glide if present (slow), else the `ALBUM_ART` bitmap; so the app sends
  only the bitmap + DISPLAY_ICON_URI.  A song without the bitmap gets the
  tile's blank cover, so a cover already in memory (fetched ahead,
  `prefetchCovers`) goes with the song: up to 1.0.24 it followed once the
  song change was done, and the blank showed for 0.1–0.2 s at every song
  change (`loadSessionArt`).  One that can't be had is asked for again, 4 s
  later, then 8 s, then up to every 30 s, while its song plays (up to 1.0.25
  mostly not until the next song), and the app's own panel shows it once the
  service has it (`NowPlaying.hasCover`).  Any state other than PLAYING (3) shows
  as paused, so buffering while playWhenReady is reported as PLAYING at speed 0.
- **After an update** (or any install over adb): the launcher, the status
  bar (SystemUI) and the EOL app get the app's session from its browse
  services, connecting once, as they start (the launcher's
  `MediaModel.connectToAllMbs`, the same in its `ModeManager`; the other two
  log the same), with nothing for the connection ending (no
  `onConnectionSuspended`), and an update ends it for good.  So
  until the head unit restarts they hold the old version's session, which
  is gone: the tile and the status bar keep the song from before the update
  (`onSessionDestroyed` in their log at the next source change), and the
  launcher sends the wheel's keys to it (`MediaSessionRecord: Remote
  failure in next … DeadObjectException`).  Nothing in the app can make
  them connect again, so the app does the wheel's centre, next and previous
  keys itself while the launcher hasn't connected to this run of it
  (`MediaService.launcherConnected`, set in `LauncherProxyService.onGetRoot`)
  and the music has the speakers, if no command came from the launcher in
  0.5 s (`coverIgnoredKey`, as after STAR).  A key the app does itself
  doesn't count as such a command: up to 1.0.26-pre1 it did, and a press in
  the 0.5 s before it was lost (8 quick "nexts" skipped 6 songs).  Held
  keys (fast-forward) and the tile stay as they are until the restart.
- Other apps (YouTube) keep priority: external "play" is blocked while
  another session is playing.  This needs SmartTube's defaults: "Audio
  focus" on (else it doesn't take the speakers and the music plays on under
  the video) and "Disable playback notifications" off (else its session is
  inactive and the app can't see it).
- **Radio** (the mode key): the radio takes audio focus, so the music pauses
  where it was; the launcher's "switch source" (32769) brings it back.  The
  look-ahead downloader finishes the song it's on but starts no new one until
  the music plays again.
- **Losing the speakers** (`mediaFocusListener`): for good (the radio,
  YouTube) → paused; for a moment (a call, a navigation prompt) → paused
  and carried on afterwards.  Both go by "meant to be playing"
  (`playWhenReady`), not "playing": a song still loading, or waiting for
  the network, used to start once it had loaded, over the call, or taking
  the speakers back from the radio.  Play pressed while they're away for a
  moment asks for them again (`focusAway`), so the car refuses it during a
  call.  When they come back the music waits up to 10 s for whatever had
  them to fall quiet (`carryOnOnceQuiet`), then carries on; up to 1.0.28 it
  looked once, and last words still sounding kept it paused for good.  (In
  the car, a message answered by voice over Android Auto: it gave the
  speakers back 0.14 s before its "OK, sent" had ended; after longer answers
  0.8 s after.)  The log says when they go and come back, though the head
  unit drops some lines: `dumpsys audio` keeps every request for the
  speakers, and every start and stop, with times.
- **"Playing" includes loading** (`playingOrLoading`), for the session, the
  widgets, the notification and the play / pause button: a song loading
  with play wanted is shown as playing and pause pauses it.  The session is
  told when play / pause changes while loading too
  (`onPlayWhenReadyChanged`).
- **Who may browse** (`mbs/BrowseAccess`): MediaService and the launcher's
  four browse services answer only the car's own apps: callers running as
  the system user, as the launcher (`com.saicmotor.launcher`), the system's
  screens (`com.android.systemui`), `com.saicmotor.eol` and this app all
  do.  What's handed out carries the Navidrome login (the cover addresses
  hold the username and a token), so any other app is refused, and the log
  says which.  Songs handed out don't say where they're streamed from: the
  player works that out itself (`resolveMediaItem`).  The launcher's
  services pass a request for a list on to MediaService through one
  subscription per list, however many ask (`LauncherProxyService.waiting`):
  a second subscription to a list replaces the first's callback, and up to
  1.0.22 the first request then never got an answer.
- **Updating itself**: *Check for updates* only looks; a newer version
  found is shown with Install / Not now and what's new in it (and in any
  versions between: the latest release's `changes.txt`,
  `Updater.changesBetween`; left out if it can't be had), and nothing is
  downloaded unless Install is pressed (`Updater.check`, `install`,
  `notNow`; up to 1.0.18 the check installed it straight away).  As a
  platform-signed system-UID app it holds INSTALL_PACKAGES, so `Updater`
  installs through a PackageInstaller session with no system prompt (if the
  installer asks for confirmation anyway, its screen is shown).  The system kills the app to replace it;
  `BootReceiver` gets MY_PACKAGE_REPLACED and reopens the app, and resumes
  the music if it was playing, only when the updater started the install.
- **Quiet while the car starts**: the launcher starts MediaService ~11 s
  after the head unit boots and asks for the music at ~16 s, once the car's
  adapter service (`com.saicmotor.caradapter`) has finished starting.  That
  service hears the car's signals only from the vehicle HAL's one pass over
  them ~15 s after boot (subscribing gets it no value), so if it subscribes
  a few tenths of a second late it never hears them, among them
  `ID_IMCU_VEHICLE_ELECTRIC_RANGE_DSP_CMD` (0x2140a1a5), which colours the
  launcher's battery diagram: 0 green; anything else (the car's low-range
  warning, 1–3, or -1, "never heard") orange, for the whole drive
  (`BatterySeekBar.setEH32BatteryProgress`).  So the app does nothing heavy
  until the launcher asks: 1.0 – 1.0.15 got the queue ready as soon as the
  service was started (player, decoder and audio track, 12–15 s after boot),
  the adapter service ran a second late and the launcher asked a second
  later too: no sooner for the music, and an orange battery most days.
  (Since: the adapter service subscribes 14.5–14.9 s after boot, the HAL's
  pass is at 15.0–15.5 s, the launcher asks at ~16 s and the music plays
  ~1 s after that: nearly all of it first-time work on a busy head unit.)
  Nothing at all is done ahead: 1.0.16-pre2 and -pre3 read the saved
  queue's file meanwhile, on a thread at the lowest priority, and the
  adapter service's margin went from ~0.5 s to ~0.2 s in their four logs
  (the garbage collector and the like it sets going aren't low priority).
  The song to carry on with starts loading the moment the launcher asks
  instead (`restoreFromSnapshot`: it's in the saved state; the queue's
  file is read once it's loading).
  The margin is thin whatever the app does, and moves by itself: in the
  eight start-ups logged since, the adapter service subscribed 0.13–0.53 s
  before the HAL's pass (the 0.13 s with nothing at all done ahead).  It
  takes it 3.7–4.1 s from its process starting to subscribing (4.8–5.3 s
  with 1.0 – 1.0.15), and the app's own start falls inside that: its
  process, MediaService being made (~0.4 s on the main thread) and, up to
  1.0.16, two more processes for the launcher's browse services.  So since
  1.0.17 the app is one process (the browse services run in it:
  `theAppIsOneProcess`), the song cache is opened when the launcher asks,
  not as the player is made (`MediaCache.dataSourceFactory`, `openSoon`),
  and the adapter service itself isn't bound (for the volume, `CarVolume`)
  until then, or 25 s after boot.  (1.0.17's one logged start-up: 0.26 s
  to spare, MediaService made in ~0.2 s; the music played 1.8 s after the
  launcher asked, the slowest logged, 0.8–1.6 s before, of which opening
  the cache then accounts for 0.1–0.2 s.)
  In a logcat: `LAU.EvBatteryView: onChargePercentChange: percent: 98,range=-1,…`
  is orange, `range=0` green; `[CarAdapterSettingManager]
  ID_IMCU_VEHICLE_ELECTRIC_RANGE_DSP_CMD = 0` is the signal being heard.
  Don't judge the colour by `adb reboot`: the one time it was tried
  (1.0.26-pre2, the car left on) the HAL's pass (`reqVehicleInitSignals`)
  came 11.8 s after boot, before the adapter service had subscribed
  (13.4 s), and the battery was orange.  After normal starts with 1.0.26 it's
  been green (the owner, 27 December 2026).

## Navidrome

- Navidrome identifies a "player" by client name + User-Agent and sends
  songs in the transcoding set for that player in Navidrome.  The app never
  asks for a format or bitrate: that's the server owner's to set.  This app
  shows up as "VibeMediaPlayer [Dalvik/Android]" (up to 1.0.20
  "CarMediaPlayer", the upstream project's name, so 1.0.21 is a new player
  with no transcoding until the owner sets one: until then it's sent the
  original files).  **Don't set a custom User-Agent** on stream requests:
  API and song requests must stay the same player.  Cache key is
  `song-v2:<id>`.
- Transcoded streams have no Content-Length and don't support ranges: every
  request transcodes from the start.  A song played again comes from
  Navidrome's transcoding cache (100 MB by default) with its length, and
  ranges work; it keeps transcoding into that cache after the app hangs up
  (unless a transcode limit or `Transcoding.EnableCancellation` is set).
  ffmpeg makes the same bytes each time but for the Ogg serial number and
  page checksums (nothing checks them), so a song picked up part-way joins
  cleanly.
- Errors, "song not found" (70) included, come as HTTP 200 with a JSON body.
  `SongReplies` turns a reply that isn't audio into `SongRefused` before the
  cache sees it (it used to be cached as the song).  A song not found is
  skipped at once, or taken out of the queue if it's a later one, and the
  look-ahead doesn't ask for it again.  A refused login (40–44, 50) is shown
  as such and tried again every 15 s, not skipped through.
- Song addresses in the queue carry the login, so every song request is given
  the server and login from Settings as they are then (`MediaCache`): a
  changed password works without starting a new queue.
- With `Transcoding.MaxConcurrent(PerUser)` set, Navidrome answers "429, try
  again in 5 s"; the player waits and tries again (`WaitForNetworkPolicy`).
- Navidrome only draws a couple of covers at a time and answers "429 Too
  Many Requests" when too many arrive at once (the album grids).  The image
  loader asks again after 0.5 s and 1.5 s (`data/RetryWhenBusy.kt`), and a
  cover that still fails is fetched again later instead of never.
- A cover Navidrome can't draw within 10 s (a big one, a busy server) comes
  as an error too: HTTP 200 with a JSON body.  Up to 1.0.25 the image loader
  kept that on disk as the cover, blank for good; now a cover that can't be
  read is taken off the disk (`DropUnreadableCovers`, in `data/Covers.kt`),
  those kept before included, and fetched the next time it's wanted.
- Cover addresses in the queue carry the login too, and are asked for with
  the one in Settings as it is then (`CoverLogin`), as songs are.

## Playback design (MediaService)

- Media3 1.3.1 ExoPlayer over a 400 MB SimpleCache (`service/MediaCache.kt`,
  512 KB fragments so a power cut loses little).
- A queue goes into the player a song at a time (`playQueue`): the song
  to play first, and the player told to load it, then the rest around it.
  What's done when the song, the queue or the player's state changes
  (telling the car, the notification, the widgets, saving) waits until
  it's all in and is done once (`settingQueue`, `songChanged`).  All at
  once, the music waited half a second for it when the car started.
- A choice of music (an album, an artist, a song) plays once its songs
  come from the server, and only the latest choice does (`Choice`): up to
  1.0.22 one slow to come replaced a choice made after it (up to 1.0.25 a
  song tapped in Up next, too).  If the music's been paused meanwhile, or
  another app has taken the speakers for good (`pauses`), it comes in
  paused: it started by itself, over the radio even.  With no connection
  it's asked for again every 4 s, for a minute (`Choice.fetch`): up to
  1.0.26 it was asked for once, and music chosen in a dead spot never came.
- Everything by an artist: their albums are asked for four at a time, and
  one that doesn't come is asked for again (`artistSongs`; up to 1.0.26 it
  was left out).
- A library shuffle that's played to its end asks for its next songs until
  there's a signal (`onQueueEnded`), and they come in paused if the
  music's been paused, or lost the speakers for good, meanwhile.
- Ogg is the first kind of file tried for a song (`KnownDurationExtractors`):
  one read back from the cache comes with nothing to say what it is, and
  seven other readers each had a look first.
- A continuous downloader fetches the next 10 songs while playing
  (`startDownloader`), pausing while the current song has < 10 s buffered.
- A song that comes up while the look-ahead is still downloading it (a skip,
  or a weak signal) is taken from that download as it comes in
  (`MediaCache.Follow`, `LiveDownload`): the cache can't be read past what's
  saved until the download's done, and the player used to fetch the song a
  second time alongside: twice the data on the same signal (a cut-out at
  the song change) and a piece of the song never kept.  The download carries
  on once its song is playing; if it stops, the player fetches the rest
  itself at once (`DownloadStopped`).  Only the part that may not be saved
  yet is held in memory (the 512 KB piece being written and the one before);
  the player reads anything earlier from the cache.  (The look-ahead has to
  ask for the pieces, `FLAG_ALLOW_CACHE_FRAGMENTATION`: up to 1.0.25 it
  didn't, so nothing was on disk until the whole song was in, and a song
  skipped to with more than a piece or two in was fetched again from the
  start, the first download not kept.)  A download that ends just as the
  player goes to take the song from it: the player's sent back to the cache
  once (`Follow.sentBackAt`), not to the server.  The look-ahead leaves a
  song the player's already fetching itself (`playerIsFetching`).
- The player gets the next song ready ahead of its turn, and drops it and
  starts again at every skip within the song that's playing (twice a second
  while a skip key is held).  If that song isn't on disk it was a request to
  the server each time, hung up on half a second later: in the car on
  mobile data (seconds just to connect) they queued up behind each other,
  and a song skipped to after holding the key took 13 s to start.  So a
  song that isn't the one playing isn't asked for until 0.7 s after the
  latest skip (`MediaCache.Follow.holdOff`, `skippedInSong`); it's asked
  for at once if it becomes the one playing.
- `WaitForNetworkPolicy` retries through dead spots instead of failing.
  When that still ends in an error, the app waits for the network and tries
  again, for as long as it takes (it used to give up after 15 minutes).
  Trying again is `prepare()` only: it plays on if the music was meant to
  be playing and stays paused if the driver paused it (never `play()`).
- After an error the player loads nothing until it's told to, so next and
  previous tell it to (`loadAfterError`): up to 1.0.25 a song skipped to,
  even one on disk, waited for the failed song's next try or the signal, and
  after the queue's last song was given up on, previous did nothing.
- A song the player got but can't read (a copy damaged by a power cut, a
  kind of file it doesn't know: `cantBeRead`) is taken off the disk and
  fetched again once, then skipped.  Up to 1.0.26 it was tried four more
  times first (half a minute of silence, each time it came up), and with
  no signal it was taken for a lost connection, and waited for for good.
- With under 5 s of a song left (skipped nearly to its end) the player
  waits for some of the next one before it plays on.  If that one can't be
  loaded, the app goes on to it at once (`loadListener`), to be dealt with
  as above: up to 1.0.26 it "played" in silence until a key was pressed.
- The session's `stop` pauses as well as stopping: still meant to be
  playing, music on its way from the server, or the end of a navigation
  prompt, started it again.
- The look-ahead gives up on a song only when the server refuses it (five
  tries, until the next queue): no connection, a 5xx or a 429 don't count
  (`WaitForNetworkPolicy.isTemporary`), or a dead spot used up the tries of
  the very next songs.
- A song that's still streaming (transcoded: no length, and the Ogg reader
  can't tell its duration) would count as live radio, so a dropped
  connection (Wi-Fi → mobile data leaving home, a dead spot) restarted it
  from the beginning.  `SongSourceFactory` gives the player each song's
  duration from its details, so it carries on from where it dropped.
  Seeking such a song would restart it too (the Ogg reader finds a place
  by the song's length, and a stream has none), so `KnownDurationExtractor`
  tells the player it can be skipped through, with one way to any place:
  read it again from the top (from disk, as far as it's kept) and let
  through only what comes from that place on (the stream's two header
  packets, which the reader then hands on as sound, are dropped and their
  time taken off).  Skipping ahead within what the player has read needs
  no reading at all.  It's skipped through only as far as it's come in
  (`StreamedSongs`, `seekInSong`): further goes to 3 s short of that and
  stops a held key.  Skipping back (or to the start) makes the player stop
  reading and start again from the top; the server's reply it was reading
  is held open meanwhile, for up to 3 s, and carried on with when the
  player comes back for the rest, which is exactly where the reply had
  been read to (`MediaCache.Follow.close`; only for the song that's
  playing, `MediaCache.nowPlaying`: a song left for another is hung up on
  at once).  In 1.0.16 each skip back dropped the download and asked the
  server again: ~3 s to get going again on a weak signal.  (Up to
  1.0.16-pre3 skipping was refused for as long as such a song played: any
  song that hadn't been downloaded ahead; in -pre4, until it was all on
  disk.)  A song whose length isn't known at all is still refused
  (`seekWouldRestart`), and so is skipping ahead in a song that hasn't
  begun to load and isn't on disk (`seekInSong`: the player would take the
  place asked for as where to start, and wait in silence for the song to
  come down that far).
  Carrying on part-way when the car starts still needs the whole song on
  disk (`loadFirst`: one that isn't starts from its beginning, or it would
  wait in silence for the song to come down that far), so the player reads
  up to ten minutes ahead (`MAX_BUFFER_MS`): the whole of nearly any song,
  straight away.
- The known duration also shows a song that ends more than 10 s short of
  it (`KnownDurationExtractor`): the server ended it early without an error
  (a transcode that died), or the listed length is wrong (Navidrome takes
  it from the tags; VBR MP3s can be well out).  Only the server can say
  which, so the look-ahead asks it once, ahead of the song's next play
  (`MediaCache.cutShort` marks it; `precache` drops its length, fetches the
  rest, then notes the server's answer and never asks again).  Until then
  the copy plays as it is.  (1.0.13 dropped the length at once, so the
  player asked at the song's end every play (a whole song's data each
  time when the length was simply wrong) and with no signal it waited
  there for good instead of moving on.)
- ExoPlayer marks a stream of unknown length "don't cache", so the songs the
  player streamed were never kept; `KeepWhatPlays` clears that, so the song
  playing is on disk for when the car starts with no signal, and the
  look-ahead finds the next song there instead of downloading it again.
- Start-up restores the queue from a snapshot in device storage and plays
  without the network; in shuffle it starts at the first fully cached song.
  Set to shuffle the library, with an album (or anything else) playing at
  switch-off, it carries on with the library shuffle that replaced
  (`ResumeStore.replacedShuffle`, kept as the album's queue is saved): up to
  1.0.27 it wasn't kept, and the car sat in silence until there was a signal
  to deal a new one (41 s after boot, not ~17 s; for good with no signal).
  A queue that had finished (its last song within 5 s of the end) starts
  from the top: up to 1.0.25 the car started in silence, at the song's end.
  It does so when the launcher asks, not before ("Quiet while the car
  starts"); only woken from sleep is the queue got ready ahead, paused.
- Start-up **always plays**, however the music was left at switch-off (the
  car pauses it itself when switched off, and the launcher then asks for
  "paused").  Only the "Don't play anything" setting, or another app
  already playing, keeps it quiet.  If the launcher doesn't ask, the app
  starts it itself 25 s after BootReceiver's signal, unless the launcher
  has been in touch this start-up (it asks what the app can play as it
  starts): then it's bringing back another source, e.g. the radio left
  paused at switch-off, or waiting for the car to be switched on, and the
  app leaves it.  Its restore is the start-up however late it comes
  (`isStartupRequest` isn't timed), as long as MediaService was started as
  the head unit came up: up to 1.0.21 one after the fallback, or 5 minutes
  after boot, was taken as an ordinary "pause", and nothing played after a
  remote climate start.
- **Stopping unexpectedly** (a crash, or Android short of memory) while
  the music plays: Android starts the service again (START_STICKY, and the
  launcher's connection), and it carries on where it was
  (`carryOnAfterCrash`) instead of coming back silent.  It's told from the
  car starting (the launcher's and the start-up setting's business) by a
  note kept fresh every 5 s while the music's meant to be playing
  (`notePlaying`, `ResumeStore.Playing`): playing, under two minutes ago, in
  the same run of the head unit (Android's boot count, and the uptime
  hasn't gone back) and the same version of the app (after an update the
  updater carries on).  Pausing, another app taking the speakers and
  `onDestroy` take the note away.  Stopping again within ten minutes: the
  second time the next song is played (the song may be why), after that the
  queue comes back paused.
- Failed scrobbles are queued and retried (`PendingScrobbles`).  A play's
  time is when the song first really played (`playStartedAt`), not when it
  came up: put back paused, it can be an hour later.  A song
  picked up part-way at start-up, past the point where its play is
  reported (half-way, or four minutes), was reported before the car was
  switched off: not again (`startPlayReport`).
- The log shows how each start-up went ("Startup timing: …": when the
  launcher asked, the player was told to load the first song, the saved
  queue was read, the whole queue was back in the player, the song had
  loaded, and the music played).
- The head unit's network passes nothing for most of the first minute after
  it boots (and the server may not be reachable for a while after that):
  the music plays from disk meanwhile and look-ahead downloads are tried
  again; the log says why each one failed (`WaitForNetworkPolicy.reason`,
  in words, never the error's own message, which can hold the song's
  address and so the login).
