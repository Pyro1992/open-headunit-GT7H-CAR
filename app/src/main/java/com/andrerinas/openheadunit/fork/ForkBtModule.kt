package com.andrerinas.openheadunit.fork

import android.content.Context
import android.content.pm.PackageManager
import com.andrerinas.openheadunit.utils.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Fork-only: talk to the ZXW/KSW Bluetooth module the way the stock Bluetooth app
 * (com.szchoiceway.btsuite) does, so Open Headunit can list paired phones, pick one and
 * pair new ones itself.
 *
 * The module sits behind /dev/BT_serial, a pty the vendor "blink" daemon provides. Commands
 * are "AT+<CMD>\r\n" (btsuite BTService$SendThread.sendData); replies are "\r\n+<KEY>=...\r\n"
 * lines followed by "+OK", fields separated by byte 0xFF. Measured on GT7H-CAR (fw
 * BLINK_2161_RELEASE0): AT+PLIST -> "+PLIST=1<FF>2<FF>F42B8C863570<FF>Galaxy S24 Ultra" ... "+PLIST=E";
 * AT+HFPSTAT -> "+HFPSTAT=3" (3 = connected) and "+HFPDEV=<mac><FF><name>".
 *
 * Needs root. While btsuite runs it reads the same pty and takes the replies, so listing only
 * works with btsuite disabled (it can be switched off and on from here).
 *
 * Everything is off by default, which keeps upstream's behaviour.
 */
object ForkBtModule {

    private const val PREFS = "fork_bt_module"
    private const val KEY_PICKER = "phone_picker"
    private const val KEY_AUTO_RECONNECT = "auto_reconnect_on_start"
    private const val KEY_LAST_MAC = "last_mac"
    private const val KEY_LAST_NAME = "last_name"

    const val DEVICE = "/dev/BT_serial"
    const val STOCK_BT_PACKAGE = "com.szchoiceway.btsuite"

    /** Delay between starting OHU's module listener and reconnecting the phone. */
    const val CONNECT_AFTER_POKE_MS = 4_000L
    private const val AUTO_RECONNECT_DELAY_MS = 12_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Connect button shows a list of the module's paired phones. */
    fun picker(context: Context): Boolean = prefs(context).getBoolean(KEY_PICKER, false)
    fun setPicker(context: Context, v: Boolean) = prefs(context).edit().putBoolean(KEY_PICKER, v).apply()

    /** After the app starts, reconnect the last picked phone once OHU listens on the module. */
    fun autoReconnect(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO_RECONNECT, false)
    fun setAutoReconnect(context: Context, v: Boolean) =
        prefs(context).edit().putBoolean(KEY_AUTO_RECONNECT, v).apply()

    fun lastMac(context: Context): String = prefs(context).getString(KEY_LAST_MAC, "") ?: ""
    fun lastName(context: Context): String = prefs(context).getString(KEY_LAST_NAME, "") ?: ""
    private fun remember(context: Context, phone: Phone) =
        prefs(context).edit().putString(KEY_LAST_MAC, phone.mac).putString(KEY_LAST_NAME, phone.name).apply()

    data class Phone(val index: String, val mac: String, val name: String)

    data class State(
        val ok: Boolean,
        val phones: List<Phone>,
        val connectedMac: String?,
        val hfpState: String?,
        val raw: String,
        val error: String? = null,
    )

    fun deviceExists(): Boolean = File(DEVICE).exists()

    fun stockBtInstalled(context: Context): Boolean = try {
        context.packageManager.getApplicationInfo(STOCK_BT_PACKAGE, PackageManager.MATCH_DISABLED_COMPONENTS)
        true
    } catch (_: Exception) {
        false
    }

    fun stockBtEnabled(context: Context): Boolean = try {
        when (context.packageManager.getApplicationEnabledSetting(STOCK_BT_PACKAGE)) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT ->
                context.packageManager.getApplicationInfo(STOCK_BT_PACKAGE, PackageManager.MATCH_DISABLED_COMPONENTS).enabled
            else -> false
        }
    } catch (_: Exception) {
        false
    }

    /** Switch the stock Bluetooth app off (it steals the module's replies) or back on. */
    suspend fun setStockBtEnabled(context: Context, enabled: Boolean): Pair<Boolean, String> {
        val cmd = if (enabled) {
            "pm enable --user 0 $STOCK_BT_PACKAGE ; am startservice -n $STOCK_BT_PACKAGE/.BTService"
        } else {
            "pm disable-user --user 0 $STOCK_BT_PACKAGE ; am force-stop $STOCK_BT_PACKAGE"
        }
        val (code, out, route) = ForkWifi.exec(context, cmd)
        AppLog.i("ForkBtModule: stock Bluetooth app ${if (enabled) "enabled" else "disabled"} via $route, code=$code: $out")
        return Pair(code == 0, out)
    }

    private fun sq(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /**
     * Send [cmds] (without "AT+") and collect what the module answers within [waitPerCmdMs]
     * per command. Runs one root shell script; 0xFF separators come back as '|'.
     */
    suspend fun talk(context: Context, cmds: List<String>, waitPerCmdMs: Long = 1200L): Pair<Boolean, String> {
        val sleep = String.format(java.util.Locale.US, "%.1f", waitPerCmdMs / 1000.0)
        val sends = cmds.joinToString(" ; ") { c -> "printf 'AT+%s\\r\\n' ${sq(c)} > $DEVICE ; sleep $sleep" }
        val script = "D=$DEVICE ; F=/data/local/tmp/ohu_bt_\$\$.txt ; " +
            "[ -e \$D ] || { echo 'NO_DEVICE' ; exit 3 ; } ; " +
            "cat \$D > \$F 2>/dev/null & P=\$! ; sleep 0.2 ; $sends ; sleep 0.3 ; kill \$P 2>/dev/null ; " +
            "{ tr '\\377' '|' < \$F 2>/dev/null || cat \$F ; } ; rm -f \$F"
        val (code, out, route) = ForkWifi.exec(context, script)
        AppLog.i("ForkBtModule: [${cmds.joinToString(",")}] via $route code=$code -> ${out.replace('\n', ' ').take(600)}")
        return Pair(code == 0 && route == "root", out)
    }

    private fun fields(value: String): List<String> =
        value.split('|', '\uFFFD').map { it.trim() }

    fun parse(raw: String): Triple<List<Phone>, String?, String?> {
        val phones = mutableListOf<Phone>()
        var connected: String? = null
        var hfp: String? = null
        raw.lineSequence().map { it.trim() }.filter { it.startsWith("+") }.forEach { line ->
            val key = line.substringBefore('=').removePrefix("+")
            val value = line.substringAfter('=', "")
            when (key) {
                "PLIST" -> if (value != "E") {
                    val f = fields(value)
                    // index, type, mac, name (name may be missing)
                    val mac = f.firstOrNull { it.length == 12 && it.all { c -> c.isLetterOrDigit() } }
                    if (mac != null) {
                        val name = f.drop(f.indexOf(mac) + 1).joinToString(" ").ifBlank { mac }
                        if (phones.none { it.mac == mac }) phones.add(Phone(f.firstOrNull() ?: "", mac, name))
                    }
                }
                "HFPSTAT" -> hfp = value
                "HFPDEV" -> connected = fields(value).firstOrNull()?.takeIf { it.length == 12 }
            }
        }
        return Triple(phones, connected, hfp)
    }

    suspend fun readState(context: Context): State = withContext(Dispatchers.IO) {
        if (!deviceExists()) return@withContext State(false, emptyList(), null, null, "", "no $DEVICE on this unit")
        val (ok, raw) = talk(context, listOf("PLIST", "HFPSTAT"))
        if (!ok) return@withContext State(false, emptyList(), null, null, raw, "root shell failed")
        val (phones, connected, hfp) = parse(raw)
        // HFPSTAT 3+ = connected on this firmware; below that HFPDEV may name the last phone.
        val conn = if ((hfp?.toIntOrNull() ?: 0) >= 3) connected else null
        State(true, phones, conn, hfp, raw)
    }

    /** Drop the current phone, then connect [phone]: its phone sees a fresh link and starts AA. */
    suspend fun connect(context: Context, phone: Phone): String = withContext(Dispatchers.IO) {
        remember(context, phone)
        val (_, out1) = talk(context, listOf("HFPDISC"), 2000L)
        var (_, out2) = talk(context, listOf("HFPCONN=${phone.mac}"), 2500L)
        if (out2.contains("ERR", ignoreCase = true) && phone.index.isNotBlank()) {
            AppLog.i("ForkBtModule: HFPCONN by address refused, trying the list index ${phone.index}")
            out2 = talk(context, listOf("HFPCONN=${phone.index}"), 2500L).second
        }
        "$out1\n$out2".trim()
    }

    /** Make the module visible for a new phone (PIN as the module reports it, usually 0000). */
    suspend fun startPairing(context: Context): String = withContext(Dispatchers.IO) {
        talk(context, listOf("PAIR=1", "PIN", "NAME"), 1500L).second
    }

    suspend fun stopPairing(context: Context): String = withContext(Dispatchers.IO) {
        talk(context, listOf("PAIR=0"), 800L).second
    }

    fun pinFrom(raw: String): String? =
        raw.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("+PIN=") }?.substringAfter('=')?.trim()

    /** Connect [phone] a little after OHU's module listener was started (the caller pokes first). */
    fun connectSoon(context: Context, phone: Phone) {
        val ctx = context.applicationContext
        scope.launch {
            delay(CONNECT_AFTER_POKE_MS)
            AppLog.i("ForkBtModule: reconnecting ${phone.name} (${phone.mac}) now that OHU listens on the module")
            connect(ctx, phone)
        }
    }

    /**
     * Option "reconnect on start": the module links the phone during boot, long before OHU
     * listens, so the phone's AA attempt is lost. Once the service is up, drop and reconnect
     * the last picked phone, unless AA already runs.
     */
    fun onServiceStarted(context: Context, isConnected: () -> Boolean) {
        if (!autoReconnect(context)) return
        val mac = lastMac(context)
        if (mac.isBlank()) {
            AppLog.i("ForkBtModule: reconnect on start is on, but no phone was picked yet")
            return
        }
        val ctx = context.applicationContext
        scope.launch {
            delay(AUTO_RECONNECT_DELAY_MS)
            if (isConnected()) {
                AppLog.i("ForkBtModule: AA already runs, no reconnect on start")
                return@launch
            }
            AppLog.i("ForkBtModule: reconnect on start: ${lastName(ctx)} ($mac)")
            connect(ctx, Phone("", mac, lastName(ctx)))
        }
    }
}
