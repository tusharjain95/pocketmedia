package app.pocketmedia

import android.app.Application

class PocketApp : Application() {
    lateinit var prefs: Prefs
        private set
    lateinit var db: MediaDb
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        DiagLog.init(this)
        prefs = Prefs(this)
        db = MediaDb(this)
    }

    companion object {
        lateinit var instance: PocketApp
            private set
    }
}
