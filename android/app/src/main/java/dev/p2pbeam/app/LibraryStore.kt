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

data class CustomPlaylist(
    val id: String,
    val name: String,
    val tracks: List<SavedTrackItem>,
    val updatedAtMs: Long = 0L,
)

object LibraryStore {
    private const val PREFS_NAME = "p2pbeam_library"
    private const val KEY_BOOKMARKS = "folder_bookmarks"
    private const val KEY_HISTORY = "folder_history"
    private const val KEY_PLAYLISTS = "custom_playlists"
    private const val MAX_BOOKMARKS = 50
    private const val MAX_HISTORY = 15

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
