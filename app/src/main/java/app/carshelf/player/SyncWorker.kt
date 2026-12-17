package app.carshelf.player

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext

/**
 * Mirrors the home server's music folder into the car's private storage.
 * Downloads resume where they left off, so it's fine if the car drives out of Wi-Fi range.
 */
class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    private val prefs = Prefs(ctx)

    private class RemoteFile(val path: String, val size: Long, val mtime: Long)

    override suspend fun doWork(): Result = withContext(syncDispatcher) {
        // Automatic syncs (including an overdue periodic one) wait until the car has finished starting up.
        // Done before taking the lock so a "Sync now" tap isn't blocked by a waiting automatic sync.
        if (!inputData.getBoolean(KEY_MANUAL, false)) {
            val settleMs = PlaybackService.STARTUP_SYNC_DELAY_MIN * 60_000 -
                (SystemClock.elapsedRealtime() - CarShelfApp.startedAt)
            if (settleMs > 0) delay(settleMs)
        }
        if (!lock.tryLock()) return@withContext Result.success() // another sync is already running
        try {
            runSync()
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e // stopped on purpose (e.g. "Delete all music"); don't report as a failure
        } catch (e: IOException) {
            Log.w(TAG, "sync interrupted", e)
            status("Sync paused: ${e.message ?: "network error"} – will retry")
            Result.retry()
        } catch (e: Exception) {
            Log.e(TAG, "sync failed", e)
            status("Sync failed: ${e.message}")
            Result.failure()
        } finally {
            lock.unlock()
        }
    }

    private suspend fun runSync(): Result {
        val base = prefs.serverUrl
        if (base.isEmpty()) { status("Set the home server address in settings"); return Result.success() }
        runCatching { setForeground(getForegroundInfo()) } // best effort; lets long syncs survive

        status("Checking library…")
        val manifest = JSONObject(httpGetText("$base/manifest.json"))
        val remoteTracks = parseList(manifest, "tracks")
        val remoteArt = parseList(manifest, "art")

        val ctx = applicationContext
        val musicDir = Library.musicDir(ctx)
        val existing = Library.snapshot.tracks.associateBy { it.path }.toMutableMap()

        // Work out what's new or changed.
        val toFetch = remoteTracks.filter { r ->
            val local = existing[r.path]
            local == null || local.size != r.size || local.mtime != r.mtime || !File(musicDir, r.path).exists()
        }

        // Remove tracks deleted at home.
        var removed = 0
        if (prefs.mirrorDeletes) {
            val remotePaths = remoteTracks.mapTo(HashSet()) { it.path }
            existing.keys.filter { it !in remotePaths }.forEach { p ->
                File(musicDir, p).delete(); existing.remove(p); removed++
            }
        }

        // Download, keeping some space free for the car itself (slow storage = slow car).
        val reserve = prefs.reserveGb * 1_000_000_000L
        var done = 0
        var skippedForSpace = 0
        var bytesLeft = toFetch.sumOf { it.size }
        var sinceLastPublish = 0
        for (r in toFetch) {
            currentCoroutineContext().ensureActive()
            val free = StatFs(musicDir.path).availableBytes - reserve
            if (r.size > free) { skippedForSpace++; continue }

            status("Downloading ${done + 1} of ${toFetch.size} • ${fmtBytes(bytesLeft)} left")
            setProgress(androidx.work.workDataOf("done" to done, "total" to toFetch.size))
            val dest = File(musicDir, r.path)
            download("$base/files/${encodePath(r.path)}", dest, r.size)
            existing[r.path] = readTags(dest, r)
            done++; bytesLeft -= r.size; sinceLastPublish++

            // Make new songs playable while the rest are still downloading.
            if (sinceLastPublish >= 25) {
                Library.publish(ctx, existing.values.toList()); sinceLastPublish = 0
            }
        }

        // Album art: embedded art first, else cover.jpg/folder.jpg from the same folder.
        status("Updating album art…")
        val tracks = existing.values.toList()
        updateArt(base, tracks, remoteArt)

        Library.publish(ctx, tracks)
        cleanEmptyDirs(musicDir)

        val summary = buildString {
            append("Up to date: ${tracks.size} songs")
            if (done > 0) append(" • $done new")
            if (removed > 0) append(" • $removed removed")
            if (skippedForSpace > 0) append(" • $skippedForSpace skipped (car storage full)")
        }
        prefs.lastSyncOk = System.currentTimeMillis()
        status(summary)
        return Result.success()
    }

    // ---- networking ------------------------------------------------------

    private fun open(url: String, rangeFrom: Long = 0): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 30_000
        if (prefs.token.isNotEmpty()) c.setRequestProperty("X-CarShelf-Token", prefs.token)
        if (rangeFrom > 0) c.setRequestProperty("Range", "bytes=$rangeFrom-")
        return c
    }

    private fun httpGetText(url: String): String {
        val c = open(url)
        try {
            when (c.responseCode) {
                200 -> return c.inputStream.bufferedReader().use { it.readText() }
                401 -> throw IllegalStateException("Server rejected the token")
                else -> throw IOException("Server replied ${c.responseCode}")
            }
        } finally { c.disconnect() }
    }

    private suspend fun download(url: String, dest: File, expected: Long) {
        dest.parentFile?.mkdirs()
        val part = File(dest.path + ".part")
        var have = if (part.exists()) part.length() else 0L
        if (have > expected) { part.delete(); have = 0 }
        if (have < expected) {
            val c = open(url, have)
            try {
                val append = when (c.responseCode) {
                    206 -> true
                    200 -> { have = 0; false }      // server ignored Range; start over
                    416 -> { part.delete(); throw IOException("Range not satisfiable for ${dest.name}") }
                    else -> throw IOException("Server replied ${c.responseCode} for ${dest.name}")
                }
                // Optional speed cap so a big sync doesn't compete with maps/streaming.
                val limitBytesPerSec = prefs.maxMbps * 125_000L
                val started = SystemClock.elapsedRealtime()
                var received = 0L
                c.inputStream.use { input ->
                    FileOutputStream(part, append).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            if (limitBytesPerSec > 0) {
                                received += n
                                val dueMs = received * 1000 / limitBytesPerSec
                                val tookMs = SystemClock.elapsedRealtime() - started
                                if (dueMs > tookMs) delay(dueMs - tookMs)
                            }
                        }
                        out.fd.sync()
                    }
                }
            } finally { c.disconnect() }
        }
        if (part.length() != expected) throw IOException("Incomplete download of ${dest.name}")
        if (!part.renameTo(dest)) throw IOException("Could not save ${dest.name}")
    }

    private fun encodePath(p: String) =
        p.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    private fun parseList(manifest: JSONObject, key: String): List<RemoteFile> {
        val arr = manifest.optJSONArray(key) ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val p = o.getString("path")
            // Never let the server write outside our folder.
            if (p.startsWith("/") || p.split('/').any { it == ".." || it.isEmpty() }) null
            else RemoteFile(p, o.getLong("size"), o.getLong("mtime"))
        }
    }

    // ---- tags & art ------------------------------------------------------

    private fun readTags(file: File, r: RemoteFile): Track {
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(file.path)
            fun tag(k: Int) = mmr.extractMetadata(k)?.trim()?.takeIf { it.isNotEmpty() }
            val parts = r.path.split('/')
            val folderAlbum = parts.getOrNull(parts.size - 2) ?: "Unknown album"
            val folderArtist = parts.getOrNull(parts.size - 3) ?: "Unknown artist"
            val artist = tag(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: folderArtist
            return Track(
                id = Library.hash("track|${r.path}"),
                path = r.path,
                title = tag(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: file.nameWithoutExtension,
                artist = artist,
                album = tag(MediaMetadataRetriever.METADATA_KEY_ALBUM) ?: folderAlbum,
                albumArtist = tag(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST) ?: artist,
                trackNo = leadingInt(tag(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)),
                discNo = leadingInt(tag(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER)),
                durationMs = tag(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L,
                size = r.size, mtime = r.mtime,
            )
        } catch (e: Exception) {
            Log.w(TAG, "no tags for ${r.path}", e)
            val parts = r.path.split('/')
            return Track(
                Library.hash("track|${r.path}"), r.path, file.nameWithoutExtension,
                parts.getOrNull(parts.size - 3) ?: "Unknown artist",
                parts.getOrNull(parts.size - 2) ?: "Unknown album",
                parts.getOrNull(parts.size - 3) ?: "Unknown artist",
                0, 0, 0L, r.size, r.mtime,
            )
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun leadingInt(s: String?) = s?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0

    private suspend fun updateArt(base: String, tracks: List<Track>, remoteArt: List<RemoteFile>) {
        val ctx = applicationContext
        val artByDir = remoteArt.groupBy { it.path.substringBeforeLast('/', "") }
        val liveKeys = HashSet<String>()
        for ((albumKey, ts) in tracks.groupBy { it.albumKey }) {
            currentCoroutineContext().ensureActive()
            liveKeys += albumKey
            val out = Library.artFileFor(ctx, albumKey)
            if (out.exists()) continue
            // 1) embedded picture in any track of the album
            val bytes = ts.firstNotNullOfOrNull { t ->
                val mmr = MediaMetadataRetriever()
                try { mmr.setDataSource(Library.fileFor(ctx, t).path); mmr.embeddedPicture }
                catch (e: Exception) { null } finally { runCatching { mmr.release() } }
            } ?: artByDir[ts.first().dir]?.firstOrNull()?.let { a ->
                // 2) cover image in the album folder on the server
                runCatching {
                    val tmp = File(ctx.cacheDir, "cover.tmp")
                    tmp.delete()
                    download("$base/files/${encodePath(a.path)}", tmp, a.size)
                    File(tmp.path).readBytes().also { tmp.delete() }
                }.getOrNull()
            } ?: continue
            saveScaled(bytes, out)
        }
        // Drop art for albums that no longer exist.
        Library.artDir(ctx).listFiles()?.forEach { f ->
            if (f.nameWithoutExtension !in liveKeys) f.delete()
        }
    }

    /** Store art as a ~600px JPEG so the car isn't decoding 5 MB scans. */
    private fun saveScaled(bytes: ByteArray, out: File) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 600 && bounds.outHeight / (sample * 2) >= 600) sample *= 2
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample }) ?: return
        val tmp = File(out.path + ".tmp")
        FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }
        bmp.recycle()
        tmp.renameTo(out)
    }

    private fun cleanEmptyDirs(dir: File) {
        dir.listFiles()?.forEach { f ->
            if (f.isDirectory) { cleanEmptyDirs(f); if (f.list()?.isEmpty() == true) f.delete() }
            else if (f.name.endsWith(".part") && f.lastModified() < System.currentTimeMillis() - 7 * 86_400_000L) f.delete()
        }
    }

    // ---- status & foreground notification -------------------------------

    private fun status(s: String) { prefs.syncStatus = s }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, applicationContext.getString(R.string.sync_channel), NotificationManager.IMPORTANCE_MIN)
        )
        val n = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_sync)
            .setContentTitle("CarShelf")
            .setContentText("Syncing music")
            .setOngoing(true)
            .setSilent(true)
            .build()
        return ForegroundInfo(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    companion object {
        private const val TAG = "CarShelfSync"
        private const val CHANNEL = "sync"
        private const val NOTIF_ID = 42
        private const val KEY_MANUAL = "manual"
        private val lock = Mutex()

        /** One low-priority thread: syncing never competes with the car's UI for CPU. */
        private val syncDispatcher = Executors.newSingleThreadExecutor { r ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND + Process.THREAD_PRIORITY_LESS_FAVORABLE)
                r.run()
            }, "carshelf-sync")
        }.asCoroutineDispatcher()

        private fun constraints(ctx: Context) = Constraints.Builder()
            .setRequiredNetworkType(if (Prefs(ctx).wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .build()

        /** Sync now, or after [delayMinutes] (used at car start-up so we don't add to boot lag). */
        fun runNow(ctx: Context, replace: Boolean = false, delayMinutes: Long = 0) {
            val req = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(constraints(ctx))
                .setInitialDelay(delayMinutes, TimeUnit.MINUTES)
                .setInputData(androidx.work.workDataOf(KEY_MANUAL to replace))
                .setBackoffCriteria(androidx.work.BackoffPolicy.LINEAR, 2, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                "sync-now", if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, req
            )
        }

        /** Also check every few hours while the car is awake. */
        fun schedulePeriodic(ctx: Context) {
            val req = PeriodicWorkRequestBuilder<SyncWorker>(6, TimeUnit.HOURS)
                .setConstraints(constraints(ctx))
                .build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
                "sync-periodic", ExistingPeriodicWorkPolicy.UPDATE, req
            )
        }

        fun fmtBytes(b: Long): String = when {
            b >= 1_000_000_000 -> "%.1f GB".format(b / 1e9)
            b >= 1_000_000 -> "%.0f MB".format(b / 1e6)
            else -> "${b / 1000} KB"
        }
    }
}
