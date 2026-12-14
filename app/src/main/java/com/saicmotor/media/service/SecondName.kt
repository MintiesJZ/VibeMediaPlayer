package com.saicmotor.media.service

import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.util.Log

/**
 * A second name to ask for the speakers under, for the MG4Dash home screen.
 *
 * MG4Dash takes this app's package name for the car's USB player, and
 * replaces that (with the radio) a second after it sees no USB stick in the
 * car.  It only does so for the four sources it knows by name, and it goes by
 * the name in the latest request for the speakers.  See CLAUDE.md, "MG4Dash".
 */
internal object SecondName {

    private const val TAG = "CarMedia.SecondName"

    const val MG4DASH = "app.mg4dash"

    /**
     * Android only takes a name that belongs to the user asking.  This app
     * runs as the system user, and this is the system's own package, which
     * every head unit has.
     */
    const val NAME = "android"

    /** MG4Dash is running (as the system user too, so its process can be seen). */
    fun needed(context: Context): Boolean = try {
        context.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
            .any { it.processName == MG4DASH }
    } catch (e: Exception) {
        Log.w(TAG, "Can't tell whether MG4Dash is running: ${e.javaClass.simpleName}")
        false
    }

    /** An AudioManager whose requests carry [NAME], or null if Android won't make one. */
    fun audioManager(context: Context): AudioManager? = try {
        AudioManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }
            .newInstance(Named(context.applicationContext))
    } catch (e: Exception) {
        Log.w(TAG, "Can't ask for the speakers under a second name", e)
        null
    }

    /** AudioManager takes the name from its context's application context. */
    private class Named(context: Context) : ContextWrapper(context) {
        override fun getApplicationContext(): Context = this
        override fun getOpPackageName(): String = NAME
    }
}
