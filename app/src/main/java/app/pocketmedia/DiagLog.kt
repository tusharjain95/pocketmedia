package app.pocketmedia

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent diagnostic log for one session (one app process). The file survives the app being killed,
 * and the previous session is kept, so "it suddenly stopped" can be diagnosed afterwards. One tap in
 * the app exports it together with a device/network/battery snapshot. Never records passwords or tokens.
 */
object DiagLog {
    private const val MAX_BYTES = 2_000_000L

    private var dir: File? = null
    private var out: BufferedWriter? = null
    private var written = 0L
    private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US)

    private var lastKey = ""
    private var lastLine = ""
    private var repeats = 0

    @Synchronized
    fun init(ctx: Context) {
        if (dir != null) return
        val d = File(ctx.filesDir, "diag").apply { mkdirs() }
        dir = d
        val cur = File(d, "session.log")
        val prev = File(d, "previous.log")
        if (cur.exists() && cur.length() > 0) { prev.delete(); cur.renameTo(prev) }
        open(cur)
        add("PROCESS STARTED (${stamp.format(Date())})")
    }

    private fun open(f: File) {
        try { out?.close() } catch (e: Exception) { /* ignore */ }
        out = BufferedWriter(FileWriter(f, true))
        written = f.length()
    }

    /** Adds one line. Identical consecutive lines (ignoring time and durations) are collapsed. */
    @Synchronized
    fun add(line: String) {
        val key = line.replace(Regex("""\d+ms"""), "Nms").replace(Regex("""^\d\d:\d\d:\d\d """), "")
        if (key == lastKey) { repeats++; lastLine = line; return }
        flushRepeat()
        lastKey = key
        write(line)
    }

    private fun flushRepeat() {
        if (repeats > 0) write("  ^ same request repeated $repeats more time(s); last: $lastLine".take(400))
        repeats = 0
    }

    private fun write(line: String) {
        val o = out ?: return
        try {
            val l = clock.format(Date()) + " " + line + "\n"
            o.write(l); o.flush()
            written += l.length
            if (written > MAX_BYTES) {
                val f = File(dir, "session.log")
                o.close(); f.delete(); open(f)
                out?.write("-- log rolled over (older lines dropped) --\n")
            }
        } catch (e: Exception) { /* logging must never break the server */ }
    }

    fun error(what: String, e: Throwable) {
        add("ERROR $what: $e\n" + e.stackTrace.take(8).joinToString("\n") { "    at $it" })
    }

    // ---- snapshot ---------------------------------------------------------------

    @Suppress("DEPRECATION")
    private fun env(ctx: Context): String {
        val sb = StringBuilder()
        try {
            val bi = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (bi != null) {
                val lvl = bi.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / maxOf(1, bi.getIntExtra(BatteryManager.EXTRA_SCALE, 100))
                sb.append("battery=$lvl%").append(if (bi.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) "(charging) " else " ")
            }
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            sb.append("powerSave=${pm.isPowerSaveMode} ")
            if (Build.VERSION.SDK_INT >= 23) {
                sb.append("doze=${pm.isDeviceIdleMode} ")
                sb.append("batteryOptIgnored=${pm.isIgnoringBatteryOptimizations(ctx.packageName)} ")
            }
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            sb.append("ramFree=${mi.availMem shr 20}MB/${mi.totalMem shr 20}MB lowMem=${mi.lowMemory} ")
            val rt = Runtime.getRuntime()
            sb.append("heap=${(rt.totalMemory() - rt.freeMemory()) shr 20}/${rt.maxMemory() shr 20}MB threads=${Thread.activeCount()} ")
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            sb.append("net=${cm.activeNetworkInfo?.typeName ?: "none"}/${cm.activeNetworkInfo?.detailedState ?: "-"} ")
            sb.append("ip=${NetUtil.localIp()} ")
            val wi = (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo
            if (wi != null) {
                sb.append("wifi(rssi=${wi.rssi}dBm link=${wi.linkSpeed}Mbps")
                if (Build.VERSION.SDK_INT >= 21) sb.append(" freq=${wi.frequency}MHz")
                sb.append(") ")
            }
        } catch (e: Exception) {
            sb.append("(env error: $e)")
        }
        return sb.toString().trim()
    }

    /** One line every minute while serving. A gap in these lines means the whole process was frozen or killed. */
    fun heartbeat(ctx: Context) = add("HEARTBEAT " + env(ctx))

    private fun read(name: String): String =
        try { File(dir, name).takeIf { it.exists() }?.readText() ?: "(none)\n" } catch (e: Exception) { "(unreadable: $e)\n" }

    @Synchronized
    fun report(ctx: Context, prefs: Prefs, db: MediaDb): String {
        flushRepeat()
        val sb = StringBuilder()
        sb.append("PocketMedia diagnostic log\n")
        sb.append("exported: ${stamp.format(Date())}\n")
        try {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            sb.append("app: ${pi.versionName} (build ${pi.versionCode})\n")
        } catch (e: Exception) { /* ignore */ }
        sb.append("device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.SUPPORTED_ABIS.joinToString()}\n")
        sb.append("now: ${env(ctx)}\n")
        if (Build.VERSION.SDK_INT >= 30) sb.append("allFilesAccess: ${Environment.isExternalStorageManager()}\n")
        val pwState = when (prefs.passwordState) {
            Prefs.PasswordState.NONE -> "none"
            Prefs.PasswordState.SET -> "set"
            Prefs.PasswordState.LOCKED -> "locked (keystore key lost)"
        }
        sb.append("server: running=${ServerService.running} port=${prefs.port} name='${prefs.serverName}' " +
            "reportedVersion=${prefs.reportedVersion} user='${prefs.userName}' password=$pwState autoStart=${prefs.autoStart}\n")
        sb.append("scan: running=${ScanState.running.get()} found=${ScanState.found}\n")
        try {
            val vids = db.lightVideos(null)
            val eps = vids.count { Shows.parse(it.name) != null }
            sb.append("index: ${db.count()} items (${vids.size} videos, $eps look like episodes)\n")
        } catch (e: Exception) { sb.append("index: error $e\n") }
        prefs.folders.forEach {
            val kind = if (it.uri.startsWith("file:")) "path" else "SAF"
            sb.append("folder: '${it.name}' [$kind] ${it.uri.take(120)}\n")
        }
        sb.append("\n===== THIS SESSION =====\n").append(read("session.log"))
        sb.append("\n===== PREVIOUS SESSION (ended before this one started; if it stops abruptly with no 'SERVICE DESTROYED' line, the app was killed) =====\n")
            .append(read("previous.log"))
        return sb.toString()
    }
}
