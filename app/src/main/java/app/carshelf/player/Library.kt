package app.carshelf.player

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList

/** One song stored in the car. [path] is relative to the music folder, using '/'. */
data class Track(
    val id: String,
    val path: String,
    val title: String,
    val artist: String,
    val album: String,
    val albumArtist: String,
    val trackNo: Int,
    val discNo: Int,
    val durationMs: Long,
    val size: Long,
    val mtime: Long,
) {
    val albumKey: String get() = Library.hash("album|$albumArtist|$album")
    val artistKey: String get() = Library.hash("artist|$albumArtist")
    val dir: String get() = path.substringBeforeLast('/', "")
}

class Album(val key: String, val title: String, val artist: String, val tracks: List<Track>)
class Artist(val key: String, val name: String, val albums: List<Album>)
class Folder(val key: String, val dir: String, val name: String, val subfolders: List<String>, val tracks: List<Track>)

/** Immutable, indexed view of the library. Rebuilt whenever a sync changes anything. */
class LibrarySnapshot(val tracks: List<Track>) {
    val byId: Map<String, Track> = tracks.associateBy { it.id }

    private val trackOrder = compareBy<Track>({ it.discNo }, { it.trackNo }, { it.title.lowercase() })

    val albums: List<Album> = tracks.groupBy { it.albumKey }.map { (key, ts) ->
        val first = ts.first()
        Album(key, first.album, first.albumArtist, ts.sortedWith(trackOrder))
    }.sortedBy { it.title.lowercase() }
    val albumsByKey = albums.associateBy { it.key }

    val artists: List<Artist> = albums.groupBy { it.tracks.first().artistKey }.map { (key, als) ->
        Artist(key, als.first().artist, als.sortedBy { it.title.lowercase() })
    }.sortedBy { it.name.lowercase().removePrefix("the ") }
    val artistsByKey = artists.associateBy { it.key }

    /** Folder tree keyed by folder hash. Root folder is dir "". */
    val folders: Map<String, Folder>
    init {
        val dirs = HashSet<String>().apply { add("") }
        for (t in tracks) {
            var d = t.dir
            while (d.isNotEmpty() && dirs.add(d)) d = d.substringBeforeLast('/', "")
        }
        val tracksByDir = tracks.groupBy { it.dir }
        val subs = dirs.filter { it.isNotEmpty() }.groupBy { it.substringBeforeLast('/', "") }
        folders = dirs.associate { d ->
            val key = Library.hash("dir|$d")
            key to Folder(
                key, d, d.substringAfterLast('/').ifEmpty { "Folders" },
                (subs[d] ?: emptyList()).sortedBy { it.lowercase() },
                (tracksByDir[d] ?: emptyList()).sortedBy { it.path.lowercase() },
            )
        }
    }
    val rootFolderKey: String = Library.hash("dir|")
    fun folderKeyFor(dir: String) = Library.hash("dir|$dir")

    /** Every track, artist → album → track order. */
    val allSorted: List<Track> by lazy { artists.flatMap { a -> a.albums.flatMap { it.tracks } } }

    fun search(query: String): List<Track> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        val words = q.split(Regex("\\s+"))
        fun score(t: Track): Int {
            val hay = "${t.title} ${t.artist} ${t.album} ${t.albumArtist}".lowercase()
            if (!words.all { hay.contains(it) }) return 0
            return when {
                t.title.lowercase() == q -> 100
                t.album.lowercase() == q -> 90
                t.albumArtist.lowercase() == q || t.artist.lowercase() == q -> 80
                t.title.lowercase().contains(q) -> 60
                else -> 10
            }
        }
        return allSorted.map { it to score(it) }.filter { it.second > 0 }
            .sortedByDescending { it.second }.map { it.first }
    }
}

/** Process-wide library: loaded from disk at start-up, replaced by the sync worker. */
object Library {
    private const val TAG = "CarShelfLibrary"

    @Volatile var snapshot: LibrarySnapshot = LibrarySnapshot(emptyList())
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)

    fun musicDir(ctx: Context) = File(ctx.filesDir, "music").apply { mkdirs() }
    fun artDir(ctx: Context) = File(ctx.filesDir, "art").apply { mkdirs() }
    private fun indexFile(ctx: Context) = File(ctx.filesDir, "library.json")

    fun fileFor(ctx: Context, t: Track) = File(musicDir(ctx), t.path)
    fun artFileFor(ctx: Context, albumKey: String) = File(artDir(ctx), "$albumKey.jpg")

    fun hash(s: String): String {
        val d = MessageDigest.getInstance("SHA-1").digest(s.toByteArray())
        return d.take(8).joinToString("") { "%02x".format(it) }
    }

    @Synchronized
    fun load(ctx: Context) {
        val f = indexFile(ctx)
        if (!f.exists()) return
        try {
            val arr = JSONObject(f.readText()).getJSONArray("tracks")
            val list = ArrayList<Track>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list += Track(
                    id = o.getString("id"), path = o.getString("path"),
                    title = o.getString("title"), artist = o.getString("artist"),
                    album = o.getString("album"), albumArtist = o.getString("albumArtist"),
                    trackNo = o.optInt("trackNo"), discNo = o.optInt("discNo"),
                    durationMs = o.optLong("durationMs"), size = o.getLong("size"), mtime = o.getLong("mtime"),
                )
            }
            snapshot = LibrarySnapshot(list.filter { fileFor(ctx, it).exists() })
        } catch (e: Exception) {
            Log.w(TAG, "library.json unreadable, starting empty", e)
        }
    }

    /** Save to disk atomically and tell the media service the browse tree changed. */
    @Synchronized
    fun publish(ctx: Context, tracks: List<Track>) {
        val arr = JSONArray()
        for (t in tracks) arr.put(JSONObject().apply {
            put("id", t.id); put("path", t.path); put("title", t.title); put("artist", t.artist)
            put("album", t.album); put("albumArtist", t.albumArtist); put("trackNo", t.trackNo)
            put("discNo", t.discNo); put("durationMs", t.durationMs); put("size", t.size); put("mtime", t.mtime)
        })
        val tmp = File(ctx.filesDir, "library.json.tmp")
        tmp.writeText(JSONObject().put("version", 1).put("tracks", arr).toString())
        tmp.renameTo(indexFile(ctx))
        snapshot = LibrarySnapshot(tracks)
        listeners.forEach { runCatching(it) }
    }
}
