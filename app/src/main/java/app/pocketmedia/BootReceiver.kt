package app.pocketmedia

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Also restart after an app update, which otherwise leaves the server stopped.
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!PocketApp.instance.prefs.autoStart) return
        try {
            ServerService.start(context)
        } catch (e: Exception) {
            Log.w("BootReceiver", "could not auto-start: ${e.message}")
        }
    }
}
