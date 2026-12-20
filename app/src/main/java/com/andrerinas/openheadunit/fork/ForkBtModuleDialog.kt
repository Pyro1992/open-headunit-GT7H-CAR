package com.andrerinas.openheadunit.fork

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleCoroutineScope
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.utils.AppLog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Fork-only phone picker for the ZXW/KSW Bluetooth module: lists the module's paired phones,
 * connects the chosen one (OHU starts listening first, then the phone gets a fresh link and
 * starts AA), pairs a new phone, and can switch the stock Bluetooth app off/on.
 */
object ForkBtModuleDialog {

    private fun poke(context: Context) {
        ContextCompat.startForegroundService(
            context,
            Intent(context, AapService::class.java).setAction(AapService.ACTION_NATIVE_AA_POKE),
        )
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
        val phones = state.phones
        val labels = phones.map { p ->
            val mark = when {
                p.mac.equals(state.connectedMac, ignoreCase = true) -> context.getString(R.string.fork_bt_picker_connected)
                p.mac.equals(ForkBtModule.lastMac(context), ignoreCase = true) -> context.getString(R.string.fork_bt_picker_last)
                else -> ""
            }
            "${p.name}$mark"
        }.toMutableList()
        val pairIndex = labels.size
        labels.add(context.getString(R.string.fork_bt_picker_pair_new))
        val stockIndex = labels.size
        labels.add(context.getString(if (stockOn) R.string.fork_bt_stock_disable else R.string.fork_bt_stock_enable))

        val message = when {
            !state.ok -> context.getString(R.string.fork_bt_picker_error, state.error ?: "?")
            phones.isEmpty() && stockOn -> context.getString(R.string.fork_bt_picker_stock_steals)
            phones.isEmpty() -> context.getString(R.string.fork_bt_picker_empty)
            else -> null
        }

        val b = MaterialAlertDialogBuilder(context, R.style.DarkAlertDialog)
            .setTitle(R.string.fork_bt_picker_title)
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which < phones.size -> connect(context, phones[which])
                    which == pairIndex -> pair(context, scope)
                    which == stockIndex -> toggleStock(context, scope, !stockOn)
                }
            }
            .setNeutralButton(R.string.fork_bt_picker_plain) { _, _ -> onPlainConnect() }
            .setNegativeButton(android.R.string.cancel, null)
        // setItems and setMessage exclude each other; put a problem in the title row instead.
        if (message != null) b.setTitle(context.getString(R.string.fork_bt_picker_title) + "\n" + message)
        b.show()
    }

    private fun connect(context: Context, phone: ForkBtModule.Phone) {
        AppLog.i("ForkBtModuleDialog: picked ${phone.name} (${phone.mac}); starting OHU's module listener first")
        Toast.makeText(context, context.getString(R.string.fork_bt_picker_connecting, phone.name), Toast.LENGTH_LONG).show()
        poke(context)
        ForkBtModule.connectSoon(context, phone)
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
