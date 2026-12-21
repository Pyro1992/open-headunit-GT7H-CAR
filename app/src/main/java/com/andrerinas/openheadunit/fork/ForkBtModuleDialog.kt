package com.andrerinas.openheadunit.fork

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleCoroutineScope
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.utils.AppLog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Fork-only phone picker for the ZXW/KSW Bluetooth module: big rows with the module's paired
 * phones (connect / unpair), pair a new phone, switch the stock Bluetooth app off/on, or
 * connect the old way.
 */
object ForkBtModuleDialog {

    private const val GREEN = 0xFF2E7D32.toInt()
    private const val RED = 0xFFB3261E.toInt()
    private const val ORANGE = 0xFFB86E00.toInt()
    private const val CARD = 0xFF2A2D31.toInt()
    private const val CARD_ACTIVE = 0xFF1B3A2A.toInt()

    private fun poke(context: Context) {
        ContextCompat.startForegroundService(
            context,
            Intent(context, AapService::class.java).setAction(AapService.ACTION_NATIVE_AA_POKE),
        )
    }

    private fun dp(context: Context, v: Int) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius.toFloat()
    }

    private fun bigButton(context: Context, text: String, color: Int, onClick: () -> Unit) = Button(context).apply {
        this.text = text
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        setTextColor(Color.WHITE)
        background = rounded(color, dp(context, 12))
        setPadding(dp(context, 20), 0, dp(context, 20), 0)
        minHeight = dp(context, 64)
        setOnClickListener { onClick() }
    }

    /** [onPlainConnect] = the old behaviour (connect without choosing). */
    fun show(context: Context, scope: LifecycleCoroutineScope, onPlainConnect: () -> Unit) {
        val loading = MaterialAlertDialogBuilder(context, R.style.DarkAlertDialog)
            .setTitle(R.string.fork_bt_picker_title)
            .setMessage(R.string.fork_bt_picker_loading)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        scope.launch {
            val stockOn = ForkBtModule.stockBtInstalled(context) && ForkBtModule.stockBtEnabled(context)
            val state = ForkBtModule.readState(context)
            if (!loading.isShowing) return@launch
            loading.dismiss()
            showList(context, scope, state, stockOn, onPlainConnect)
        }
    }

    private fun showList(
        context: Context,
        scope: LifecycleCoroutineScope,
        state: ForkBtModule.State,
        stockOn: Boolean,
        onPlainConnect: () -> Unit,
    ) {
        val pad = dp(context, 20)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(context, 8), pad, dp(context, 8))
        }
        var dialog: AlertDialog? = null

        val message = when {
            !state.ok -> context.getString(R.string.fork_bt_picker_error, state.error ?: "?")
            state.phones.isEmpty() && stockOn -> context.getString(R.string.fork_bt_picker_stock_steals)
            state.phones.isEmpty() -> context.getString(R.string.fork_bt_picker_empty)
            else -> null
        }
        if (message != null) {
            root.addView(TextView(context).apply {
                text = message
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setTextColor(0xFFFFB4AB.toInt())
                setPadding(0, 0, 0, dp(context, 12))
            })
        }

        // the last used phone first
        val lastMac = ForkBtModule.lastMac(context)
        for (phone in state.phones.sortedByDescending { it.mac.equals(lastMac, ignoreCase = true) }) {
            val connected = phone.mac.equals(state.connectedMac, ignoreCase = true)
            val last = phone.mac.equals(ForkBtModule.lastMac(context), ignoreCase = true)
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(if (connected) CARD_ACTIVE else CARD, dp(context, 14))
                setPadding(dp(context, 18), dp(context, 12), dp(context, 12), dp(context, 12))
                minimumHeight = dp(context, 88)
                isClickable = true
                setOnClickListener {
                    dialog?.dismiss()
                    connect(context, phone, state.connectedMac)
                }
            }
            val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(context).apply {
                text = phone.name
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.WHITE)
            })
            val sub = when {
                connected -> context.getString(R.string.fork_bt_row_connected)
                last -> context.getString(R.string.fork_bt_row_last)
                else -> context.getString(R.string.fork_bt_row_paired)
            }
            texts.addView(TextView(context).apply {
                text = sub
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(if (connected) 0xFF8BE0A4.toInt() else 0xFFB0B4BA.toInt())
            })
            row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(bigButton(context, context.getString(R.string.fork_bt_row_connect), GREEN) {
                dialog?.dismiss()
                connect(context, phone, state.connectedMac)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 64)).apply {
                marginEnd = dp(context, 10)
            })
            if (connected) {
                row.addView(bigButton(context, context.getString(R.string.fork_bt_row_disconnect), ORANGE) {
                    dialog?.dismiss()
                    AppLog.i("ForkBtModuleDialog: disconnect ${phone.name} (${phone.mac})")
                    scope.launch {
                        ForkBtModule.disconnect(context.applicationContext)
                        Toast.makeText(context, context.getString(R.string.fork_bt_disconnected, phone.name), Toast.LENGTH_SHORT).show()
                    }
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 64)).apply {
                    marginEnd = dp(context, 10)
                })
            }
            row.addView(bigButton(context, context.getString(R.string.fork_bt_row_unpair), RED) {
                confirmUnpair(context, scope, phone) {
                    dialog?.dismiss()
                    show(context, scope, onPlainConnect)
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 64)))
            root.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(context, 12)
            })
        }

        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(context, 8), 0, 0)
        }
        val lp = { LinearLayout.LayoutParams(0, dp(context, 64), 1f).apply { marginEnd = dp(context, 10) } }
        actions.addView(bigButton(context, context.getString(R.string.fork_bt_picker_pair_new), 0xFF3B5BA9.toInt()) {
            dialog?.dismiss()
            pair(context, scope)
        }, lp())
        // instead of "connect without picking": the phone used last time (remembered by the app)
        if (lastMac.isNotBlank()) {
            val lastPhone = state.phones.firstOrNull { it.mac.equals(lastMac, ignoreCase = true) }
                ?: ForkBtModule.Phone("", lastMac, ForkBtModule.lastName(context))
            actions.addView(bigButton(context, context.getString(R.string.fork_bt_picker_last_used, lastPhone.name.ifBlank { lastMac }), GREEN) {
                dialog?.dismiss()
                connect(context, lastPhone, state.connectedMac)
            }, LinearLayout.LayoutParams(0, dp(context, 64), 1f))
        }
        root.addView(actions)

        val scroll = ScrollView(context).apply { addView(root) }
        dialog = MaterialAlertDialogBuilder(context, R.style.DarkAlertDialog)
            .setTitle(R.string.fork_bt_picker_title)
            .setView(scroll)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        // Use most of the head unit's wide screen.
        dialog.window?.setLayout(
            (context.resources.displayMetrics.widthPixels * 0.8).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }

    private fun connect(context: Context, phone: ForkBtModule.Phone, connectedMac: String?) {
        AppLog.i("ForkBtModuleDialog: picked ${phone.name} (${phone.mac}), module holds ${connectedMac ?: "none"}")
        Toast.makeText(context, context.getString(R.string.fork_bt_picker_connecting, phone.name), Toast.LENGTH_LONG).show()
        val app = context.applicationContext
        ForkBtModule.pick(
            app, phone, connectedMac,
            poke = { poke(app) },
            isConnected = { App.provide(app).commManager.isConnected },
        )
    }

    private fun confirmUnpair(context: Context, scope: LifecycleCoroutineScope, phone: ForkBtModule.Phone, after: () -> Unit) {
        MaterialAlertDialogBuilder(context, R.style.DarkAlertDialog)
            .setTitle(R.string.fork_bt_unpair_title)
            .setMessage(context.getString(R.string.fork_bt_unpair_message, phone.name))
            .setPositiveButton(R.string.fork_bt_row_unpair) { _, _ ->
                scope.launch {
                    val ok = ForkBtModule.unpair(context, phone)
                    Toast.makeText(
                        context,
                        context.getString(if (ok) R.string.fork_bt_unpair_done else R.string.fork_bt_unpair_failed, phone.name),
                        Toast.LENGTH_LONG,
                    ).show()
                    after()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun pair(context: Context, scope: LifecycleCoroutineScope) {
        scope.launch {
            val out = ForkBtModule.startPairing(context)
            val pin = ForkBtModule.pinFrom(out) ?: "0000"
            val name = out.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("+NAME=") }?.substringAfter('=')
            MaterialAlertDialogBuilder(context, R.style.DarkAlertDialog)
                .setTitle(R.string.fork_bt_pair_title)
                .setMessage(context.getString(R.string.fork_bt_pair_message, name ?: "BT", pin))
                .setPositiveButton(R.string.fork_bt_pair_done) { _, _ ->
                    scope.launch { ForkBtModule.stopPairing(context) }
                }
                .setCancelable(false)
                .show()
        }
    }

    private fun toggleStock(context: Context, scope: LifecycleCoroutineScope, enable: Boolean) {
        scope.launch {
            val (ok, out) = ForkBtModule.setStockBtEnabled(context, enable)
            withContext(Dispatchers.Main) {
                val msg = if (ok) {
                    context.getString(if (enable) R.string.fork_bt_stock_enabled else R.string.fork_bt_stock_disabled)
                } else {
                    context.getString(R.string.fork_bt_picker_error, out.ifBlank { "root?" })
                }
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Settings: switch the stock Bluetooth app off/on with a confirmation. */
    fun confirmStockToggle(context: Context, scope: LifecycleCoroutineScope, onDone: () -> Unit) {
        val on = ForkBtModule.stockBtEnabled(context)
        MaterialAlertDialogBuilder(context, R.style.DarkAlertDialog)
            .setTitle(R.string.fork_bt_stock_title)
            .setMessage(if (on) R.string.fork_bt_stock_disable_confirm else R.string.fork_bt_stock_enable_confirm)
            .setPositiveButton(if (on) R.string.fork_bt_stock_disable else R.string.fork_bt_stock_enable) { _, _ ->
                scope.launch {
                    toggleStock(context, scope, !on)
                    kotlinx.coroutines.delay(1500)
                    onDone()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
