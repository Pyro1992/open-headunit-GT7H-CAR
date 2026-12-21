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
 * Check: "pidof <package>" through root (or Self-ADB). If neither works, launch at most once per
 * boot (Settings.Global.BOOT_COUNT). Off by default, which keeps upstream's behaviour.
 */
object ForkStartupApp {

    private const val PREFS = "fork_startup_app"
    private const val KEY_SKIP_RUNNING = "skip_if_running"
    private const val KEY_LAUNCH_BOOT = "launched_in_boot"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun skipIfRunning(context: Context): Boolean = prefs(context).getBoolean(KEY_SKIP_RUNNING, false)
    fun setSkipIfRunning(context: Context, v: Boolean) =
        prefs(context).edit().putBoolean(KEY_SKIP_RUNNING, v).apply()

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
