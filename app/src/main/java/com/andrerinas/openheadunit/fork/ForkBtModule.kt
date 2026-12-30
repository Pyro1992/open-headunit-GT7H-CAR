package com.andrerinas.openheadunit.fork

import android.content.Context
import android.content.pm.PackageManager
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.BluetoothHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private const val KEY_BT_OFF_IN_SESSION = "bt_off_in_session"
    private const val KEY_MODULE_ONLY = "module_only"
    /** The module was switched off for a session and not back on yet (survives a power cut). */
    private const val KEY_MODULE_LEFT_OFF = "module_left_off"
    private const val KEY_MODULE_OFF_REBOOT = "module_off_used_reboot"
    private const val KEY_RESTORE_MIGRATED = "restore_migrated_v8"
    private const val KEY_RESTORE_ONCE_V9 = "restore_once_v9"

    const val DEVICE = "/dev/BT_serial"
    const val STOCK_BT_PACKAGE = "com.szchoiceway.btsuite"

    /** Delay between starting OHU's module listener and reconnecting the phone. */
    const val CONNECT_AFTER_POKE_MS = 4_000L
    private const val AUTO_RECONNECT_DELAY_MS = 12_000L
    /** How long the phone gets to open Android Auto over a link it already has, before OHU cuts it. */
    private const val LISTEN_BEFORE_CUT_MS = 25_000L

    private val talkLock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Connect button shows a list of the module's paired phones. */
    fun picker(context: Context): Boolean = prefs(context).getBoolean(KEY_PICKER, false)
    fun setPicker(context: Context, v: Boolean) = prefs(context).edit().putBoolean(KEY_PICKER, v).apply()

    /** After the app starts, reconnect the last picked phone once OHU listens on the module. */
    fun autoReconnect(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO_RECONNECT, false)
    fun setAutoReconnect(context: Context, v: Boolean) =
        prefs(context).edit().putBoolean(KEY_AUTO_RECONNECT, v).apply()

    /**
     * Like the stock app's "close BT after AA connected" (btsuite: Zlink reports CONNECTED ->
     * "REBOOT0", or "BTEN=0" on dual-BT units; DISCONNECT -> "REBOOT1"/"BTEN=1"): switch the
     * module's Bluetooth off while wireless AA runs, so the phone takes calls on the car's own
     * Bluetooth (BMW CIC with its microphone) instead of the module, which has none.
     */
    fun btOffInSession(context: Context): Boolean = prefs(context).getBoolean(KEY_BT_OFF_IN_SESSION, false)
    fun setBtOffInSession(context: Context, v: Boolean) =
        prefs(context).edit().putBoolean(KEY_BT_OFF_IN_SESSION, v).apply()

    /**
     * "Only the Zlink module": during a session the module goes off, the unit's own Android
     * Bluetooth stays on (an OBD adapter hangs on it). Overrides the upstream switch
     * "disableBtDuringProjection", which turns the Android radio off.
     */
    fun moduleOnly(context: Context): Boolean =
        prefs(context).getBoolean(KEY_MODULE_ONLY, false) && deviceExists()
    fun setModuleOnly(context: Context, v: Boolean) =
        prefs(context).edit().putBoolean(KEY_MODULE_ONLY, v).apply()

    private fun androidBtOn(context: Context): Boolean? = try {
        BluetoothHelper.getBluetoothAdapter(context)?.isEnabled
    } catch (_: Exception) {
        null
    }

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
        // Two readers on the pty would take each other's replies.
        val (code, out, route) = talkLock.withLock { ForkWifi.exec(context, script) }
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

    /** Drop the phone the module holds (stays paired; the module may take it back by itself later). */
    suspend fun disconnect(context: Context): String = withContext(Dispatchers.IO) {
        talk(context, listOf("HFPDISC"), 2000L).second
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

    private suspend fun waitFor(timeoutMs: Long, cond: () -> Boolean): Boolean {
        var t = 0L
        while (t < timeoutMs) {
            if (cond()) return true
            delay(250)
            t += 250
        }
        return cond()
    }

    /**
     * Connect [phone] and start AA with it. [connectedMac] = the phone the module holds now.
     *
     * Order matters (test 2026-12-20): OHU's listener starts AA with whatever phone the module
     * holds within ~4 s. So for another phone the old one is dropped FIRST, then OHU listens,
     * then the picked phone gets its link. For the phone already held, listening is enough;
     * it only gets a fresh link if no session came.
     */
    fun pick(
        context: Context,
        phone: Phone,
        connectedMac: String?,
        poke: () -> Unit,
        isConnected: () -> Boolean,
    ) {
        val ctx = context.applicationContext
        remember(ctx, phone)
        scope.launch {
            if (phone.mac.equals(connectedMac, ignoreCase = true)) {
                AppLog.i("ForkBtModule: ${phone.name} is already on the module; listening only")
                withContext(Dispatchers.Main) { poke() }
                if (waitFor(LISTEN_BEFORE_CUT_MS, isConnected)) {
                    AppLog.i("ForkBtModule: session came without a fresh link")
                    return@launch
                }
                AppLog.i("ForkBtModule: no session, giving ${phone.name} a fresh link")
                talk(ctx, listOf("HFPDISC"), 2000L)
                talk(ctx, listOf("HFPCONN=${phone.mac}"), 2500L)
                return@launch
            }
            AppLog.i("ForkBtModule: switching to ${phone.name} (${phone.mac}); module held ${connectedMac ?: "no phone"}")
            if (connectedMac != null) talk(ctx, listOf("HFPDISC"), 2500L)
            withContext(Dispatchers.Main) { poke() }
            delay(CONNECT_AFTER_POKE_MS)
            if (isConnected()) {
                AppLog.i("ForkBtModule: a session started before the link; not touching it")
                return@launch
            }
            val (_, out) = talk(ctx, listOf("HFPCONN=${phone.mac}"), 2500L)
            if (out.contains("ERR", ignoreCase = true) && phone.index.isNotBlank()) {
                AppLog.i("ForkBtModule: HFPCONN by address refused, trying the list index ${phone.index}")
                talk(ctx, listOf("HFPCONN=${phone.index}"), 2500L)
            }
        }
    }

    /**
     * Remove [phone] from the module's paired list (btsuite deletePairdDev: "PLIST=" + param).
     * Tries the address first; if it is still listed, the list index. Never "0" (= all).
     */
    suspend fun unpair(context: Context, phone: Phone): Boolean = withContext(Dispatchers.IO) {
        val listed = { raw: String -> parse(raw).first.any { it.mac.equals(phone.mac, ignoreCase = true) } }
        if (phone.mac.equals(readState(context).connectedMac, ignoreCase = true)) {
            talk(context, listOf("HFPDISC"), 2000L)
        }
        talk(context, listOf("PLIST=${phone.mac}"), 1500L)
        var raw = talk(context, listOf("PLIST"), 1200L).second
        if (listed(raw) && phone.index.isNotBlank() && phone.index != "0") {
            AppLog.i("ForkBtModule: unpair by address left ${phone.mac} listed, trying index ${phone.index}")
            talk(context, listOf("PLIST=${phone.index}"), 1500L)
            raw = talk(context, listOf("PLIST"), 1200L).second
        }
        val gone = !listed(raw)
        AppLog.i("ForkBtModule: unpair ${phone.name} (${phone.mac}) -> ${if (gone) "removed" else "still listed"}")
        if (gone && phone.mac.equals(lastMac(context), ignoreCase = true)) {
            prefs(context).edit().remove(KEY_LAST_MAC).remove(KEY_LAST_NAME).apply()
        }
        gone
    }

    /**
     * Option "reconnect on start": the module links the phone during boot, long before OHU
     * listens, so the phone's AA attempt is lost. Once the service is up, drop and reconnect
     * the last picked phone, unless AA already runs.
     */
    @Volatile private var btOff = false
    @Volatile private var btOffUsedReboot = false
    @Volatile private var btOffAt = 0L
    @Volatile private var btOffBroken = false

    /** Watch sessions for [btOffInSession]. [connected] emits the live/not-live state. */
    fun watchSessions(context: Context, connected: kotlinx.coroutines.flow.Flow<Boolean>) {
        val ctx = context.applicationContext
        scope.launch {
            var job: kotlinx.coroutines.Job? = null
            connected.collect { live ->
                job?.cancel()
                job = if (live) scope.launch { sessionUp(ctx) } else scope.launch { sessionDown(ctx) }
            }
        }
    }

    private suspend fun sessionUp(ctx: Context) {
        val moduleOnly = moduleOnly(ctx)
        if ((!btOffInSession(ctx) && !moduleOnly) || btOff) return
        if (btOffBroken) {
            AppLog.i("ForkBtModule: BT-off-in-session skipped: it ended the last session")
            return
        }
        delay(6_000L) // let the session settle first; cancelled if it ends meanwhile
        AppLog.i("ForkBtModule: session runs, switching the module's Bluetooth off (calls go to the car)")
        btOff = true
        btOffAt = System.currentTimeMillis()
        btOffUsedReboot = false
        if (moduleOnly) AppLog.i("ForkBtModule: only the module; Android Bluetooth on=${androidBtOn(ctx)} before")
        prefs(ctx).edit().putBoolean(KEY_MODULE_LEFT_OFF, true).putBoolean(KEY_MODULE_OFF_REBOOT, false).apply()
        talk(ctx, listOf("BTEN=0"), 2000L)
        var hfp = parse(talk(ctx, listOf("HFPSTAT"), 1200L).second).third?.toIntOrNull() ?: 0
        if (moduleOnly && hfp >= 3) {
            // Give the softer command time before the module restart below.
            delay(3_000L)
            hfp = parse(talk(ctx, listOf("HFPSTAT"), 1200L).second).third?.toIntOrNull() ?: 0
        }
        if (hfp >= 3) {
            AppLog.i("ForkBtModule: BTEN=0 left the phone connected (HFPSTAT=$hfp), using REBOOT0 like single-BT units")
            btOffUsedReboot = true
            prefs(ctx).edit().putBoolean(KEY_MODULE_OFF_REBOOT, true).apply()
            talk(ctx, listOf("REBOOT0"), 1500L)
        }
        if (moduleOnly) {
            delay(2_000L)
            val on = androidBtOn(ctx)
            AppLog.i("ForkBtModule: module off (HFPSTAT was $hfp), Android Bluetooth on=$on after")
            if (on == false) BluetoothHelper.setBluetoothEnabled(ctx, true)
        }
    }

    private suspend fun sessionDown(ctx: Context) {
        if (!btOff) return
        val heldMs = System.currentTimeMillis() - btOffAt
        if (heldMs < 20_000L) {
            btOffBroken = true
            AppLog.w("ForkBtModule: the session ended ${heldMs / 1000}s after Bluetooth went off; not doing that again until the app restarts")
        }
        AppLog.i("ForkBtModule: session over, switching the module's Bluetooth back on")
        btOff = false
        talk(ctx, if (btOffUsedReboot) listOf("REBOOT1", "BTEN=1") else listOf("BTEN=1"), 1500L)
        prefs(ctx).edit().putBoolean(KEY_MODULE_LEFT_OFF, false).apply()
    }

    /**
     * The stock BT app does this when it opens the port (BTService: record set -> "BTEN=1" /
     * "REBOOT1"): if the module was switched off for a session and the car went off before the
     * session ended, the module stays off (REBOOT0 is kept by the module). Switch it back on.
     * Builds before zxw-8 did not remember it: when the option is on, restore once.
     */
    private suspend fun restoreIfLeftOff(ctx: Context) {
        val p = prefs(ctx)
        // v9: once for everyone, whatever the option says now (Kevin switched it off before the
        // first restore could run, 2026-12-21)
        val migrate = (!p.getBoolean(KEY_RESTORE_MIGRATED, false) && btOffInSession(ctx)) || !p.getBoolean(KEY_RESTORE_ONCE_V9, false)
        p.edit().putBoolean(KEY_RESTORE_MIGRATED, true).putBoolean(KEY_RESTORE_ONCE_V9, true).apply()
        if (!p.getBoolean(KEY_MODULE_LEFT_OFF, false) && !migrate) return
        val reboot = p.getBoolean(KEY_MODULE_OFF_REBOOT, false) || migrate
        AppLog.i("ForkBtModule: the module was left switched off by an earlier session${if (migrate) " (first start of this build)" else ""}; switching it back on")
        talk(ctx, if (reboot) listOf("REBOOT1", "BTEN=1") else listOf("BTEN=1"), 1500L)
        p.edit().putBoolean(KEY_MODULE_LEFT_OFF, false).putBoolean(KEY_MODULE_OFF_REBOOT, false).apply()
        if (reboot) delay(4_000L) // the module restarts
    }

    /** Settings button: switch the module back on the way btsuite does after BT-off (REBOOT1 + BTEN=1). */
    suspend fun resetModule(context: Context): String = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        AppLog.i("ForkBtModule: reset by hand: REBOOT1 + BTEN=1")
        val (_, out) = talk(ctx, listOf("REBOOT1", "BTEN=1"), 2000L)
        prefs(ctx).edit().putBoolean(KEY_MODULE_LEFT_OFF, false).putBoolean(KEY_MODULE_OFF_REBOOT, false).apply()
        delay(5_000L)
        val (_, after) = talk(ctx, listOf("VER", "HFPSTAT"), 1500L)
        "$out\n$after".trim()
    }

    fun onServiceStarted(context: Context, isConnected: () -> Boolean) {
        val ctx = context.applicationContext
        scope.launch {
            restoreIfLeftOff(ctx)
            if (!autoReconnect(ctx)) return@launch
            val mac = lastMac(ctx)
            if (mac.isBlank()) {
                AppLog.i("ForkBtModule: reconnect on start is on, but no phone was picked yet")
                return@launch
            }
            delay(AUTO_RECONNECT_DELAY_MS)
            if (isConnected()) {
                AppLog.i("ForkBtModule: AA already runs, no reconnect on start")
                return@launch
            }
            // Log 2026-12-21: cutting a link the phone already had, on every start, and again
            // 9 s later from the picker, left the phone no time to open AA. Phone already held:
            // give it time first, cut only if nothing comes.
            val held = readState(ctx).connectedMac
            if (mac.equals(held, ignoreCase = true)) {
                AppLog.i("ForkBtModule: reconnect on start: ${lastName(ctx)} is already on the module; waiting for it first")
                if (waitFor(LISTEN_BEFORE_CUT_MS, isConnected)) {
                    AppLog.i("ForkBtModule: session came without a fresh link")
                    return@launch
                }
            }
            if (isConnected()) return@launch
            AppLog.i("ForkBtModule: reconnect on start: ${lastName(ctx)} ($mac)")
            connect(ctx, Phone("", mac, lastName(ctx)))
        }
    }
}
