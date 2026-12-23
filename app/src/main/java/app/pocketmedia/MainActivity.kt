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
        root.addView(Button(this).apply {
            text = "Export settings (to set up another device)"
            setOnClickListener { askExport() }
        })
        root.addView(Button(this).apply {
            text = "Import settings from file"
            setOnClickListener { askImport() }
        })
        root.addView(Button(this).apply {
            text = "Back up everything (index + watch state)"
            setOnClickListener { askBackup() }
        })
        root.addView(Button(this).apply {
            text = "Restore from backup"
            setOnClickListener { askRestore() }
        })
        root.addView(Button(this).apply {
            text = "Export diagnostic log (for troubleshooting)"
            setOnClickListener { exportLog() }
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

        val problem = app.prefs.lastStartProblem
        statusView.text = when {
            running && url != null -> "Server running\n$url\n\nIn a Jellyfin app, pick this server from the discovered list or enter the address above."
            running -> "Server running, but no Wi-Fi/LAN address found. Connect to a network or enable the hotspot."
            problem.isNotEmpty() -> "Server stopped\n\n$problem"
            else -> "Server stopped"
        }
        val warning = app.prefs.lastStartWarning
        if (running && warning.isNotEmpty()) statusView.text = statusView.text.toString() + "\n\n" + warning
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
        val unavailable = app.prefs.unavailableFolders
        val key = folders.joinToString("|") { it.uri + if (it.uri in unavailable) "!" else "" }
        if (key != lastFoldersKey) {
            lastFoldersKey = key
            foldersBox.removeAllViews()
            if (folders.isEmpty()) {
                foldersBox.addView(TextView(this).apply { text = "No folders yet. Add one to share." })
            }
            for (f in folders) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                row.addView(TextView(this).apply {
                    text = if (f.uri in unavailable) "${f.name} (unavailable - plug it back in, re-add it, or remove it)" else f.name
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
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            REQ_EXPORT -> { data?.data?.let { writeExport(it) }; return }
            REQ_IMPORT -> { data?.data?.let { readImport(it) }; return }
            REQ_LOG -> { data?.data?.let { writeLog(it) }; return }
            REQ_BACKUP -> { data?.data?.let { writeBackup(it) }; return }
            REQ_RESTORE -> { data?.data?.let { readRestore(it) }; return }
        }
        if (requestCode != REQ_TREE) return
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
        // Access was just granted again, so let the rescan below pick the folder up without a server restart.
        app.prefs.unavailableFolders = app.prefs.unavailableFolders - uri.toString()
        Library.rescan()
        refresh()
    }

    // ---- "All files access" mode: plain paths, in-app folder browser ------------------

    private fun hasAllFiles(): Boolean = Preflight.hasAllFilesAccess(this)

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

    // ---- export / import of settings ---------------------------------------------------

    private var exportWithWatch = true

    private fun askExport() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        box.addView(TextView(this).apply {
            text = "Saves server name, user, port, folders and the server identity. Clients that " +
                "already signed in keep working on the other device after you import. Your password is not in " +
                "this file: it stays encrypted on this device, so set it again after importing."
            textSize = 13f
        })
        val watch = CheckBox(this).apply { text = "Include watch history"; isChecked = true }
        box.addView(watch)
        AlertDialog.Builder(this)
            .setTitle("Export settings")
            .setView(box)
            .setPositiveButton("Choose location") { _, _ ->
                exportWithWatch = watch.isChecked
                val i = Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/json")
                    .putExtra(Intent.EXTRA_TITLE, "pocketmedia-config.json")
                try {
                    startActivityForResult(i, REQ_EXPORT)
                } catch (e: Exception) {
                    Toast.makeText(this, "No file picker available on this device", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun writeExport(uri: Uri) {
        val withWatch = exportWithWatch
        Thread {
            val msg = try {
                val text = ConfigIo.export(app.prefs, app.db, withWatch)
                contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                "Settings exported"
            } catch (e: Exception) {
                "Export failed: ${e.message}"
            }
            runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
        }.start()
    }

    // ---- full backup (index + watch state) and checked restore ---------------------------

    private fun askBackup() {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date())
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/octet-stream")
            .putExtra(Intent.EXTRA_TITLE, "pocketmedia-backup-$stamp.${Backup.EXTENSION}")
        try {
            startActivityForResult(i, REQ_BACKUP)
        } catch (e: Exception) {
            Toast.makeText(this, "No file picker available on this device", Toast.LENGTH_LONG).show()
        }
    }

    private fun writeBackup(uri: Uri) {
        Thread {
            val msg = try {
                val version = try {
                    packageManager.getPackageInfo(packageName, 0).versionName ?: ""
                } catch (e: Exception) {
                    ""
                }
                contentResolver.openOutputStream(uri, "w")!!.use { out ->
                    Backup.write(applicationContext, app.prefs, app.db, out, version)
                }
                "Backup saved (index, watch history and settings)"
            } catch (e: Exception) {
                "Backup failed: ${e.message}"
            }
            runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
        }.start()
    }

    private fun askRestore() {
        AlertDialog.Builder(this)
            .setTitle("Restore from backup")
            .setMessage(
                "This replaces the media index and watch history on this device with the ones in the backup, and " +
                    "applies the settings in it. The backup is checked first, and the current index is kept as " +
                    "media.db.rollback, so a backup that fails its checks changes nothing."
            )
            .setPositiveButton("Choose file") { _, _ ->
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                try {
                    startActivityForResult(i, REQ_RESTORE)
                } catch (e: Exception) {
                    Toast.makeText(this, "No file picker available on this device", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun readRestore(uri: Uri) {
        if (ScanState.scanning) {
            Toast.makeText(this, "A library scan is running. Try again when it finishes.", Toast.LENGTH_LONG).show()
            return
        }
        val wasRunning = ServerService.running
        Thread {
            if (wasRunning) {
                ServerService.stop(this)
                val deadline = System.currentTimeMillis() + 5000
                while (ServerService.running && System.currentTimeMillis() < deadline) {
                    try { Thread.sleep(100) } catch (e: InterruptedException) { break }
                }
            }
            val outcome = try {
                contentResolver.openInputStream(uri)!!.use { Backup.restore(applicationContext, app.prefs, app.db, it) }
            } catch (e: Exception) {
                Backup.Outcome(false, "Could not read the file: ${e.message}")
            }
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle(if (outcome.ok) "Restore finished" else "Restore failed")
                    .setMessage(outcome.message)
                    .setPositiveButton("OK", null)
                    .show()
                if (outcome.ok) Library.rescan()
                if (wasRunning) ServerService.start(this)
                refresh()
            }
        }.start()
    }

    private fun exportLog() {
        val name = "pocketmedia-log-" +
            java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date()) + ".txt"
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TITLE, name)
        try {
            startActivityForResult(i, REQ_LOG)
        } catch (e: Exception) {
            Toast.makeText(this, "No file picker available on this device", Toast.LENGTH_LONG).show()
        }
    }

    private fun writeLog(uri: Uri) {
        Thread {
            val msg = try {
                val text = DiagLog.report(applicationContext, app.prefs, app.db)
                contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                "Log saved (${text.length / 1024} KB). It has no password, but does list your file names and IP."
            } catch (e: Exception) {
                "Log export failed: ${e.message}"
            }
            runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
        }.start()
    }

    private fun askImport() {
        AlertDialog.Builder(this)
            .setTitle("Import settings")
            .setMessage(
                "This replaces this server's name, login, port and identity with the ones in the file, and " +
                    "adds its folders. Clients connected to this device's old identity will need to sign in again."
            )
            .setPositiveButton("Choose file") { _, _ ->
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*")
                try {
                    startActivityForResult(i, REQ_IMPORT)
                } catch (e: Exception) {
                    Toast.makeText(this, "No file picker available on this device", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun readImport(uri: Uri) {
        Thread {
            val outcome: Pair<String, Boolean> = try {
                val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                require(bytes.size <= 20_000_000) { "File is too large" }
                val r = ConfigIo.import(this, app.prefs, app.db, bytes.toString(Charsets.UTF_8))
                val sb = StringBuilder()
                if (r.serverApplied) sb.append("Server settings applied.\n")
                sb.append("${r.foldersAdded} folder(s) added.\n")
                if (r.watchApplied > 0) sb.append("${r.watchApplied} watch record(s) imported.\n")
                if (r.passwordInFileIgnored) {
                    sb.append("\nThat file is from an older version and holds a password in clear text. It was not " +
                        "imported: this device keeps its own password. Delete the old file, and set the password " +
                        "again here if this is a new device.\n")
                }
                if (r.hasFileFolders && !hasAllFiles()) {
                    sb.append("\nInternal-storage folders need \"All files access\": tap \"Add internal folder\" once to grant it.\n")
                }
                if (r.foldersNeedingAccess.isNotEmpty()) {
                    sb.append("\nRe-add these with \"Add folder\" (USB/SD access is per device): ")
                    sb.append(r.foldersNeedingAccess.joinToString(", ")).append("\n")
                }
                sb.toString().trim() to true
            } catch (e: Exception) {
                (e.message ?: "Import failed") to false
            }
            runOnUiThread {
                if (outcome.second) {
                    Library.rescan()
                    if (ServerService.running) ServerService.restart(this)
                    refresh()
                }
                AlertDialog.Builder(this)
                    .setTitle(if (outcome.second) "Import finished" else "Import failed")
                    .setMessage(outcome.first)
                    .setPositiveButton("OK", null)
                    .show()
            }
        }.start()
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
        val locked = p.passwordLocked
        if (locked) {
            box.addView(TextView(this).apply {
                text = "The saved password can't be unlocked on this device. That happens after a phone restore, or " +
                    "when the screen lock is changed. Type a new password below, or clear it to allow open access."
                textSize = 13f
                setPadding(0, dp(8), 0, 0)
            })
        }
        val pass = field("Password (empty = open on your network)", if (locked) "" else p.password,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val port = field("Port", p.port.toString(), InputType.TYPE_CLASS_NUMBER)
        val ver = field("Reported Jellyfin version (advanced, e.g. 12.99.0)", p.reportedVersion)

        fun commit(newPassword: String) {
            p.serverName = name.text.toString()
            p.userName = user.text.toString()
            p.password = newPassword
            p.reportedVersion = ver.text.toString()
            val newPort = port.text.toString().toIntOrNull()
            if (newPort != null && newPort in 1024..65535) p.port = newPort
            if (ServerService.running) ServerService.restart(this)
            refresh()
        }

        AlertDialog.Builder(this)
            .setTitle("Server settings")
            .setView(box)
            .setPositiveButton(if (locked) "Set password" else "Save") { _, _ ->
                val typed = pass.text.toString()
                if (locked && typed.isEmpty()) {
                    AlertDialog.Builder(this)
                        .setTitle("Remove the password?")
                        .setMessage(
                            "The server will then accept anyone on your network without a password. " +
                                "Tap \"Keep password\" and type one to stay protected."
                        )
                        .setPositiveButton("Remove password") { _, _ -> commit("") }
                        .setNegativeButton("Keep password", null)
                        .show()
                } else {
                    commit(typed)
                }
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
        private const val REQ_EXPORT = 43
        private const val REQ_LOG = 45
        private const val REQ_IMPORT = 44
        private const val REQ_BACKUP = 46
        private const val REQ_RESTORE = 47
        private const val REQ_STORAGE = 2
    }
}
