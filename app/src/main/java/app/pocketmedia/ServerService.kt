package app.pocketmedia

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Foreground service that keeps the HTTP server and discovery responder alive. */
class ServerService : Service() {

    private var http: MediaHttpServer? = null
    private var discovery: Discovery? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var scheduler: ScheduledExecutorService? = null
    private var receiverRegistered = false

    private val mediaReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // USB/SD volume came or went: rescan shortly after it settles.
            scheduler?.schedule({ Library.rescan() }, 5, TimeUnit.SECONDS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        DiagLog.add("SERVICE: start command action=${intent?.action ?: "start"} (flags=$flags)")
        when (intent?.action) {
            ACTION_STOP -> {
                stopServer()
                stopForeground(true)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                stopServer()
                enterForeground()
                startServer()
            }
            else -> {
                enterForeground()
                if (http == null) startServer()
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        DiagLog.add("SERVICE: app removed from recents (service keeps running)")
        super.onTaskRemoved(rootIntent)
    }

    override fun onLowMemory() {
        DiagLog.add("SERVICE: system low-memory warning")
        super.onLowMemory()
    }

    override fun onTrimMemory(level: Int) {
        DiagLog.add("SERVICE: trim memory level=$level")
        super.onTrimMemory(level)
    }

    override fun onDestroy() {
        DiagLog.add("SERVICE DESTROYED")
        stopServer()
        super.onDestroy()
    }

    // ------------------------------------------------------------------

    @Suppress("DEPRECATION")
    private fun startServer() {
        val app = PocketApp.instance
        try {
            http = MediaHttpServer(this, app.prefs, app.db).also { it.startServer() }
        } catch (e: IOException) {
            Log.e(TAG, "cannot start HTTP server (port in use?)", e)
            DiagLog.error("cannot start HTTP server (port in use?)", e)
            running = false
            stopSelf()
            return
        }
        discovery = Discovery(app.prefs).also { it.isDaemon = true; it.start() }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pocketmedia:server").apply {
            setReferenceCounted(false); acquire()
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "pocketmedia:wifi").apply {
            setReferenceCounted(false); acquire()
        }
        multicastLock = wm.createMulticastLock("pocketmedia:mc").apply {
            setReferenceCounted(false); acquire()
        }

        scheduler = Executors.newSingleThreadScheduledExecutor().also {
            it.scheduleWithFixedDelay({ Library.rescan() }, 0, 30, TimeUnit.MINUTES)
            it.scheduleWithFixedDelay({ DiagLog.heartbeat(applicationContext) }, 0, 60, TimeUnit.SECONDS)
        }
        DiagLog.add("SERVER STARTED on port ${app.prefs.port}")
        try {
            val f = IntentFilter().apply {
                addAction(Intent.ACTION_MEDIA_MOUNTED)
                addAction(Intent.ACTION_MEDIA_UNMOUNTED)
                addAction(Intent.ACTION_MEDIA_REMOVED)
                addDataScheme("file")
            }
            registerReceiver(mediaReceiver, f)
            receiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "media receiver not registered: ${e.message}")
        }
        running = true
    }

    private fun stopServer() {
        running = false
        try { http?.stop() } catch (e: Exception) { /* ignore */ }
        http = null
        discovery?.shutdown()
        discovery = null
        scheduler?.shutdownNow()
        scheduler = null
        try { wake?.takeIf { it.isHeld }?.release() } catch (e: Exception) { /* ignore */ }
        try { wifiLock?.takeIf { it.isHeld }?.release() } catch (e: Exception) { /* ignore */ }
        try { multicastLock?.takeIf { it.isHeld }?.release() } catch (e: Exception) { /* ignore */ }
        wake = null; wifiLock = null; multicastLock = null
        if (receiverRegistered) {
            try { unregisterReceiver(mediaReceiver) } catch (e: Exception) { /* ignore */ }
            receiverRegistered = false
        }
    }

    private fun enterForeground() {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    @Suppress("DEPRECATION")
    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val immutable = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or immutable
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ServerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or immutable
        )
        val ip = NetUtil.localIp()
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        b.setContentTitle(getString(R.string.app_name))
            .setContentText(if (ip != null) "Serving at http://$ip:${PocketApp.instance.prefs.port}" else "Serving")
            .setSmallIcon(R.drawable.ic_stat)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(R.drawable.ic_stat, "Stop", stop)
        return b.build()
    }

    companion object {
        const val ACTION_STOP = "app.pocketmedia.STOP"
        const val ACTION_RESTART = "app.pocketmedia.RESTART"
        private const val CHANNEL = "server"
        private const val NOTIF_ID = 1
        private const val TAG = "ServerService"

        @Volatile
        var running = false
            private set

        fun start(ctx: Context) = launch(ctx, null)

        fun restart(ctx: Context) = launch(ctx, ACTION_RESTART)

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, ServerService::class.java).setAction(ACTION_STOP))
        }

        private fun launch(ctx: Context, action: String?) {
            val i = Intent(ctx, ServerService::class.java)
            if (action != null) i.action = action
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
    }
}
