package app.pocketmedia

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File

/** Single-screen UI built in code: no layouts, no AppCompat, tiny APK. */
class MainActivity : Activity() {

    private val app get() = PocketApp.instance
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var statusView: TextView
    private lateinit var qrView: ImageView
    private lateinit var toggleBtn: Button
    private lateinit var foldersBox: LinearLayout
    private lateinit var scanView: TextView

    private var lastQrText: String? = null
    private var lastFoldersKey: String? = null

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    // ------------------------------------------------------------------ UI

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        root.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 24f
        })

        statusView = TextView(this).apply { textSize = 16f; setPadding(0, dp(8), 0, dp(8)) }
        root.addView(statusView)

        qrView = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(200), dp(200)).apply { gravity = Gravity.CENTER_HORIZONTAL }
            visibility = View.GONE
        }
        root.addView(qrView)

        toggleBtn = Button(this).apply {
            setOnClickListener {
                if (ServerService.running) ServerService.stop(this@MainActivity)
                else ServerService.start(this@MainActivity)
                handler.postDelayed({ refresh() }, 600)
            }
        }
        root.addView(toggleBtn)

        root.addView(TextView(this).apply {
            text = "Media folders"
            textSize = 18f
            setPadding(0, dp(16), 0, dp(4))
        })
        foldersBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(foldersBox)

        root.addView(Button(this).apply {
            text = "Add folder (USB / SD card / picker)"
            setOnClickListener { pickFolder() }
        })
        root.addView(Button(this).apply {
            text = "Add internal folder (any, incl. Download)"
            setOnClickListener { addInternalFolder() }
        })

        root.addView(TextView(this).apply {
            text = "The system picker cannot choose Download or the internal storage root; use " +
                "\"Add internal folder\" for those (needs All files access). USB drives and SD cards " +
                "work with the picker, even at their root."
            textSize = 12f
            setPadding(0, dp(4), 0, 0)
        })

        scanView = TextView(this).apply { setPadding(0, dp(8), 0, dp(8)) }
        root.addView(scanView)

        root.addView(Button(this).apply {
            text = "Rescan library"
            setOnClickListener { Library.rescan(); refresh() }
        })
        root.addView(Button(this).apply {
            text = "Server settings"
            setOnClickListener { showSettings() }
        })
        root.addView(CheckBox(this).apply {
            text = "Start automatically on boot"
            isChecked = app.prefs.autoStart
            setOnCheckedChangeListener { _, checked -> app.prefs.autoStart = checked }
        })
        if (Build.VERSION.SDK_INT >= 23) {
            root.addView(Button(this).apply {
                text = "Allow running in background (battery)"
                setOnClickListener { requestBatteryExemption() }
            })
        }

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun refresh() {
        val running = ServerService.running
        val ip = NetUtil.localIp()
        val port = app.prefs.port
        val url = if (ip != null) "http://$ip:$port" else null

        statusView.text = when {
            running && url != null -> "Server running\n$url\n\nIn a Jellyfin app, pick this server from the discovered list or enter the address above."
            running -> "Server running, but no Wi-Fi/LAN address found. Connect to a network or enable the hotspot."
            else -> "Server stopped"
        }
        toggleBtn.text = if (running) "Stop server" else "Start server"

        if (running && url != null) {
            if (url != lastQrText) {
                qrView.setImageBitmap(QrCode.make(url, 480))
                lastQrText = url
            }
            qrView.visibility = View.VISIBLE
        } else {
            qrView.visibility = View.GONE
            lastQrText = null
        }

        scanView.text = if (ScanState.scanning) "Scanning... ${ScanState.found} files found"
        else "${app.db.count()} media files indexed"

        val folders = app.prefs.folders
        val key = folders.joinToString("|") { it.uri }
        if (key != lastFoldersKey) {
            lastFoldersKey = key
            foldersBox.removeAllViews()
            if (folders.isEmpty()) {
                foldersBox.addView(TextView(this).apply { text = "No folders yet. Add one to share." })
            }
            for (f in folders) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                row.addView(TextView(this).apply {
                    text = f.name
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(Button(this).apply {
                    text = "Remove"
                    setOnClickListener { removeFolder(f) }
                })
                foldersBox.addView(row)
            }
        }
    }

    // ------------------------------------------------------------------ actions

    private fun pickFolder() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        )
        try {
            startActivityForResult(i, REQ_TREE)
        } catch (e: Exception) {
            Toast.makeText(this, "No file picker available on this device", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_TREE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
            Toast.makeText(this, "Could not keep access to that folder", Toast.LENGTH_LONG).show()
            return
        }
        val current = app.prefs.folders
        if (current.none { it.uri == uri.toString() }) {
            app.prefs.folders = current + Prefs.Folder(uri.toString(), Storage.displayName(this, uri))
        }
        Library.rescan()
        refresh()
    }

    // ---- "All files access" mode: plain paths, in-app folder browser ------------------

    private fun hasAllFiles(): Boolean = when {
        Build.VERSION.SDK_INT >= 30 -> Environment.isExternalStorageManager()
        Build.VERSION.SDK_INT >= 23 ->
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        else -> true
    }

    private fun addInternalFolder() {
        if (hasAllFiles()) {
            showDirPicker(Environment.getExternalStorageDirectory())
            return
        }
        if (Build.VERSION.SDK_INT >= 30) {
            AlertDialog.Builder(this)
                .setTitle("All files access")
                .setMessage(
                    "To share folders such as Download, allow \"All files access\" for PocketMedia on the " +
                        "next screen, then come back and tap this button again."
                )
                .setPositiveButton("Open settings") { _, _ ->
                    try {
                        startActivity(
                            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
                        )
                    } catch (e: Exception) {
                        startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        } else {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), REQ_STORAGE)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_STORAGE && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            showDirPicker(Environment.getExternalStorageDirectory())
        }
    }

    private fun showDirPicker(dir: File) {
        val top = Environment.getExternalStorageDirectory()
        val subs = (dir.listFiles() ?: emptyArray())
            .filter { it.isDirectory && !it.name.startsWith(".") }
            .sortedBy { it.name.lowercase() }
        val parent = dir.parentFile
        val canGoUp = dir != top && parent != null
        val labels = ArrayList<String>()
        if (canGoUp) labels.add("[ .. up ]")
        subs.forEach { labels.add(it.name) }

        AlertDialog.Builder(this)
            .setTitle(dir.absolutePath)
            .setItems(labels.toTypedArray()) { _, which ->
                if (canGoUp && which == 0) showDirPicker(parent!!)
                else showDirPicker(subs[if (canGoUp) which - 1 else which])
            }
            .setPositiveButton("Select this folder") { _, _ -> addFileFolder(dir, top) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun addFileFolder(dir: File, top: File) {
        val uri = Uri.fromFile(dir).toString()
        val current = app.prefs.folders
        if (current.none { it.uri == uri }) {
            app.prefs.folders = current + Prefs.Folder(uri, if (dir == top) "Internal storage" else dir.name)
        }
        Library.rescan()
        refresh()
    }

    private fun removeFolder(f: Prefs.Folder) {
        try {
            contentResolver.releasePersistableUriPermission(Uri.parse(f.uri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) { /* already gone */ }
        app.prefs.folders = app.prefs.folders.filter { it.uri != f.uri }
        Library.rescan()
        refresh()
    }

    private fun showSettings() {
        val p = app.prefs
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        fun field(hint: String, value: String, type: Int = InputType.TYPE_CLASS_TEXT): EditText {
            val e = EditText(this).apply { setHint(hint); setText(value); inputType = type }
            box.addView(e)
            return e
        }
        val name = field("Server name", p.serverName)
        val user = field("Username", p.userName)
        val pass = field("Password (empty = open on your network)", p.password,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val port = field("Port", p.port.toString(), InputType.TYPE_CLASS_NUMBER)
        val ver = field("Reported Jellyfin version (advanced, e.g. 12.99.0)", p.reportedVersion)

        AlertDialog.Builder(this)
            .setTitle("Server settings")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                p.serverName = name.text.toString()
                p.userName = user.text.toString()
                p.password = pass.text.toString()
                p.reportedVersion = ver.text.toString()
                val newPort = port.text.toString().toIntOrNull()
                if (newPort != null && newPort in 1024..65535) p.port = newPort
                if (ServerService.running) ServerService.restart(this)
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun requestBatteryExemption() {
        if (Build.VERSION.SDK_INT < 23) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "Already allowed", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    companion object {
        private const val REQ_TREE = 42
        private const val REQ_STORAGE = 2
    }
}
