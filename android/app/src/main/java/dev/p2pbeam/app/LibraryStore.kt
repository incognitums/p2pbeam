package dev.p2pbeam.app

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class FolderShortcut(
    val id: String,
    val isRemote: Boolean,
    val hostName: String = "",
    val remotePath: String = "",
    val localBackend: String = "",
    val localFilePath: String = "",
    val localTreeUri: String = "",
    val localDocId: String = "",
    val localMediaRelPath: String = "",
    val label: String,
    val displayPath: String,
    val updatedAtMs: Long = 0L,
)

data class SavedTrackItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val isRemote: Boolean,
    val hostName: String = "",
    val remoteRelPath: String = "",
    val localUri: String = "",
    val localFilePath: String = "",
    val fileSize: Long = 0L,
)

enum class PlaylistSortMode {
    NAME_ASC,
    NAME_DESC,
    SIZE_DESC,
    SIZE_ASC,
    REVERSE,
}

data class CustomPlaylist(
    val id: String,
    val name: String,
    val tracks: List<SavedTrackItem>,
    val updatedAtMs: Long = 0L,
)

data class PlaylistHistoryEntry(
    val trackId: String,
    val title: String,
    val positionMs: Int,
    val durationMs: Int,
    val playedAtMs: Long,
)

data class PlaylistPlaybackState(
    val lastTrackId: String,
    val lastTrackTitle: String,
    val lastPositionMs: Int,
    val lastDurationMs: Int,
    val updatedAtMs: Long,
    val recent: List<PlaylistHistoryEntry> = emptyList(),
)

data class TrackBookmark(
    val id: String,
    val trackId: String,
    val positionMs: Int,
    val note: String,
    val createdAtMs: Long,
)

object LibraryStore {
    private const val PREFS_NAME = "p2pbeam_library"
    private const val KEY_BOOKMARKS = "folder_bookmarks"
    private const val KEY_HISTORY = "folder_history"
    private const val KEY_PLAYLISTS = "custom_playlists"
    private const val KEY_PLAYLIST_PLAYBACK_HISTORY = "playlist_playback_history"
    private const val KEY_TRACK_BOOKMARKS = "track_bookmarks"
    private const val MAX_BOOKMARKS = 50
    private const val MAX_HISTORY = 15
    private const val MAX_PLAYLIST_HISTORY = 10
    private const val MAX_TRACK_BOOKMARKS_PER_TRACK = 30
    private const val MAX_TRACK_BOOKMARKS_TOTAL = 300

    fun makeLocalShortcut(loc: LocalLocation, customLabel: String? = null): FolderShortcut {
        val id = when (loc.backend) {
            LocalBackend.ALL_FILES -> "local:file:${loc.fileDir?.absolutePath ?: loc.displayPath}"
            LocalBackend.SAF_TREE -> "local:saf:${loc.treeUri}|${loc.docId.orEmpty()}"
            LocalBackend.MEDIASTORE -> "local:media:${loc.mediaRelPath}"
        }
        val rawName = loc.fileDir?.name?.takeIf { it.isNotBlank() }
            ?: loc.displayPath.trimEnd('/').substringAfterLast('/').ifBlank { loc.displayPath }
        return FolderShortcut(
            id = id,
            isRemote = false,
            localBackend = loc.backend.name,
            localFilePath = loc.fileDir?.absolutePath.orEmpty(),
            localTreeUri = loc.treeUri?.toString().orEmpty(),
            localDocId = loc.docId.orEmpty(),
            localMediaRelPath = loc.mediaRelPath,
            label = customLabel ?: rawName,
            displayPath = loc.displayPath,
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    fun makeRemoteShortcut(
        hostName: String,
        remotePath: String,
        displayPath: String,
        customLabel: String? = null,
    ): FolderShortcut {
        val clean = remotePath.trim('/')
        val name = customLabel ?: clean.substringAfterLast('/').ifBlank { "$hostName /" }
        return FolderShortcut(
            id = "remote:$hostName:$clean",
            isRemote = true,
            hostName = hostName,
            remotePath = clean,
            label = name,
            displayPath = displayPath,
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    fun toLocalLocation(shortcut: FolderShortcut): LocalLocation? {
        if (shortcut.isRemote) return null
        return when (shortcut.localBackend) {
            LocalBackend.ALL_FILES.name -> {
                val f = File(shortcut.localFilePath)
                if (!f.isDirectory) null else LocalLocation(
                    backend = LocalBackend.ALL_FILES,
                    displayPath = shortcut.displayPath,
                    fileDir = f,
                )
            }
            LocalBackend.SAF_TREE.name -> {
                val uri = shortcut.localTreeUri.takeIf { it.isNotBlank() }?.let { Uri.parse(it) } ?: return null
                LocalLocation(
                    backend = LocalBackend.SAF_TREE,
                    displayPath = shortcut.displayPath,
                    treeUri = uri,
                    docId = shortcut.localDocId.takeIf { it.isNotBlank() },
                )
            }
            LocalBackend.MEDIASTORE.name -> LocalLocation(
                backend = LocalBackend.MEDIASTORE,
                displayPath = shortcut.displayPath,
                mediaRelPath = shortcut.localMediaRelPath.ifBlank { LocalStorageManager.DEFAULT_MEDIA_REL },
            )
            else -> null
        }
    }

    fun listBookmarks(context: Context): List<FolderShortcut> = readShortcuts(context, KEY_BOOKMARKS)

    fun isBookmarked(context: Context, id: String): Boolean {
        return listBookmarks(context).any { it.id == id }
    }

    fun toggleBookmark(context: Context, shortcut: FolderShortcut): Boolean {
        val cur = listBookmarks(context).toMutableList()
        val existed = cur.removeAll { it.id == shortcut.id }
        if (!existed) {
            cur.add(0, shortcut.copy(updatedAtMs = System.currentTimeMillis()))
            if (cur.size > MAX_BOOKMARKS) cur.subList(MAX_BOOKMARKS, cur.size).clear()
        }
        writeShortcuts(context, KEY_BOOKMARKS, cur)
        return !existed
    }

    fun removeBookmark(context: Context, id: String) {
        val next = listBookmarks(context).filterNot { it.id == id }
        writeShortcuts(context, KEY_BOOKMARKS, next)
    }

    fun listHistory(context: Context): List<FolderShortcut> = readShortcuts(context, KEY_HISTORY)

    fun recordHistory(context: Context, shortcut: FolderShortcut) {
        val cur = listHistory(context).toMutableList()
        cur.removeAll { it.id == shortcut.id }
        cur.add(0, shortcut.copy(updatedAtMs = System.currentTimeMillis()))
        if (cur.size > MAX_HISTORY) cur.subList(MAX_HISTORY, cur.size).clear()
        writeShortcuts(context, KEY_HISTORY, cur)
    }

    fun clearHistory(context: Context) {
        writeShortcuts(context, KEY_HISTORY, emptyList())
    }

    fun fromAudioTrack(track: AudioTrack): SavedTrackItem {
        return SavedTrackItem(
            id = track.id,
            title = track.title,
            subtitle = track.subtitle,
            isRemote = track.isRemote,
            hostName = track.hostName,
            remoteRelPath = track.remoteRelPath,
            localUri = if (track.isRemote) "" else track.uri.toString(),
            localFilePath = track.localFilePath,
            fileSize = track.fileSize,
        )
    }

    fun resolvePlayableTracks(
        items: List<SavedTrackItem>,
        connectedHost: String,
        isConnected: Boolean,
        fileShareUrl: String,
    ): Pair<List<AudioTrack>, Int> {
        val out = mutableListOf<AudioTrack>()
        var skipped = 0
        for (item in items) {
            if (item.isRemote) {
                val hostMatches = item.hostName.isBlank() || item.hostName == connectedHost
                if (!isConnected || !hostMatches || item.remoteRelPath.isBlank()) {
                    skipped++
                    continue
                }
                val segs = item.remoteRelPath.split('/').filter { it.isNotEmpty() }.joinToString("/") { Uri.encode(it) }
                val dlUrl = "$fileShareUrl/api/download?path=" + Uri.encode(item.remoteRelPath)
                out.add(
                    AudioTrack(
                        id = item.id,
                        title = item.title,
                        subtitle = item.subtitle,
                        uri = Uri.parse("$fileShareUrl/dav/$segs"),
                        fallbackUri = Uri.parse(dlUrl),
                        isRemote = true,
                        fileSize = item.fileSize,
                        downloadUrl = dlUrl,
                        hostName = item.hostName,
                        remoteRelPath = item.remoteRelPath,
                    ),
                )
            } else {
                val file = item.localFilePath.takeIf { it.isNotBlank() }?.let { File(it) }
                val resolvedUri = when {
                    file != null && file.isFile -> Uri.fromFile(file)
                    item.localUri.isNotBlank() -> Uri.parse(item.localUri)
                    else -> null
                }
                if (resolvedUri == null) {
                    skipped++
                    continue
                }
                out.add(
                    AudioTrack(
                        id = item.id,
                        title = item.title,
                        subtitle = item.subtitle,
                        uri = resolvedUri,
                        isRemote = false,
                        fileSize = item.fileSize,
                        localFilePath = item.localFilePath,
                    ),
                )
            }
        }
        return out to skipped
    }

    fun listPlaylists(context: Context): List<CustomPlaylist> {
        val raw = prefs(context).getString(KEY_PLAYLISTS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = mutableListOf<CustomPlaylist>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val tracksArr = o.optJSONArray("tracks") ?: JSONArray()
                val tracks = mutableListOf<SavedTrackItem>()
                for (j in 0 until tracksArr.length()) {
                    val to = tracksArr.optJSONObject(j) ?: continue
                    val tid = to.optString("id", "")
                    val title = to.optString("title", "")
                    if (tid.isBlank() || title.isBlank()) continue
                    tracks.add(
                        SavedTrackItem(
                            id = tid,
                            title = title,
                            subtitle = to.optString("subtitle", ""),
                            isRemote = to.optBoolean("isRemote", false),
                            hostName = to.optString("hostName", ""),
                            remoteRelPath = to.optString("remoteRelPath", ""),
                            localUri = to.optString("localUri", ""),
                            localFilePath = to.optString("localFilePath", ""),
                            fileSize = to.optLong("fileSize", 0L),
                        ),
                    )
                }
                val id = o.optString("id", "")
                val name = o.optString("name", "")
                if (id.isNotBlank() && name.isNotBlank()) {
                    out.add(CustomPlaylist(id, name, tracks, o.optLong("updatedAtMs", 0L)))
                }
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun findPlaylist(context: Context, id: String): CustomPlaylist? {
        return listPlaylists(context).firstOrNull { it.id == id }
    }

    fun createPlaylist(
        context: Context,
        name: String,
        initialTracks: List<SavedTrackItem> = emptyList(),
    ): CustomPlaylist {
        val cleanName = name.trim().ifBlank { "Playlist" }
        val deduped = initialTracks.distinctBy { it.id }
        val pl = CustomPlaylist(
            id = UUID.randomUUID().toString(),
            name = cleanName,
            tracks = deduped,
            updatedAtMs = System.currentTimeMillis(),
        )
        val next = listPlaylists(context).toMutableList().apply { add(0, pl) }
        writePlaylists(context, next)
        return pl
    }

    fun addTracksToPlaylist(
        context: Context,
        playlistId: String,
        newTracks: List<SavedTrackItem>,
    ): Int {
        var added = 0
        val now = System.currentTimeMillis()
        val next = listPlaylists(context).map { pl ->
            if (pl.id != playlistId) {
                pl
            } else {
                val existingIds = pl.tracks.mapTo(HashSet()) { it.id }
                val toAppend = newTracks.filter { existingIds.add(it.id) }
                added = toAppend.size
                if (added > 0) pl.copy(tracks = pl.tracks + toAppend, updatedAtMs = now) else pl
            }
        }
        if (added > 0) writePlaylists(context, next)
        return added
    }

    fun removeTrackFromPlaylist(context: Context, playlistId: String, trackId: String) {
        val now = System.currentTimeMillis()
        val next = listPlaylists(context).map { pl ->
            if (pl.id == playlistId) {
                pl.copy(tracks = pl.tracks.filterNot { it.id == trackId }, updatedAtMs = now)
            } else {
                pl
            }
        }
        writePlaylists(context, next)
    }

    fun renamePlaylist(context: Context, playlistId: String, newName: String) {
        val clean = newName.trim()
        if (clean.isEmpty()) return
        val now = System.currentTimeMillis()
        val next = listPlaylists(context).map { pl ->
            if (pl.id == playlistId) pl.copy(name = clean, updatedAtMs = now) else pl
        }
        writePlaylists(context, next)
    }

    fun deletePlaylist(context: Context, playlistId: String) {
        writePlaylists(context, listPlaylists(context).filterNot { it.id == playlistId })
        clearPlaylistPlaybackHistory(context, playlistId)
    }

    fun recordPlaylistPlayback(
        context: Context,
        playlistId: String,
        trackId: String,
        title: String,
        positionMs: Int,
        durationMs: Int,
    ) {
        if (playlistId.isBlank() || trackId.isBlank()) return
        val now = System.currentTimeMillis()
        val safePos = positionMs.coerceAtLeast(0)
        val safeDur = durationMs.coerceAtLeast(0)
        val root = readPlaybackHistoryMap(context)
        val existingObj = root.optJSONObject(playlistId)
        val recent = mutableListOf<PlaylistHistoryEntry>()
        val recentArr = existingObj?.optJSONArray("recent")
        if (recentArr != null) {
            for (i in 0 until recentArr.length()) {
                val eo = recentArr.optJSONObject(i) ?: continue
                val eid = eo.optString("trackId", "")
                if (eid.isBlank() || eid == trackId) continue
                recent.add(
                    PlaylistHistoryEntry(
                        trackId = eid,
                        title = eo.optString("title", ""),
                        positionMs = eo.optInt("positionMs", 0),
                        durationMs = eo.optInt("durationMs", 0),
                        playedAtMs = eo.optLong("playedAtMs", 0L),
                    ),
                )
            }
        }
        recent.add(
            0,
            PlaylistHistoryEntry(
                trackId = trackId,
                title = title,
                positionMs = safePos,
                durationMs = safeDur,
                playedAtMs = now,
            ),
        )
        if (recent.size > MAX_PLAYLIST_HISTORY) {
            recent.subList(MAX_PLAYLIST_HISTORY, recent.size).clear()
        }
        val outRecentArr = JSONArray()
        for (entry in recent) {
            outRecentArr.put(
                JSONObject()
                    .put("trackId", entry.trackId)
                    .put("title", entry.title)
                    .put("positionMs", entry.positionMs)
                    .put("durationMs", entry.durationMs)
                    .put("playedAtMs", entry.playedAtMs),
            )
        }
        val stateObj = JSONObject()
            .put("lastTrackId", trackId)
            .put("lastTrackTitle", title)
            .put("lastPositionMs", safePos)
            .put("lastDurationMs", safeDur)
            .put("updatedAtMs", now)
            .put("recent", outRecentArr)
        root.put(playlistId, stateObj)
        prefs(context).edit().putString(KEY_PLAYLIST_PLAYBACK_HISTORY, root.toString()).apply()
    }

    fun getPlaylistPlaybackState(context: Context, playlistId: String): PlaylistPlaybackState? {
        if (playlistId.isBlank()) return null
        val o = readPlaybackHistoryMap(context).optJSONObject(playlistId) ?: return null
        val lastId = o.optString("lastTrackId", "")
        if (lastId.isBlank()) return null
        val recentArr = o.optJSONArray("recent")
        val recent = mutableListOf<PlaylistHistoryEntry>()
        if (recentArr != null) {
            for (i in 0 until recentArr.length()) {
                val eo = recentArr.optJSONObject(i) ?: continue
                val eid = eo.optString("trackId", "")
                if (eid.isBlank()) continue
                recent.add(
                    PlaylistHistoryEntry(
                        trackId = eid,
                        title = eo.optString("title", ""),
                        positionMs = eo.optInt("positionMs", 0),
                        durationMs = eo.optInt("durationMs", 0),
                        playedAtMs = eo.optLong("playedAtMs", 0L),
                    ),
                )
            }
        }
        return PlaylistPlaybackState(
            lastTrackId = lastId,
            lastTrackTitle = o.optString("lastTrackTitle", ""),
            lastPositionMs = o.optInt("lastPositionMs", 0),
            lastDurationMs = o.optInt("lastDurationMs", 0),
            updatedAtMs = o.optLong("updatedAtMs", 0L),
            recent = recent,
        )
    }

    fun clearPlaylistPlaybackHistory(context: Context, playlistId: String) {
        if (playlistId.isBlank()) return
        val root = readPlaybackHistoryMap(context)
        if (!root.has(playlistId)) return
        root.remove(playlistId)
        prefs(context).edit().putString(KEY_PLAYLIST_PLAYBACK_HISTORY, root.toString()).apply()
    }

    private fun readAllTrackBookmarks(context: Context): MutableList<TrackBookmark> {
        val raw = prefs(context).getString(KEY_TRACK_BOOKMARKS, null) ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            val out = mutableListOf<TrackBookmark>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                val trackId = o.optString("trackId", "")
                if (id.isBlank() || trackId.isBlank()) continue
                out.add(
                    TrackBookmark(
                        id = id,
                        trackId = trackId,
                        positionMs = o.optInt("positionMs", 0).coerceAtLeast(0),
                        note = o.optString("note", ""),
                        createdAtMs = o.optLong("createdAtMs", 0L),
                    ),
                )
            }
            out
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    private fun writeAllTrackBookmarks(context: Context, items: List<TrackBookmark>) {
        val arr = JSONArray()
        for (bm in items) {
            arr.put(
                JSONObject()
                    .put("id", bm.id)
                    .put("trackId", bm.trackId)
                    .put("positionMs", bm.positionMs)
                    .put("note", bm.note)
                    .put("createdAtMs", bm.createdAtMs),
            )
        }
        prefs(context).edit().putString(KEY_TRACK_BOOKMARKS, arr.toString()).apply()
    }

    fun listTrackBookmarks(context: Context, trackId: String): List<TrackBookmark> {
        if (trackId.isBlank()) return emptyList()
        return readAllTrackBookmarks(context)
            .filter { it.trackId == trackId }
            .sortedBy { it.positionMs }
    }

    fun addTrackBookmark(
        context: Context,
        trackId: String,
        positionMs: Int,
        note: String,
    ): TrackBookmark? {
        if (trackId.isBlank()) return null
        val safePos = positionMs.coerceAtLeast(0)
        val cleanNote = note.trim().ifBlank { "Bookmark · ${AudioPlayerManager.formatTimeMs(safePos)}" }
        val bm = TrackBookmark(
            id = UUID.randomUUID().toString(),
            trackId = trackId,
            positionMs = safePos,
            note = cleanNote,
            createdAtMs = System.currentTimeMillis(),
        )
        val all = readAllTrackBookmarks(context)
        all.add(0, bm)
        val perTrack = all.filter { it.trackId == trackId }.sortedByDescending { it.createdAtMs }
        if (perTrack.size > MAX_TRACK_BOOKMARKS_PER_TRACK) {
            val dropIds = perTrack.drop(MAX_TRACK_BOOKMARKS_PER_TRACK).mapTo(HashSet()) { it.id }
            all.removeAll { it.id in dropIds }
        }
        val trimmed = all.sortedByDescending { it.createdAtMs }.take(MAX_TRACK_BOOKMARKS_TOTAL)
        writeAllTrackBookmarks(context, trimmed)
        return bm
    }

    fun removeTrackBookmark(context: Context, id: String): Boolean {
        if (id.isBlank()) return false
        val all = readAllTrackBookmarks(context)
        val removed = all.removeAll { it.id == id }
        if (removed) writeAllTrackBookmarks(context, all)
        return removed
    }

    private fun readPlaybackHistoryMap(context: Context): JSONObject {
        val raw = prefs(context).getString(KEY_PLAYLIST_PLAYBACK_HISTORY, null) ?: return JSONObject()
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            JSONObject()
        }
    }

    fun naturalCompare(a: String, b: String): Int {
        var i = 0
        var j = 0
        val lenA = a.length
        val lenB = b.length
        while (i < lenA && j < lenB) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                val startA = i
                while (i < lenA && a[i].isDigit()) i++
                val startB = j
                while (j < lenB && b[j].isDigit()) j++
                val numA = a.substring(startA, i).trimStart('0')
                val numB = b.substring(startB, j).trimStart('0')
                if (numA.length != numB.length) return numA.length.compareTo(numB.length)
                val cmp = numA.compareTo(numB)
                if (cmp != 0) return cmp
                val rawLenCmp = (i - startA).compareTo(j - startB)
                if (rawLenCmp != 0) return rawLenCmp
            } else {
                val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (cmp != 0) return cmp
                i++
                j++
            }
        }
        return lenA.compareTo(lenB)
    }

    private fun <T> sortTrackList(
        tracks: List<T>,
        mode: PlaylistSortMode,
        titleOf: (T) -> String,
        sizeOf: (T) -> Long,
    ): List<T> {
        return when (mode) {
            PlaylistSortMode.NAME_ASC -> tracks.sortedWith { x, y -> naturalCompare(titleOf(x), titleOf(y)) }
            PlaylistSortMode.NAME_DESC -> tracks.sortedWith { x, y -> naturalCompare(titleOf(y), titleOf(x)) }
            PlaylistSortMode.SIZE_DESC -> tracks.sortedWith(
                Comparator { x, y ->
                    val s = sizeOf(y).compareTo(sizeOf(x))
                    if (s != 0) s else naturalCompare(titleOf(x), titleOf(y))
                },
            )
            PlaylistSortMode.SIZE_ASC -> tracks.sortedWith(
                Comparator { x, y ->
                    val s = sizeOf(x).compareTo(sizeOf(y))
                    if (s != 0) s else naturalCompare(titleOf(x), titleOf(y))
                },
            )
            PlaylistSortMode.REVERSE -> tracks.reversed()
        }
    }

    fun sortSavedTracks(tracks: List<SavedTrackItem>, mode: PlaylistSortMode): List<SavedTrackItem> =
        sortTrackList(tracks, mode, { it.title }, { it.fileSize })

    fun sortAudioTracks(tracks: List<AudioTrack>, mode: PlaylistSortMode): List<AudioTrack> =
        sortTrackList(tracks, mode, { it.title }, { it.fileSize })

    fun replacePlaylistTracks(context: Context, playlistId: String, newTracks: List<SavedTrackItem>) {
        val now = System.currentTimeMillis()
        val deduped = newTracks.distinctBy { it.id }
        val next = listPlaylists(context).map { pl ->
            if (pl.id == playlistId) pl.copy(tracks = deduped, updatedAtMs = now) else pl
        }
        writePlaylists(context, next)
    }

    fun moveTrackInPlaylist(context: Context, playlistId: String, fromIndex: Int, toIndex: Int): Boolean {
        var moved = false
        val now = System.currentTimeMillis()
        val next = listPlaylists(context).map { pl ->
            if (pl.id == playlistId && fromIndex in pl.tracks.indices && toIndex in pl.tracks.indices && fromIndex != toIndex) {
                val mutable = pl.tracks.toMutableList()
                val item = mutable.removeAt(fromIndex)
                mutable.add(toIndex, item)
                moved = true
                pl.copy(tracks = mutable, updatedAtMs = now)
            } else {
                pl
            }
        }
        if (moved) writePlaylists(context, next)
        return moved
    }

    fun sortPlaylist(context: Context, playlistId: String, mode: PlaylistSortMode) {
        val now = System.currentTimeMillis()
        val next = listPlaylists(context).map { pl ->
            if (pl.id == playlistId) {
                pl.copy(tracks = sortSavedTracks(pl.tracks, mode), updatedAtMs = now)
            } else {
                pl
            }
        }
        writePlaylists(context, next)
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun readShortcuts(context: Context, key: String): List<FolderShortcut> {
        val raw = prefs(context).getString(key, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = mutableListOf<FolderShortcut>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                val label = o.optString("label", "")
                val displayPath = o.optString("displayPath", "")
                if (id.isBlank() || displayPath.isBlank()) continue
                out.add(
                    FolderShortcut(
                        id = id,
                        isRemote = o.optBoolean("isRemote", false),
                        hostName = o.optString("hostName", ""),
                        remotePath = o.optString("remotePath", ""),
                        localBackend = o.optString("localBackend", ""),
                        localFilePath = o.optString("localFilePath", ""),
                        localTreeUri = o.optString("localTreeUri", ""),
                        localDocId = o.optString("localDocId", ""),
                        localMediaRelPath = o.optString("localMediaRelPath", ""),
                        label = label.ifBlank { displayPath },
                        displayPath = displayPath,
                        updatedAtMs = o.optLong("updatedAtMs", 0L),
                    ),
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun writeShortcuts(context: Context, key: String, items: List<FolderShortcut>) {
        val arr = JSONArray()
        for (s in items) {
            arr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("isRemote", s.isRemote)
                    .put("hostName", s.hostName)
                    .put("remotePath", s.remotePath)
                    .put("localBackend", s.localBackend)
                    .put("localFilePath", s.localFilePath)
                    .put("localTreeUri", s.localTreeUri)
                    .put("localDocId", s.localDocId)
                    .put("localMediaRelPath", s.localMediaRelPath)
                    .put("label", s.label)
                    .put("displayPath", s.displayPath)
                    .put("updatedAtMs", s.updatedAtMs),
            )
        }
        prefs(context).edit().putString(key, arr.toString()).apply()
    }

    private fun writePlaylists(context: Context, items: List<CustomPlaylist>) {
        val arr = JSONArray()
        for (pl in items) {
            val tArr = JSONArray()
            for (t in pl.tracks) {
                tArr.put(
                    JSONObject()
                        .put("id", t.id)
                        .put("title", t.title)
                        .put("subtitle", t.subtitle)
                        .put("isRemote", t.isRemote)
                        .put("hostName", t.hostName)
                        .put("remoteRelPath", t.remoteRelPath)
                        .put("localUri", t.localUri)
                        .put("localFilePath", t.localFilePath)
                        .put("fileSize", t.fileSize),
                )
            }
            arr.put(
                JSONObject()
                    .put("id", pl.id)
                    .put("name", pl.name)
                    .put("tracks", tArr)
                    .put("updatedAtMs", pl.updatedAtMs),
            )
        }
        prefs(context).edit().putString(KEY_PLAYLISTS, arr.toString()).apply()
    }
}
