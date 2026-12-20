package com.andrerinas.openheadunit.fork

import android.content.Context
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.LibsuAvailability
import com.andrerinas.openheadunit.utils.adb.AdbManager
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Fork-only WiFi options for rooted units (Magisk). Own preferences file; everything off by
 * default, which keeps upstream's behaviour.
 */
object ForkWifi {

    private const val PREFS = "fork_wifi"
    private const val KEY_ROOT_SCAN_PAUSE = "root_scan_pause"
    private const val KEY_AUTO_ENABLE = "auto_enable_wifi"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Pause the station WiFi scans (every ~30 s, each takes the radio off the WiFi Direct
     * channel = audio dropouts) during wireless sessions, run as root. Works without the
     * upstream "Pause Wi-Fi scans via Self-ADB" switch; Self-ADB is the fallback.
     */
    fun rootScanPause(context: Context): Boolean = prefs(context).getBoolean(KEY_ROOT_SCAN_PAUSE, false)
    fun setRootScanPause(context: Context, v: Boolean) =
        prefs(context).edit().putBoolean(KEY_ROOT_SCAN_PAUSE, v).apply()

    /** Switch WiFi on (root, else Self-ADB) when wireless AA needs it and it is off. */
    fun autoEnable(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO_ENABLE, false)
    fun setAutoEnable(context: Context, v: Boolean) =
        prefs(context).edit().putBoolean(KEY_AUTO_ENABLE, v).apply()

    /**
     * Open a root shell (Magisk asks once, then answers from its saved policy). Call from a
     * background thread. True if root is granted.
     */
    fun requestRoot(): Boolean {
        if (!LibsuAvailability.usable()) return false
        return try {
            Shell.getShell()
            Shell.isAppGrantedRoot() == true
        } catch (e: Exception) {
            AppLog.w("ForkWifi: root request failed: ${e.message}")
            false
        }
    }

    /**
     * Run [cmd] as root, or over Self-ADB when root is not available. Blocking; call off the
     * main thread (switches to IO itself). Returns exit code, output and the route taken.
     */
    suspend fun exec(context: Context, cmd: String): Triple<Int, String, String> = withContext(Dispatchers.IO) {
        if (requestRoot()) {
            try {
                val r = Shell.cmd(cmd).exec()
                return@withContext Triple(r.code, (r.out + r.err).joinToString("\n").trim(), "root")
            } catch (e: Exception) {
                AppLog.w("ForkWifi: root exec failed, trying Self-ADB: ${e.message}")
            }
        }
        val (code, out) = AdbManager.exec(context, cmd)
        Triple(code, out, "Self-ADB")
    }

    /** Ask Magisk for root now (settings screen), not first on the road; shows a short toast. */
    fun askRootAsync(context: Context, scope: CoroutineScope) {
        val ctx = context.applicationContext
        scope.launch(Dispatchers.IO) {
            val ok = requestRoot()
            AppLog.i("ForkWifi: root ${if (ok) "granted" else "not granted, Self-ADB is the fallback"}")
            withContext(Dispatchers.Main) {
                android.widget.Toast.makeText(
                    ctx,
                    if (ok) com.andrerinas.openheadunit.R.string.fork_root_granted
                    else com.andrerinas.openheadunit.R.string.fork_root_denied,
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }
}
