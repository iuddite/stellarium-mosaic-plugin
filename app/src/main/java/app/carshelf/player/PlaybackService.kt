@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package app.carshelf.player

import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * The media service the Polestar's media screen connects to. Plays only files already in
 * the app's private storage, so no USB permission or storage permission is ever needed.
 *
 * Browse tree:
 *   root
 *    ├─ home      → Shuffle all, Recently added, (setup hint / sync status)
 *    ├─ artists   → artist:<key> → album:<key> → tracks
 *    ├─ albums    → album:<key>  → tracks
 *    └─ folder:<rootKey> → folder:<key> … → tracks
 * Playable track IDs in lists are "<parentId>/<trackId>" so tapping a song queues its album/folder.
 */
class PlaybackService : MediaLibraryService() {

    private lateinit var player: ExoPlayer
    private var session: MediaLibrarySession? = null
    private lateinit var prefs: Prefs
    private val main = Handler(Looper.getMainLooper())

    private val libraryListener: () -> Unit = { main.post { notifyTreeChanged() } }

    private val savePositionTick = object : Runnable {
        override fun run() {
            savePosition()
            main.postDelayed(this, 10_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        player.addListener(PlayerEvents())

        session = MediaLibrarySession.Builder(this, player, Callback()).build()

        // Put back whatever was playing when the car was switched off (paused, ready to go).
        resumePoint()?.let { r ->
            player.setMediaItems(r.mediaItems, r.startIndex, r.startPositionMs)
            player.shuffleModeEnabled = prefs.shuffle
            player.repeatMode = prefs.repeatMode
            player.prepare()
        }

        Library.addListener(libraryListener)
        main.postDelayed(savePositionTick, 10_000)

        // The car just woke up: look for new music at home, but wait until start-up has settled.
        if (prefs.serverUrl.isNotEmpty()) SyncWorker.runNow(this, delayMinutes = STARTUP_SYNC_DELAY_MIN)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onTaskRemoved(rootIntent: android.content.Intent?) {
        if (!player.playWhenReady || player.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        savePosition()
        main.removeCallbacksAndMessages(null)
        Library.removeListener(libraryListener)
        session?.release()
        session = null
        player.release()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // Resume
    // ---------------------------------------------------------------------

    private fun savePosition() {
        if (player.mediaItemCount == 0) return
        prefs.resumeIndex = player.currentMediaItemIndex
        prefs.resumePositionMs = player.currentPosition.coerceAtLeast(0)
    }

    private fun saveQueue() {
        prefs.resumeQueue = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
        savePosition()
    }

    private fun resumePoint(): MediaItemsWithStartPosition? {
        val snap = Library.snapshot
        val ids = prefs.resumeQueue
        if (ids.isEmpty()) return null
        val wanted = ids.getOrNull(prefs.resumeIndex)
        val items = ids.mapNotNull { snap.byId[it] }.map { playableItem(it) }
        if (items.isEmpty()) return null
        val idx = items.indexOfFirst { it.mediaId == wanted }
        return if (idx >= 0) MediaItemsWithStartPosition(items, idx, prefs.resumePositionMs)
        else MediaItemsWithStartPosition(items, 0, 0)
    }

    private inner class PlayerEvents : Player.Listener {
        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) saveQueue()
        }
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = savePosition()
        override fun onIsPlayingChanged(isPlaying: Boolean) = savePosition()
        override fun onShuffleModeEnabledChanged(enabled: Boolean) { prefs.shuffle = enabled }
        override fun onRepeatModeChanged(mode: Int) { prefs.repeatMode = mode }

        override fun onPlayerError(error: PlaybackException) {
            // A file went missing or is unreadable: skip it rather than stopping dead.
            if (player.hasNextMediaItem()) {
                player.seekToNextMediaItem()
                player.prepare()
                player.play()
            }
        }
    }

    // ---------------------------------------------------------------------
    // Browse tree
    // ---------------------------------------------------------------------

    private fun res(name: String): Uri = Uri.parse("android.resource://$packageName/drawable/$name")

    private fun styleExtras(browsable: Int, playable: Int = STYLE_LIST) = Bundle().apply {
        putInt(KEY_STYLE_BROWSABLE, browsable)
        putInt(KEY_STYLE_PLAYABLE, playable)
    }

    private fun folderItem(
        id: String, title: String, subtitle: String? = null, art: Uri? = null,
        extras: Bundle? = null, type: Int = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
    ) = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setArtist(subtitle)
                .setArtworkUri(art)
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(type)
                .setExtras(extras)
                .build()
        ).build()

    private fun infoItem(id: String, title: String, subtitle: String?) = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder().setTitle(title).setSubtitle(subtitle)
                .setIsBrowsable(false).setIsPlayable(false).build()
        ).build()

    private fun trackMetadata(t: Track) = MediaMetadata.Builder()
        .setTitle(t.title)
        .setArtist(t.artist)
        .setAlbumTitle(t.album)
        .setAlbumArtist(t.albumArtist)
        .setSubtitle(t.artist)
        .setTrackNumber(t.trackNo.takeIf { it > 0 })
        .setDiscNumber(t.discNo.takeIf { it > 0 })
        .setArtworkUri(ArtProvider.uriFor(this, t.albumKey))
        .setIsBrowsable(false)
        .setIsPlayable(true)
        .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
        .build()

    /** A song as shown in a list (ID carries its parent so we can queue the whole list). */
    private fun listTrackItem(parentId: String, t: Track) = MediaItem.Builder()
        .setMediaId("$parentId/${t.id}")
        .setMediaMetadata(trackMetadata(t))
        .build()

    /** A song as handed to the player. */
    private fun playableItem(t: Track) = MediaItem.Builder()
        .setMediaId(t.id)
        .setUri(Uri.fromFile(Library.fileFor(this, t)))
        .setMediaMetadata(trackMetadata(t))
        .build()

    private fun rootChildren(): List<MediaItem> = listOf(
        folderItem(HOME, "Home", art = res("ic_track")),
        folderItem(ARTISTS, "Artists", art = res("ic_artist"), extras = styleExtras(STYLE_LIST)),
        folderItem(ALBUMS, "Albums", art = res("ic_album"), extras = styleExtras(STYLE_GRID)),
        folderItem("$FOLDER${Library.snapshot.rootFolderKey}", "Folders", art = res("ic_folder")),
    )

    private fun children(parentId: String): List<MediaItem>? {
        val snap = Library.snapshot
        return when {
            parentId == ROOT -> rootChildren()

            parentId == HOME -> buildList {
                if (snap.tracks.isEmpty()) {
                    add(infoItem("info", "No music in the car yet",
                        if (prefs.serverUrl.isEmpty()) "Park, then open settings (gear icon) to connect your home server"
                        else prefs.syncStatus))
                } else {
                    add(MediaItem.Builder().setMediaId(SHUFFLE).setMediaMetadata(
                        MediaMetadata.Builder().setTitle("Shuffle all")
                            .setSubtitle("${snap.tracks.size} songs")
                            .setArtworkUri(res("ic_shuffle"))
                            .setIsBrowsable(false).setIsPlayable(true).build()
                    ).build())
                    add(folderItem(RECENT, "Recently added", art = res("ic_track")))
                    add(infoItem("info", "Sync", prefs.syncStatus))
                }
            }

            parentId == ARTISTS -> snap.artists.map { a ->
                val n = a.albums.size
                folderItem("$ARTIST${a.key}", a.name, if (n == 1) "1 album" else "$n albums",
                    ArtProvider.uriFor(this, a.albums.first().key) ?: res("ic_artist"),
                    styleExtras(STYLE_GRID), MediaMetadata.MEDIA_TYPE_ARTIST)
            }

            parentId == ALBUMS -> snap.albums.map(::albumItem)

            parentId == RECENT -> queueFor(RECENT)!!.map { listTrackItem(RECENT, it) }

            parentId.startsWith(ARTIST) ->
                snap.artistsByKey[parentId.removePrefix(ARTIST)]?.albums?.map(::albumItem)

            parentId.startsWith(ALBUM) ->
                snap.albumsByKey[parentId.removePrefix(ALBUM)]?.tracks?.map { listTrackItem(parentId, it) }

            parentId.startsWith(FOLDER) -> {
                val f = snap.folders[parentId.removePrefix(FOLDER)] ?: return null
                f.subfolders.map { d ->
                    folderItem("$FOLDER${snap.folderKeyFor(d)}", d.substringAfterLast('/'), art = res("ic_folder"))
                } + f.tracks.map { listTrackItem(parentId, it) }
            }

            else -> null
        }
    }

    private fun albumItem(a: Album) = folderItem(
        "$ALBUM${a.key}", a.title, a.artist,
        ArtProvider.uriFor(this, a.key) ?: res("ic_album"),
        type = MediaMetadata.MEDIA_TYPE_ALBUM,
    )

    /** The list of songs a browsable node represents, in play order. */
    private fun queueFor(parentId: String): List<Track>? {
        val snap = Library.snapshot
        return when {
            parentId == RECENT -> snap.tracks.sortedByDescending { it.mtime }.take(100)
            parentId == ALL -> snap.allSorted
            parentId.startsWith(ALBUM) -> snap.albumsByKey[parentId.removePrefix(ALBUM)]?.tracks
            parentId.startsWith(ARTIST) ->
                snap.artistsByKey[parentId.removePrefix(ARTIST)]?.albums?.flatMap { it.tracks }
            parentId.startsWith(FOLDER) -> snap.folders[parentId.removePrefix(FOLDER)]?.tracks
            else -> null
        }
    }

    private fun item(mediaId: String): MediaItem? {
        if (mediaId == ROOT) return folderItem(ROOT, getString(R.string.app_name))
        val snap = Library.snapshot
        val trackId = mediaId.substringAfterLast('/')
        if (mediaId.contains('/')) {
            val parent = mediaId.substringBeforeLast('/')
            return snap.byId[trackId]?.let { listTrackItem(parent, it) }
        }
        snap.byId[mediaId]?.let { return playableItem(it) }
        return rootChildren().firstOrNull { it.mediaId == mediaId }
            ?: children(HOME)?.firstOrNull { it.mediaId == mediaId }
            ?: when {
                mediaId.startsWith(ALBUM) -> snap.albumsByKey[mediaId.removePrefix(ALBUM)]?.let(::albumItem)
                mediaId.startsWith(ARTIST) -> snap.artistsByKey[mediaId.removePrefix(ARTIST)]?.let {
                    folderItem(mediaId, it.name, type = MediaMetadata.MEDIA_TYPE_ARTIST)
                }
                mediaId.startsWith(FOLDER) -> snap.folders[mediaId.removePrefix(FOLDER)]?.let {
                    folderItem(mediaId, it.name)
                }
                mediaId == RECENT -> folderItem(RECENT, "Recently added")
                else -> null
            }
    }

    private fun notifyTreeChanged() {
        val s = session ?: return
        for (id in listOf(ROOT, HOME, ARTISTS, ALBUMS, RECENT, "$FOLDER${Library.snapshot.rootFolderKey}")) {
            s.notifyChildrenChanged(id, children(id)?.size ?: 0, null)
        }
    }

    // ---------------------------------------------------------------------
    // Turning "what the car asked for" into a play queue
    // ---------------------------------------------------------------------

    private fun buildQueue(requested: List<MediaItem>, startIndex: Int, startPositionMs: Long): MediaItemsWithStartPosition {
        val snap = Library.snapshot
        if (requested.size == 1) {
            val req = requested[0]
            val query = req.requestMetadata.searchQuery

            // Voice: "Play <something> on CarShelf" (or just "play music")
            if (req.mediaId.isEmpty() && query != null) {
                val hits = snap.search(query)
                val tracks = when {
                    hits.isEmpty() -> snap.allSorted.shuffled()
                    // If the best hit names an album or artist, play all of it.
                    hits.first().album.equals(query.trim(), true) -> snap.albumsByKey[hits.first().albumKey]!!.tracks
                    hits.first().albumArtist.equals(query.trim(), true) ->
                        snap.artistsByKey[hits.first().artistKey]!!.albums.flatMap { it.tracks }
                    else -> hits
                }
                return MediaItemsWithStartPosition(tracks.map(::playableItem), 0, C.TIME_UNSET)
            }

            if (req.mediaId == SHUFFLE) {
                player.shuffleModeEnabled = false // list is already shuffled
                return MediaItemsWithStartPosition(snap.allSorted.shuffled().map(::playableItem), 0, C.TIME_UNSET)
            }

            // Tapped a song inside a list → queue the list from that song.
            if (req.mediaId.contains('/')) {
                val parent = req.mediaId.substringBeforeLast('/')
                val trackId = req.mediaId.substringAfterLast('/')
                val queue = queueFor(parent)
                if (queue != null) {
                    val idx = queue.indexOfFirst { it.id == trackId }.coerceAtLeast(0)
                    return MediaItemsWithStartPosition(queue.map(::playableItem), idx, startPositionMs)
                }
            }

            // Asked to play a browsable node (album/artist/folder) directly.
            queueFor(req.mediaId)?.let { q ->
                return MediaItemsWithStartPosition(q.map(::playableItem), 0, C.TIME_UNSET)
            }
        }

        // General case: resolve each item individually.
        val items = requested.mapNotNull { r -> snap.byId[r.mediaId.substringAfterLast('/')]?.let(::playableItem) }
        val idx = if (startIndex == C.INDEX_UNSET) 0 else startIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        return MediaItemsWithStartPosition(items, idx, startPositionMs)
    }

    private inner class Callback : MediaLibrarySession.Callback {

        override fun onGetLibraryRoot(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val extras = styleExtras(STYLE_LIST).apply { putBoolean(KEY_SEARCH_SUPPORTED, true) }
            return Futures.immediateFuture(
                LibraryResult.ofItem(item(ROOT)!!, LibraryParams.Builder().setExtras(extras).build())
            )
        }

        override fun onGetItem(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val it = item(mediaId)
            return Futures.immediateFuture(
                if (it != null) LibraryResult.ofItem(it, null)
                else LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
            )
        }

        override fun onGetChildren(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo,
            parentId: String, page: Int, pageSize: Int, params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val all = children(parentId)
                ?: return Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
            return Futures.immediateFuture(LibraryResult.ofItemList(pageOf(all, page, pageSize), params))
        }

        override fun onSearch(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> {
            session.notifySearchResultChanged(browser, query, Library.snapshot.search(query).size, params)
            return Futures.immediateFuture(LibraryResult.ofVoid())
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo,
            query: String, page: Int, pageSize: Int, params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val hits = Library.snapshot.search(query).map { listTrackItem("$ALBUM${it.albumKey}", it) }
            return Futures.immediateFuture(LibraryResult.ofItemList(pageOf(hits, page, pageSize), params))
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> =
            Futures.immediateFuture(buildQueue(mediaItems, C.INDEX_UNSET, C.TIME_UNSET).mediaItems.toMutableList())

        override fun onSetMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long,
        ): ListenableFuture<MediaItemsWithStartPosition> =
            Futures.immediateFuture(buildQueue(mediaItems, startIndex, startPositionMs))

        override fun onPlaybackResumption(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo,
        ): ListenableFuture<MediaItemsWithStartPosition> {
            val r = resumePoint()
            return if (r != null) Futures.immediateFuture(r)
            else Futures.immediateFailedFuture(UnsupportedOperationException("nothing to resume"))
        }
    }

    private fun <T> pageOf(list: List<T>, page: Int, pageSize: Int): ImmutableList<T> {
        if (pageSize <= 0 || pageSize == Int.MAX_VALUE) return ImmutableList.copyOf(list)
        val from = (page.toLong() * pageSize).coerceAtMost(list.size.toLong()).toInt()
        val to = (from + pageSize).coerceAtMost(list.size)
        return ImmutableList.copyOf(list.subList(from, to))
    }

    companion object {
        const val STARTUP_SYNC_DELAY_MIN = 3L

        const val ROOT = "root"
        const val HOME = "home"
        const val ARTISTS = "artists"
        const val ALBUMS = "albums"
        const val RECENT = "recent"
        const val SHUFFLE = "shuffle"
        const val ALL = "all"
        const val ARTIST = "artist:"
        const val ALBUM = "album:"
        const val FOLDER = "folder:"

        // Android Automotive browse hints (string keys so they work with any Media3 version)
        const val KEY_STYLE_BROWSABLE = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        const val KEY_STYLE_PLAYABLE = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        const val KEY_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
        const val STYLE_LIST = 1
        const val STYLE_GRID = 2
    }
}
