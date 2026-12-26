package com.andrerinas.openheadunit.fork

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.connection.ConnectionStage
import com.andrerinas.openheadunit.connection.ConnectionStageTracker
import com.andrerinas.openheadunit.main.MainActivity
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.ToastUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fork-only: say so when the phone is on the ZBT module (calls and music work) but never opens
 * the Android Auto channel. Seen 2026-12-26: rebooting the unit and resetting the module changed
 * nothing, restarting the phone fixed it.
 *
 * On the ZBT route upstream reports "phone answered" as soon as OHU starts a handshake, also for a
 * blind one nobody hears. With this option the pill stays on "waking" until a message really came.
 *
 * Off by default, which keeps upstream's behaviour.
 */
object ForkSilentPhone {

    private const val PREFS = "fork_silent_phone"
    private const val KEY_ENABLED = "hint_enabled"
    private const val CHANNEL = "fork_silent_phone"
    private const val NOTIFICATION_ID = 7301

    /** Failed handshakes in a row without a single phone message before the hint is considered. */
    const val FAILURES_BEFORE_HINT = 3

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val silentFailures = AtomicInteger(0)
    private val checking = AtomicBoolean(false)
    @Volatile private var shown = false

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)
    fun setEnabled(context: Context, v: Boolean) = prefs(context).edit().putBoolean(KEY_ENABLED, v).apply()

    /** What the pill shows when a handshake on the module begins. */
    fun openingStage(context: Context): ConnectionStage =
        if (enabled(context)) ConnectionStage.WAKING_PHONE else ConnectionStage.PHONE_ANSWERED

    /** A real message from the phone arrived. */
    fun phoneAnswered(context: Context) {
        silentFailures.set(0)
        if (!enabled(context)) return
        ConnectionStageTracker.report(ConnectionStage.PHONE_ANSWERED)
        if (shown) {
            shown = false
            notificationManager(context)?.cancel(NOTIFICATION_ID)
        }
    }

    /** A handshake on the module ran into its deadline without one message from the phone. */
    fun handshakeUnanswered(context: Context, isConnected: () -> Boolean) {
        val ctx = context.applicationContext
        if (!enabled(ctx)) return
        val n = silentFailures.incrementAndGet()
        AppLog.i("ForkSilentPhone: handshake $n in a row without any message from the phone")
        if (n < FAILURES_BEFORE_HINT || shown || !checking.compareAndSet(false, true)) return
        scope.launch {
            try {
                // An empty car looks the same to the handshake, so ask the module who it holds.
                val state = ForkBtModule.readState(ctx)
                val name = state.phones.firstOrNull { it.mac.equals(state.connectedMac, ignoreCase = true) }?.name
                    ?: state.connectedMac
                if (name == null) {
                    AppLog.i("ForkSilentPhone: no hint, module names no connected phone (ok=${state.ok}, HFPSTAT=${state.hfpState}, ${state.error})")
                    return@launch
                }
                // The phone may have answered while the module was being asked.
                if (isConnected() || silentFailures.get() == 0) return@launch
                shown = true
                AppLog.w("ForkSilentPhone: $name is connected over Bluetooth but does not start Android Auto; showing the hint")
                withContext(Dispatchers.Main) { show(ctx, name) }
            } catch (e: Exception) {
                AppLog.w("ForkSilentPhone: check failed: ${e.message}")
            } finally {
                checking.set(false)
            }
        }
    }

    private fun notificationManager(context: Context) =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    private fun show(ctx: Context, name: String) {
        val text = ctx.getString(R.string.fork_silent_phone_text, name)
        ToastUtils.showToast(ctx, text, Toast.LENGTH_LONG, force = true)
        val nm = notificationManager(ctx) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, ctx.getString(R.string.fork_silent_phone_title), NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        val open = PendingIntent.getActivity(
            ctx, NOTIFICATION_ID, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags
        )
        nm.notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_aa)
                .setContentTitle(ctx.getString(R.string.fork_silent_phone_title))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build()
        )
    }
}
