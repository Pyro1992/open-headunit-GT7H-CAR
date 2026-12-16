package com.andrerinas.openheadunit.fork

import android.content.Context

/**
 * Fork-only options for the ZXW/Zlink Bluetooth module route (ZBT, daemon on 127.0.0.1:3152).
 * Own preferences file so upstream merges never touch it. Every option is off by default, which
 * keeps upstream's behaviour.
 */
object ForkZbt {

    private const val PREFS = "fork_zbt"
    private const val KEY_KEEP_WATCHING = "keep_watching_after_session"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Keep the module channel open after a session ends (like moriceh's 3.3 bridge), so that
     * disconnecting and reconnecting the phone in the head unit's Bluetooth app starts Android
     * Auto again. Upstream ends the carrier with the session and only the WiFi button restarts it.
     */
    fun keepWatching(context: Context): Boolean = prefs(context).getBoolean(KEY_KEEP_WATCHING, false)
    fun setKeepWatching(context: Context, v: Boolean) =
        prefs(context).edit().putBoolean(KEY_KEEP_WATCHING, v).apply()
}
