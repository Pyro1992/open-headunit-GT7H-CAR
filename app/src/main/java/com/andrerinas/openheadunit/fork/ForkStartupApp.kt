package com.andrerinas.openheadunit.fork

import android.content.Context
import android.provider.Settings
import com.andrerinas.openheadunit.main.FavoriteTarget
import com.andrerinas.openheadunit.utils.AppLog

/**
 * Fork-only option for upstream's "startup background app": do not start it again when it
 * already runs. Upstream remembers the launch only inside the app process, so after Exit with
 * "Exit closes the app completely" (or any restart of OHU) the app was launched again
 * (Kevin 2026-12-21: blitzer.de pro started a second time).
 *
 * Check: "pidof <package>" through root (or Self-ADB), and the process list for the package's
 * other processes ("<package>:something", e.g. a floating window / popup service). If neither works,
 * launch at most once per boot (Settings.Global.BOOT_COUNT). Off by default, which keeps upstream's
 * behaviour.
 *
 * Also the delay after OHU's start (Kevin 2026-12-21): upstream waits 1.5 s; 5 / 10 / 15 s give an
 * app that is still coming up after a restart the time to show in the check.
 */
object ForkStartupApp {

    private const val PREFS = "fork_startup_app"
    private const val KEY_SKIP_RUNNING = "skip_if_running"
    private const val KEY_LAUNCH_BOOT = "launched_in_boot"
    private const val KEY_DELAY_MS = "delay_ms"

    /** The delays offered in the settings; the first is upstream's. */
    val DELAYS_MS = longArrayOf(1_500L, 5_000L, 10_000L, 15_000L)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun skipIfRunning(context: Context): Boolean = prefs(context).getBoolean(KEY_SKIP_RUNNING, false)
    fun setSkipIfRunning(context: Context, v: Boolean) =
        prefs(context).edit().putBoolean(KEY_SKIP_RUNNING, v).apply()

    fun delayMs(context: Context): Long =
        prefs(context).getLong(KEY_DELAY_MS, DELAYS_MS[0]).takeIf { it in DELAYS_MS } ?: DELAYS_MS[0]
    fun setDelayMs(context: Context, v: Long) = prefs(context).edit().putLong(KEY_DELAY_MS, v).apply()

    /** "1,5 s" / "1.5 s" style label */
    fun delayLabel(ms: Long): String =
        if (ms % 1000L == 0L) "${ms / 1000L} s"
        else String.format(java.util.Locale.getDefault(), "%.1f s", ms / 1000.0)

    private fun bootCount(context: Context): Int =
        try { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) } catch (_: Exception) { -1 }

    private fun packageOf(target: FavoriteTarget): String? = when (target) {
        is FavoriteTarget.App -> target.packageName
        is FavoriteTarget.Shortcut -> target.packageName
        else -> null
    }

    /** true = leave it alone (the option is on and the app already runs). */
    suspend fun shouldSkip(context: Context, target: FavoriteTarget): Boolean {
        if (!skipIfRunning(context)) return false
        val pkg = packageOf(target) ?: return false
        if (!pkg.matches(Regex("[A-Za-z0-9._]+"))) return false
        val (code, out, route) = ForkWifi.exec(context, "pidof $pkg")
        val pid = out.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && it.all { c -> c.isDigit() || c == ' ' } }
        if (pid != null) {
            AppLog.i("ForkStartupApp: $pkg already runs (pid $pid, via $route), not starting it again")
            return true
        }
        // another process of the app ("$pkg:service", a floating window): it runs as well
        val (psCode, psOut, _) = ForkWifi.exec(context, "ps -A -o PID,NAME")
        if (psCode == 0) {
            val other = psOut.lineSequence().map { it.trim() }
                .firstOrNull { line -> line.substringAfter(' ', "").trim().let { it == pkg || it.startsWith("$pkg:") } }
            if (other != null) {
                AppLog.i("ForkStartupApp: $pkg already runs ($other, via $route), not starting it again")
                return true
            }
        }
        if (code == 1 && out.isBlank()) {
            AppLog.i("ForkStartupApp: $pkg does not run (via $route), starting it")
            return false
        }
        // no answer from root / Self-ADB: once per boot
        val boot = bootCount(context)
        if (boot >= 0 && prefs(context).getInt(KEY_LAUNCH_BOOT, -2) == boot) {
            AppLog.i("ForkStartupApp: cannot check $pkg (code=$code via $route: ${out.take(80)}); it was started in this boot already, skipping")
            return true
        }
        AppLog.i("ForkStartupApp: cannot check $pkg (code=$code via $route), starting it once this boot")
        return false
    }

    fun launched(context: Context) {
        prefs(context).edit().putInt(KEY_LAUNCH_BOOT, bootCount(context)).apply()
    }
}
