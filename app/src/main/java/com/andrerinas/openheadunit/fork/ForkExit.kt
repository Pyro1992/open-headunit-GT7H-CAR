package com.andrerinas.openheadunit.fork

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.utils.AppLog

/**
 * Fork-only option: Exit on the home screen ends the whole app process, so the next start is a
 * cold one (fresh WiFi Direct, Bluetooth module channel and handshake state). Off by default,
 * which keeps upstream's Exit behaviour. Own preferences file so upstream merges never touch it.
 */
object ForkExit {

    private const val PREFS = "fork_exit"
    private const val KEY_KILL_PROCESS = "kill_process"

    /** Time the service gets to tear down WiFi Direct and the module channel before the kill. */
    private const val FALLBACK_KILL_DELAY_MS = 1500L

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun killProcess(context: Context): Boolean = prefs(context).getBoolean(KEY_KILL_PROCESS, false)
    fun setKillProcess(context: Context, v: Boolean) =
        prefs(context).edit().putBoolean(KEY_KILL_PROCESS, v).apply()

    /**
     * Call after the stop intent went to the service: the service exits the process at the end of
     * its onDestroy; if it was not running or its teardown hangs, the process is killed anyway.
     */
    fun armProcessKill() {
        AppLog.i("ForkExit: Exit ends the whole process (fork option).")
        AapService.killProcessOnDestroy = true
        Handler(Looper.getMainLooper()).postDelayed({
            AppLog.i("ForkExit: service did not end the process in time, killing it now.")
            try {
                com.andrerinas.openheadunit.connection.bluetooth.xyauto.XyAutoMediaSession.beforeProcessExit()
            } catch (_: Exception) {}
            Process.killProcess(Process.myPid())
        }, FALLBACK_KILL_DELAY_MS)
    }
}
