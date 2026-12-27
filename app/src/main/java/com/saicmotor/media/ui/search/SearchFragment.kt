package com.saicmotor.media.ui.search

import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import androidx.annotation.StringRes
import androidx.lifecycle.lifecycleScope
import com.saicmotor.media.R
import com.saicmotor.media.data.Library
import com.saicmotor.media.service.MediaService
import com.saicmotor.media.subsonic.SubsonicResults
import com.saicmotor.media.ui.common.Row
import com.saicmotor.media.ui.common.RowsPageFragment
import com.saicmotor.media.voice.Clip
import com.saicmotor.media.voice.Music
import com.saicmotor.media.voice.Voice
import com.saicmotor.media.voice.VoiceText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/** Search as you type, or by voice: artists, albums, then songs. */
class SearchFragment : RowsPageFragment() {

    override val layoutId = R.layout.fragment_search

    private lateinit var input: EditText
    private lateinit var mic: ImageButton
    private var query = lastQuery
    private var typing: Job? = null
    private var listening: Job? = null
    /** The mic was pressed again while listening: the speaker's done. */
    private var doneSpeaking = false
    /** The music, while it's paused to listen. */
    private var pausedMusic: Music? = null
    /** What a voice search found for its query, already asked for (`Voice.lookUp`). */
    private var heardFound: Pair<String, SubsonicResults>? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        input = view.findViewById(R.id.query)
        mic = view.findViewById(R.id.mic)
        val clear = view.findViewById<View>(R.id.clear)
        Voice.init(requireContext())
        input.setText(query)
        input.setSelection(query.length)
        clear.visibility = if (query.isEmpty()) View.GONE else View.VISIBLE
        clear.setOnClickListener {
            input.setText("")
            input.requestFocus()
            showKeyboard()
        }
        mic.setOnClickListener {
            if (listening?.isActive == true) doneSpeaking = true else listen()
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                clear.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                // Wait for a pause in typing before asking the server.
                typing?.cancel()
                typing = viewLifecycleOwner.lifecycleScope.launch {
                    delay(TYPING_PAUSE_MS)
                    search(s?.toString().orEmpty())
                }
            }
        })
        input.setOnEditorActionListener { _, actionId, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEARCH || enter) {
                typing?.cancel()
                search(input.text.toString())
                hideKeyboard()
                true
            } else false
        }
        super.onViewCreated(view, savedInstanceState)
        if (query.isEmpty()) {
            input.requestFocus()
            showKeyboard()
        }
    }

    private fun search(text: String) {
        val q = text.trim()
        if (q == query && adapter.itemCount > 0) return
        query = q
        lastQuery = q
        // Cleared now (an empty list is only compared with the old one on
        // another thread, so the page wasn't empty yet when it went to show
        // it's loading, and stayed blank meanwhile instead).
        adapter.submitList(null)
        reload()
    }

    /**
     * Voice search: the music pauses (the microphone would hear it), the car
     * listens until you've finished speaking or press the mic again, the
     * music carries on, and what you said is worked out and searched for.
     * Whisper's model loads while you speak.
     */
    private fun listen() {
        hideKeyboard()
        // The last search goes, results and all, as the clear button does.
        input.setText("")
        typing?.cancel()
        search("")
        doneSpeaking = false
        showVoice(VoiceUi.LISTENING)
        val speech = Voice.speech
        pausedMusic = Voice.music.takeIf { it.isPlaying }
        pausedMusic?.pause()
        listening = viewLifecycleOwner.lifecycleScope.launch {
            val ready = async {
                try { speech.prepare(); null } catch (e: CancellationException) { throw e } catch (e: Exception) { e }
            }
            val hint = async { Voice.hint() }
            val clip = try {
                Voice.microphone.listen { doneSpeaking }
            } finally {
                musicOn()
            }
            if (clip !is Clip.Heard) {
                ready.cancel()
                hint.cancel()
            }
            when (clip) {
                Clip.Unavailable -> {
                    Log.i(TAG, "Voice search — the microphone wasn't available")
                    showVoice(VoiceUi.IDLE, R.string.voice_no_mic)
                }
                Clip.NothingHeard -> {
                    Log.i(TAG, "Voice search — nothing heard")
                    showVoice(VoiceUi.IDLE, R.string.voice_nothing)
                }
                is Clip.Heard -> try {
                    showVoice(VoiceUi.WORKING)
                    val started = SystemClock.elapsedRealtime()
                    val failed = ready.await()
                    val modelReady = SystemClock.elapsedRealtime()
                    val names = if (failed != null) "" else withTimeoutOrNull(HINT_WAIT_MS) { hint.await() }.orEmpty()
                    if (failed == null) Log.i(TAG, String.format(Locale.US,
                        "Voice search — waited %.1f s for the model, %.1f s for the library's names",
                        (modelReady - started) / 1000.0, (SystemClock.elapsedRealtime() - modelReady) / 1000.0))
                    val heard = if (failed != null) null else try {
                        speech.transcribe(clip.samples, names)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null.also { Log.w(TAG, "Voice search — Whisper failed: ${e.javaClass.simpleName}") }
                    }
                    hint.cancel()
                    if (failed != null) Log.w(TAG, "Voice search — Whisper didn't load: ${failed.javaClass.simpleName}")
                    // How long it took, never what was said (song titles stay out of the log).
                    Log.i(TAG, String.format(Locale.US, "Voice search — %.1f s of speech, worked out in %.1f s",
                        clip.samples.size / 16_000.0, (SystemClock.elapsedRealtime() - started) / 1000.0))
                    val q = heard?.let(VoiceText::search).orEmpty()
                    when {
                        heard == null -> showVoice(VoiceUi.IDLE, R.string.voice_failed)
                        q.isEmpty()   -> showVoice(VoiceUi.IDLE, R.string.voice_nothing)
                        else -> {
                            val looking = SystemClock.elapsedRealtime()
                            val wanted = Voice.lookUp(q)
                            val took = (SystemClock.elapsedRealtime() - looking) / 1000.0
                            when (wanted.how) {
                                Voice.How.PART_OF_IT -> Log.i(TAG, String.format(Locale.US,
                                    "Voice search — nothing found as heard: searched for part of it (… by …), in %.1f s", took))
                                Voice.How.CLOSEST_NAME -> Log.i(TAG, String.format(Locale.US,
                                    "Voice search — nothing found as heard: searched for the library's closest name, in %.1f s", took))
                                Voice.How.AS_HEARD -> Unit
                            }
                            showVoice(VoiceUi.IDLE)
                            heardFound = wanted.found?.let { wanted.query to it }
                            input.setText(wanted.query)
                            input.setSelection(wanted.query.length)
                            typing?.cancel()
                            search(wanted.query)
                        }
                    }
                } catch (e: CancellationException) {
                    // 1.0.24-pre9 in the car: one search ended here with nothing
                    // logged, the screen not left.  The reason is the coroutine's own.
                    Log.i(TAG, "Voice search — stopped before it was worked out: ${e.javaClass.simpleName}, ${e.message}")
                    throw e
                }
            }
        }
    }

    /** The music carries on, if it was paused to listen. */
    private fun musicOn() {
        pausedMusic?.play()
        pausedMusic = null
    }

    private enum class VoiceUi { IDLE, LISTENING, WORKING }

    /** The mic button and the box's hint, for voice search's [ui]; [message] says why it stopped. */
    private fun showVoice(ui: VoiceUi, @StringRes message: Int = 0) {
        mic.isActivated = ui == VoiceUi.LISTENING
        mic.isEnabled = ui != VoiceUi.WORKING
        mic.contentDescription = getString(if (ui == VoiceUi.LISTENING) R.string.voice_stop else R.string.voice_search)
        input.hint = getString(when {
            ui == VoiceUi.LISTENING -> R.string.voice_listening
            ui == VoiceUi.WORKING   -> R.string.voice_working
            message != 0            -> message
            else                    -> R.string.search_hint
        })
    }

    override suspend fun load(): List<Row> {
        val q = query
        if (q.isEmpty()) return emptyList()
        // A voice search's results came with working out what to search for.
        val found = heardFound?.takeIf { it.first == q }?.second ?: Library.load { search(q) }
        heardFound = null
        val parent = MediaService.searchNodeId(q)
        return buildList {
            if (found.artists.isNotEmpty()) {
                add(Row.Heading(getString(R.string.search_artists)))
                add(Row.Shelf("artists:$q", found.artists.map { Row.Artist(it) }))
            }
            if (found.albums.isNotEmpty()) {
                add(Row.Heading(getString(R.string.search_albums)))
                add(Row.Shelf("albums:$q", found.albums.map { Row.Album(it) }))
            }
            if (found.songs.isNotEmpty()) {
                add(Row.Heading(getString(R.string.search_songs)))
                found.songs.forEachIndexed { i, song ->
                    add(Row.Track(song, parent, number = null, showCover = true, showArtist = true, index = i))
                }
            }
        }
    }

    override fun emptyText(): CharSequence =
        if (query.isEmpty()) getString(R.string.search_prompt) else getString(R.string.search_none, query)

    override fun onTrack(row: Row.Track) {
        hideKeyboard()
        super.onTrack(row)
    }

    private fun showKeyboard() {
        input.post {
            // (Search may have been left meanwhile: the app crashed.)
            context?.getSystemService(InputMethodManager::class.java)
                ?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideKeyboard() {
        requireContext().getSystemService(InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(input.windowToken, 0)
    }

    override fun onStop() {
        super.onStop()
        hideKeyboard()
        // Now: the microphone takes a moment to stop, and by then the
        // activity has let go of the player (the music stayed paused).
        musicOn()
        // The microphone isn't left open behind another screen.
        if (listening?.isActive == true) {
            listening?.cancel()
            showVoice(VoiceUi.IDLE)
        }
        // Nor Whisper's model (~210 MB) kept: it was until Search itself was
        // left, so with Search on screen when the driver went to the home
        // screen the app stayed at ~300 MB in the background, not ~115 MB.
        // It loads again (under half a second) while the next search is said.
        Voice.speech.release()
    }

    companion object {
        private const val TAG = "CarMedia.Voice"
        private const val TYPING_PAUSE_MS = 450L
        /** How long what was said waits for the library's names to hint with. */
        private const val HINT_WAIT_MS = 1_500L
        /** Keep the last search when coming back to the tab (each test starts without one). */
        internal var lastQuery = ""
    }
}
