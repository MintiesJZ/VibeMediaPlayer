package com.saicmotor.media.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.util.Log
import android.widget.RemoteViews
import com.saicmotor.media.R
import com.saicmotor.media.service.MediaService
import com.saicmotor.media.ui.activity.MainActivity

/**
 * Builds RemoteViews for each widget size and pushes updates to AppWidgetManager.
 * Call [pushAll] whenever playback state or metadata changes.
 */
object WidgetUpdater {

    /** What was last shown, for a widget added since ([refresh]). */
    private class Shown(val title: String, val artist: String, val isPlaying: Boolean)
    @Volatile private var shown = Shown("", "", false)

    /**
     * A widget was added (or Android asks for them all again): shows it what
     * the others show.  (It pushed "nothing playing", which blanked every
     * widget until the song changed.)
     */
    fun refresh(context: Context) = shown.let { pushAll(context, it.title, it.artist, it.isPlaying) }

    fun pushAll(context: Context, title: String, artist: String, isPlaying: Boolean) {
        shown = Shown(title, artist, isPlaying)
        // Widgets aren't available until the user storage unlocks (~25 s
        // after boot; the player starts before that), and Android throws
        // rather than ignoring the update.  They're cosmetic: never let them
        // take the player down.
        if (context.getSystemService(UserManager::class.java)?.isUserUnlocked == false) return
        try {
            val manager = AppWidgetManager.getInstance(context)
            update1x1(context, manager, title)
            update2x1(context, manager, title, artist, isPlaying)
            update2x2(context, manager, title, artist, isPlaying)
        } catch (e: Exception) {
            Log.w("CarMedia", "Couldn't update widgets: ${e.javaClass.simpleName}")
        }
    }

    private fun update1x1(context: Context, manager: AppWidgetManager, title: String) {
        val views = RemoteViews(context.packageName, R.layout.widget_1x1)
        views.setTextViewText(R.id.widget_title, title.ifEmpty { context.getString(R.string.app_name) })
        views.setOnClickPendingIntent(R.id.widget_root, pendingLaunch(context))

        update(context, manager, MediaWidgetProvider_1x1::class.java, views)
    }

    private fun update2x1(
        context: Context, manager: AppWidgetManager,
        title: String, artist: String, isPlaying: Boolean
    ) {
        val views = RemoteViews(context.packageName, R.layout.widget_2x1)
        views.setTextViewText(R.id.widget_title,  title)
        views.setTextViewText(R.id.widget_artist, artist)
        views.setImageViewResource(
            R.id.btn_play_pause,
            if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        )
        views.setOnClickPendingIntent(R.id.widget_root,    pendingLaunch(context))
        views.setOnClickPendingIntent(R.id.btn_previous,   pendingPlayer(context, MediaService.ACTION_PREVIOUS, 20))
        views.setOnClickPendingIntent(R.id.btn_play_pause, pendingPlayer(context, MediaService.ACTION_PLAY_PAUSE, 21))
        views.setOnClickPendingIntent(R.id.btn_next,       pendingPlayer(context, MediaService.ACTION_NEXT, 22))

        update(context, manager, MediaWidgetProvider_2x1::class.java, views)
    }

    private fun update2x2(
        context: Context, manager: AppWidgetManager,
        title: String, artist: String, isPlaying: Boolean
    ) {
        val views = RemoteViews(context.packageName, R.layout.widget_2x2)
        views.setTextViewText(R.id.widget_title,  title)
        views.setTextViewText(R.id.widget_artist, artist)
        views.setImageViewResource(
            R.id.btn_play_pause,
            if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        )
        views.setOnClickPendingIntent(R.id.widget_root,     pendingLaunch(context))
        views.setOnClickPendingIntent(R.id.btn_previous,    pendingPlayer(context, MediaService.ACTION_PREVIOUS, 20))
        views.setOnClickPendingIntent(R.id.btn_play_pause,  pendingPlayer(context, MediaService.ACTION_PLAY_PAUSE, 21))
        views.setOnClickPendingIntent(R.id.btn_next,        pendingPlayer(context, MediaService.ACTION_NEXT, 22))

        update(context, manager, MediaWidgetProvider_2x2::class.java, views)
    }

    /** Every [provider] widget on the screens. */
    private fun update(context: Context, manager: AppWidgetManager, provider: Class<*>, views: RemoteViews) =
        manager.updateAppWidget(manager.getAppWidgetIds(ComponentName(context, provider)), views)

    private fun pendingLaunch(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    /**
     * A widget button: straight to the player, as the notification's are.
     * (They were a broadcast to the app, which reached both the 2x1 and the
     * 2x2 widget's receiver: play / pause toggled twice, so nothing
     * happened, and next skipped two songs.)
     */
    private fun pendingPlayer(context: Context, action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            context, requestCode,
            Intent(context, MediaService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
}
