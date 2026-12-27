package com.saicmotor.media.ui.lyrics

import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView
import com.saicmotor.media.R
import com.saicmotor.media.data.Library
import com.saicmotor.media.subsonic.SubsonicLyrics
import com.saicmotor.media.ui.common.LoadStateView
import com.saicmotor.media.ui.common.Navigator
import com.saicmotor.media.ui.common.Playback
import com.saicmotor.media.ui.common.PlayerState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * The words of the song that's playing.  Where Navidrome has them timed, the
 * line being sung is lit and kept in view, and tapping a line goes to it.
 */
class LyricsFragment : Fragment() {

    private lateinit var list: RecyclerView
    private lateinit var state: LoadStateView
    private val lines = LinesAdapter()
    private var loadJob: Job? = null
    /** The song whose words are on the page. */
    private var shownFor: String? = null
    private var lastTouchAt = LONG_AGO

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_lyrics, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        list  = view.findViewById(R.id.list)
        state = view.findViewById(R.id.state)
        list.layoutManager = LinearLayoutManager(requireContext())
        list.itemAnimator  = null
        list.adapter       = lines
        list.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                lastTouchAt = SystemClock.uptimeMillis()
                return false
            }
        })
        shownFor = null

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { PlayerState.nowPlaying.map { it?.songId }.distinctUntilChanged().collect { show(it) } }
                launch { while (true) { follow(smooth = true); delay(TICK_MS) } }
            }
        }
    }

    private fun show(song: String?) {
        if (song != null && song == shownFor) return
        loadJob?.cancel()
        shownFor = null
        lines.show(SubsonicLyrics.NONE)
        if (song == null) {
            state.showEmpty(getString(R.string.nothing_playing))
            return
        }
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            state.showLoading()
            try {
                val words = Library.load("lyrics:$song") { lyrics(song) }
                shownFor = song
                lastTouchAt = LONG_AGO
                lines.show(words)
                list.scrollToPosition(0)
                if (words.lines.isEmpty()) state.showEmpty(getString(R.string.lyrics_none)) else state.showContent()
                follow(smooth = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state.showError(e, { show(song) }) { (activity as? Navigator)?.openSettings() }
            }
        }
    }

    /** Lights the line being sung, and brings it into view unless the page has just been scrolled by hand. */
    private fun follow(smooth: Boolean) {
        if (!lines.words.synced) return
        val now = lines.words.lineAt(PlayerState.transport.value.currentPosition())
        if (now == lines.current) return
        lines.current = now
        if (SystemClock.uptimeMillis() - lastTouchAt < FOLLOW_AFTER_TOUCH_MS) return
        val manager = list.layoutManager as LinearLayoutManager
        val target  = now.coerceAtLeast(0)
        val top     = resources.getDimensionPixelSize(R.dimen.lyrics_current_top)
        if (!smooth || abs(target - manager.findFirstVisibleItemPosition()) > FAR_LINES) {
            manager.scrollToPositionWithOffset(target, top - list.paddingTop)
            return
        }
        manager.startSmoothScroll(object : LinearSmoothScroller(requireContext()) {
            override fun calculateDtToFit(viewStart: Int, viewEnd: Int, boxStart: Int, boxEnd: Int, snapPreference: Int) =
                top - viewStart
        }.apply { targetPosition = target })
    }

    private inner class LinesAdapter : RecyclerView.Adapter<LineHolder>() {
        var words = SubsonicLyrics.NONE
            private set

        /** The line being sung (-1: none yet). */
        var current = -1
            set(value) {
                val before = field
                field = value
                if (before >= 0) notifyItemChanged(before)
                if (value >= 0) notifyItemChanged(value)
            }

        fun show(new: SubsonicLyrics) {
            current = -1
            words = new
            notifyDataSetChanged()
        }

        override fun getItemCount() = words.lines.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            LineHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_lyric, parent, false) as TextView)

        override fun onBindViewHolder(holder: LineHolder, position: Int) {
            val line = words.lines[position]
            holder.text.text = line.text
            holder.text.setTextColor(ContextCompat.getColor(holder.text.context, when {
                !words.synced       -> R.color.ink
                position == current -> R.color.accent_ink
                else                -> R.color.ink_3
            }))
            holder.text.setOnClickListener {
                lastTouchAt = LONG_AGO
                Playback.seekTo(line.atMs)
            }
            holder.text.isClickable = words.synced
        }
    }

    private class LineHolder(val text: TextView) : RecyclerView.ViewHolder(text)

    private companion object {
        /** How often the line being sung is worked out. */
        const val TICK_MS = 200L
        /** Don't move the page for this long after you've touched it. */
        const val FOLLOW_AFTER_TOUCH_MS = 8_000L
        const val LONG_AGO = -FOLLOW_AFTER_TOUCH_MS
        /** Further than this is a skip in the song: the page goes straight there. */
        const val FAR_LINES = 12
    }
}
