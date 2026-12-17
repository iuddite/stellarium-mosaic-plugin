package app.carshelf.player

import android.content.Context
import androidx.core.content.edit

/** Small wrapper around SharedPreferences for settings, sync status and the resume point. */
class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("carshelf", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = sp.getString("server", "") ?: ""
        set(v) = sp.edit { putString("server", v.trim().trimEnd('/')) }

    var token: String
        get() = sp.getString("token", "") ?: ""
        set(v) = sp.edit { putString("token", v.trim()) }

    var wifiOnly: Boolean
        get() = sp.getBoolean("wifiOnly", false)
        set(v) = sp.edit { putBoolean("wifiOnly", v) }

    var mirrorDeletes: Boolean
        get() = sp.getBoolean("mirrorDeletes", true)
        set(v) = sp.edit { putBoolean("mirrorDeletes", v) }

    /** Space to always leave free for the car itself, in GB. */
    var reserveGb: Int
        get() = sp.getInt("reserveGb", 4)
        set(v) = sp.edit { putInt("reserveGb", v.coerceIn(1, 64)) }

    /** Download speed cap in Mbit/s; 0 = no limit. */
    var maxMbps: Int
        get() = sp.getInt("maxMbps", 0)
        set(v) = sp.edit { putInt("maxMbps", v.coerceIn(0, 1000)) }

    // ---- sync status (shown in settings) ----
    var syncStatus: String
        get() = sp.getString("syncStatus", "Never synced") ?: ""
        set(v) = sp.edit { putString("syncStatus", v) }

    var lastSyncOk: Long
        get() = sp.getLong("lastSyncOk", 0L)
        set(v) = sp.edit { putLong("lastSyncOk", v) }

    // ---- resume point ----
    var resumeQueue: List<String>
        get() = (sp.getString("resumeQueue", "") ?: "").split(',').filter { it.isNotEmpty() }
        set(v) = sp.edit { putString("resumeQueue", v.joinToString(",")) }

    var resumeIndex: Int
        get() = sp.getInt("resumeIndex", 0)
        set(v) = sp.edit { putInt("resumeIndex", v) }

    var resumePositionMs: Long
        get() = sp.getLong("resumePos", 0L)
        set(v) = sp.edit { putLong("resumePos", v) }

    var shuffle: Boolean
        get() = sp.getBoolean("shuffle", false)
        set(v) = sp.edit { putBoolean("shuffle", v) }

    var repeatMode: Int
        get() = sp.getInt("repeat", 0)
        set(v) = sp.edit { putInt("repeat", v) }
}
