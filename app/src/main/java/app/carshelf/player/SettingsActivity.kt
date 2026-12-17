package app.carshelf.player

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.text.format.DateUtils
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.work.WorkManager
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/** Opened from the gear icon on the car's media screen. Only available while parked. */
class SettingsActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var status: TextView
    private lateinit var storage: TextView
    private val ui = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() { showStatus(); ui.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        prefs = Prefs(this)

        val server = findViewById<EditText>(R.id.server)
        val token = findViewById<EditText>(R.id.token)
        val wifiOnly = findViewById<CheckBox>(R.id.wifiOnly)
        val mirror = findViewById<CheckBox>(R.id.mirror)
        val reserve = findViewById<EditText>(R.id.reserveGb)
        val speed = findViewById<EditText>(R.id.maxMbps)
        status = findViewById(R.id.status)
        storage = findViewById(R.id.storage)

        server.setText(prefs.serverUrl)
        token.setText(prefs.token)
        wifiOnly.isChecked = prefs.wifiOnly
        mirror.isChecked = prefs.mirrorDeletes
        reserve.setText(prefs.reserveGb.toString())
        speed.setText(prefs.maxMbps.toString())

        findViewById<Button>(R.id.save).setOnClickListener {
            var url = server.text.toString().trim()
            if (url.isNotEmpty() && !url.startsWith("http://") && !url.startsWith("https://")) url = "http://$url"
            prefs.serverUrl = url
            prefs.token = token.text.toString()
            prefs.wifiOnly = wifiOnly.isChecked
            prefs.mirrorDeletes = mirror.isChecked
            prefs.reserveGb = reserve.text.toString().toIntOrNull() ?: prefs.reserveGb
            prefs.maxMbps = speed.text.toString().toIntOrNull() ?: 0
            server.setText(prefs.serverUrl)
            reserve.setText(prefs.reserveGb.toString())
            speed.setText(prefs.maxMbps.toString())
            testConnection()
        }

        findViewById<Button>(R.id.syncNow).setOnClickListener {
            if (prefs.serverUrl.isEmpty()) { toast("Enter the server address first"); return@setOnClickListener }
            SyncWorker.runNow(this, replace = true)
            toast("Sync started – you can drive off, it carries on in the background")
        }

        findViewById<Button>(R.id.clear).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Delete all music from the car?")
                .setMessage("It will download again on the next sync.")
                .setPositiveButton("Delete") { _, _ ->
                    WorkManager.getInstance(this).apply {
                        cancelUniqueWork("sync-now"); cancelUniqueWork("sync-periodic")
                    }
                    Library.musicDir(this).deleteRecursively()
                    Library.artDir(this).deleteRecursively()
                    Library.publish(this, emptyList())
                    prefs.resumeQueue = emptyList()
                    prefs.syncStatus = "Library cleared"
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    override fun onResume() { super.onResume(); ui.post(refresh) }
    override fun onPause() { super.onPause(); ui.removeCallbacks(refresh) }

    private fun showStatus() {
        val last = prefs.lastSyncOk
        val ago = if (last == 0L) "never" else DateUtils.getRelativeTimeSpanString(last).toString()
        status.text = "${prefs.syncStatus}\nLast completed sync: $ago"
        val snap = Library.snapshot
        val used = snap.tracks.sumOf { it.size }
        val free = StatFs(filesDir.path).availableBytes
        storage.text = "In the car: ${snap.tracks.size} songs, ${snap.albums.size} albums " +
            "(${SyncWorker.fmtBytes(used)}). Free space: ${SyncWorker.fmtBytes(free)}"
    }

    private fun testConnection() {
        val url = prefs.serverUrl
        if (url.isEmpty()) { toast("Saved"); return }
        val tok = prefs.token
        thread {
            val msg = try {
                val c = URL("$url/ping").openConnection() as HttpURLConnection
                c.connectTimeout = 5000; c.readTimeout = 5000
                if (tok.isNotEmpty()) c.setRequestProperty("X-CarShelf-Token", tok)
                when (val code = c.responseCode) {
                    200 -> null
                    401 -> "Connected, but the token is wrong"
                    else -> "Server replied $code"
                }.also { c.disconnect() }
            } catch (e: Exception) {
                "Can't reach $url – is the car on the same Wi-Fi as the computer? (${e.javaClass.simpleName})"
            }
            runOnUiThread {
                if (msg == null) {
                    toast("Connected! Starting sync…")
                    SyncWorker.schedulePeriodic(this)
                    SyncWorker.runNow(this, replace = true)
                } else {
                    AlertDialog.Builder(this).setTitle("Connection test").setMessage(msg)
                        .setPositiveButton("OK", null).show()
                }
            }
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
