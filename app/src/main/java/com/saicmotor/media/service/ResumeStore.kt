package com.saicmotor.media.service

import android.content.Context
import com.saicmotor.media.data.Storage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Saves enough to rebuild the queue after the head unit restarts: the
 * browse node it came from (or "library shuffle", rebuilt as a fresh
 * shuffle), the song and position, and the upcoming songs ([saveSnapshot])
 * so the queue is back before the mobile connection is up.
 *
 * Switching the car off is just power loss, so the position is written every
 * few seconds while playing, as is a note that the music is playing
 * ([Playing], read by MediaService.carryOnAfterCrash).
 */
class ResumeStore(private val context: Context) {

    enum class QueueKind { BROWSE, LIBRARY, SINGLE }

    data class SavedItem(
        val mediaId:    String,
        val title:      String,
        val artist:     String,
        val album:      String,
        val artUri:     String?,
        val albumId:    String? = null,
        val artistId:   String? = null,
        val durationMs: Long    = -1L
    )

    data class State(
        /** MediaService.ONLINE_ROOT (older versions also saved USB sources). */
        val source:       String,
        val kind:         QueueKind,
        /** Browse node the queue was built from (BROWSE only). */
        val parentId:     String?,
        val item:         SavedItem?,
        val positionMs:   Long
    )

    /**
     * The music was meant to be playing, as of [aliveAt] (the head unit's
     * uptime, ms), in run number [boot] of the head unit and version
     * [version] of the app.
     */
    data class Playing(val aliveAt: Long, val boot: Int, val version: Long)

    // Device-protected storage, so it can be read the moment the head unit boots (see Storage).
    // Looked up each time: after an update the file can be moved in under us (Storage.migrate).
    private val prefs get() = Storage.prefs(context, PREFS)
    private val snapshotFile = File(Storage.context(context).filesDir, SNAPSHOT_FILE)
    private val shuffleFile  = File(Storage.context(context).filesDir, SHUFFLE_FILE)

    fun load(): State? {
        val source = prefs.getString(K_SOURCE, null) ?: return null
        val kind   = QueueKind.values().firstOrNull { it.name == prefs.getString(K_KIND, null) }
            ?: QueueKind.SINGLE
        return State(
            source           = source,
            kind             = kind,
            parentId         = prefs.getString(K_PARENT, null),
            item             = prefs.getString(K_ITEM, null)?.let(::parseItem),
            positionMs       = prefs.getLong(K_POSITION, 0L)
        )
    }

    fun saveQueue(source: String, kind: QueueKind, parentId: String?) {
        val edit = prefs.edit()
        // An album, say, replacing a library shuffle: that's kept ([replacedShuffle]).
        if (kind != QueueKind.LIBRARY && prefs.getString(K_KIND, null) == QueueKind.LIBRARY.name &&
            snapshotFile.renameTo(shuffleFile)) {
            edit.putString(K_SHUFFLE_ITEM, prefs.getString(K_ITEM, null))
        }
        edit.putString(K_SOURCE, source)
            .putString(K_KIND, kind.name)
            .putString(K_PARENT, parentId)
            .apply()
    }

    fun saveItem(item: SavedItem, positionMs: Long) {
        prefs.edit()
            .putString(K_ITEM, itemToJson(item))
            .putLong(K_POSITION, positionMs)
            .apply()
    }

    fun savePosition(positionMs: Long) {
        prefs.edit().putLong(K_POSITION, positionMs).apply()
    }

    /** The music is meant to be playing ([playing], kept fresh while it is), or isn't (null). */
    fun savePlaying(playing: Playing?) {
        val edit = prefs.edit()
        if (playing == null) edit.remove(K_PLAYING_AT)
        else edit.putLong(K_PLAYING_AT, playing.aliveAt).putInt(K_PLAYING_BOOT, playing.boot).putLong(K_PLAYING_VERSION, playing.version)
        edit.apply()
    }

    fun loadPlaying(): Playing? {
        if (!prefs.contains(K_PLAYING_AT)) return null
        return Playing(prefs.getLong(K_PLAYING_AT, 0L), prefs.getInt(K_PLAYING_BOOT, 0), prefs.getLong(K_PLAYING_VERSION, 0L))
    }

    /**
     * The app is carrying on after stopping unexpectedly, at [now] (uptime,
     * ms) in run [boot] of the head unit: how many times that makes within
     * [within] ms of the first.  Written at once (it may stop again).
     */
    fun countCarryOn(now: Long, boot: Int, within: Long): Int {
        val first = prefs.getLong(K_CARRY_ON_FIRST, -1L)
        val again = first >= 0 && prefs.getInt(K_CARRY_ON_BOOT, -1) == boot && now >= first && now - first <= within
        val times = if (again) prefs.getInt(K_CARRY_ON_TIMES, 0) + 1 else 1
        prefs.edit()
            .putInt(K_CARRY_ON_TIMES, times)
            .putLong(K_CARRY_ON_FIRST, if (again) first else now)
            .putInt(K_CARRY_ON_BOOT, boot)
            .commit()
        return times
    }

    /**
     * Saves the queue in play order (from a little before the current song).
     * Blocking file write: call it off the main thread.
     */
    fun saveSnapshot(items: List<SavedItem>) {
        try {
            val array = JSONArray()
            items.forEach { array.put(itemToObject(it)) }
            val tmp = File(snapshotFile.path + ".tmp")
            tmp.writeText(array.toString())
            tmp.renameTo(snapshotFile)
        } catch (_: Exception) {
            // Best effort: without it, start-up just waits for the server instead.
        }
    }

    /** The queue saved by [saveSnapshot], in play order (empty if none).  Blocking file read. */
    fun loadSnapshot(): List<SavedItem> = readSongs(snapshotFile)

    /**
     * The library shuffle that the saved queue replaced: the song it was on,
     * and its songs in play order.  Null if there's none, or it was replaced
     * before its songs were saved.  Blocking file read.
     */
    fun replacedShuffle(): Pair<SavedItem, List<SavedItem>>? {
        val item  = prefs.getString(K_SHUFFLE_ITEM, null)?.let(::parseItem) ?: return null
        val songs = readSongs(shuffleFile)
        return if (songs.any { it.mediaId == item.mediaId }) item to songs else null
    }

    private fun readSongs(file: File): List<SavedItem> = try {
        val array = JSONArray(file.readText())
        (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(::objectToItem) }
    } catch (_: Exception) {
        emptyList()
    }

    private fun itemToJson(i: SavedItem): String = itemToObject(i).toString()

    private fun itemToObject(i: SavedItem): JSONObject = JSONObject().apply {
        put("mediaId",    i.mediaId)
        put("title",      i.title)
        put("artist",     i.artist)
        put("album",      i.album)
        put("artUri",     i.artUri ?: "")
        put("albumId",    i.albumId ?: "")
        put("artistId",   i.artistId ?: "")
        put("durationMs", i.durationMs)
    }

    private fun parseItem(json: String): SavedItem? = try {
        objectToItem(JSONObject(json))
    } catch (_: Exception) {
        null
    }

    private fun objectToItem(o: JSONObject): SavedItem? = try {
        SavedItem(
            mediaId    = o.getString("mediaId"),
            title      = o.optString("title"),
            artist     = o.optString("artist"),
            album      = o.optString("album"),
            artUri     = o.optString("artUri").takeIf { it.isNotBlank() },
            albumId    = o.optString("albumId").takeIf { it.isNotBlank() },
            artistId   = o.optString("artistId").takeIf { it.isNotBlank() },
            durationMs = o.optLong("durationMs", -1L)
        )
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val PREFS           = "resume_state"
        private const val SNAPSHOT_FILE   = "queue_snapshot.json"
        private const val SHUFFLE_FILE    = "replaced_shuffle.json"
        private const val K_SOURCE        = "source"
        private const val K_KIND          = "kind"
        private const val K_PARENT        = "parent_id"
        private const val K_ITEM          = "item"
        private const val K_POSITION      = "position_ms"
        private const val K_SHUFFLE_ITEM  = "replaced_shuffle_item"
        private const val K_PLAYING_AT      = "playing_at"
        private const val K_PLAYING_BOOT    = "playing_boot"
        private const val K_PLAYING_VERSION = "playing_version"
        private const val K_CARRY_ON_TIMES  = "carry_on_times"
        private const val K_CARRY_ON_FIRST  = "carry_on_first"
        private const val K_CARRY_ON_BOOT   = "carry_on_boot"
    }
}
