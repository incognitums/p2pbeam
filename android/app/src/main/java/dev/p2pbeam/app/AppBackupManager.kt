package dev.p2pbeam.app

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader

data class BackupImportSummary(
    val savedPeers: Int,
    val playlists: Int,
    val bookmarks: Int,
    val audioChannels: Int,
    val hasPhotoBackupConfig: Boolean,
)

object AppBackupManager {
    private const val BACKUP_FORMAT_VERSION = 1

    fun buildBackupJson(context: Context): String {
        val app = context.applicationContext
        val mainPrefs = app.getSharedPreferences("p2pbeam", Context.MODE_PRIVATE)
        val libPrefs = app.getSharedPreferences("p2pbeam_library", Context.MODE_PRIVATE)
        val audioPrefs = app.getSharedPreferences("p2pbeam_pc_audio", Context.MODE_PRIVATE)
        val photoPrefs = app.getSharedPreferences("p2pbeam_photo_backup", Context.MODE_PRIVATE)

        val root = JSONObject().apply {
            put("app", "p2pbeam")
            put("formatVersion", BACKUP_FORMAT_VERSION)
            put("exportedAtMs", System.currentTimeMillis())
            put("saved_peers", parseJsonArrayOrEmpty(mainPrefs.getString("saved_peers", "[]")))
            put(
                "library",
                JSONObject().apply {
                    put("folder_bookmarks", parseJsonArrayOrEmpty(libPrefs.getString("folder_bookmarks", "[]")))
                    put("custom_playlists", parseJsonArrayOrEmpty(libPrefs.getString("custom_playlists", "[]")))
                    put(
                        "playlist_playback_history",
                        parseJsonObjectOrEmpty(libPrefs.getString("playlist_playback_history", "{}")),
                    )
                    put(
                        "track_bookmarks",
                        parseJsonObjectOrEmpty(libPrefs.getString("track_bookmarks", "{}")),
                    )
                },
            )
            put(
                "pc_audio",
                JSONObject().apply {
                    put("saved_channels", parseJsonArrayOrEmpty(audioPrefs.getString("saved_channels", "[]")))
                    put("buffer_preset", audioPrefs.getString("buffer_preset", "balanced") ?: "balanced")
                    put("volume", audioPrefs.getFloat("volume", 1.0f).toDouble())
                },
            )
            put(
                "photo_backup",
                JSONObject().apply {
                    put("enabled", photoPrefs.getBoolean("enabled", false))
                    put("source_path", photoPrefs.getString("source_path", "") ?: "")
                    put("remote_dir", photoPrefs.getString("remote_dir", "") ?: "")
                },
            )
        }
        return root.toString(2)
    }

    fun exportToUri(context: Context, uri: Uri): Result<String> = runCatching {
        val json = buildBackupJson(context)
        context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
            out.write(json.toByteArray(Charsets.UTF_8))
            out.flush()
        } ?: error("Cannot open output file")
        json
    }

    fun importFromUri(context: Context, uri: Uri): Result<BackupImportSummary> = runCatching {
        val raw = context.contentResolver.openInputStream(uri)?.use { input ->
            BufferedReader(InputStreamReader(input, Charsets.UTF_8)).readText()
        } ?: error("Cannot read backup file")
        importBackupJson(context, raw)
    }

    fun importBackupJson(context: Context, rawJson: String): BackupImportSummary {
        val root = JSONObject(rawJson)
        if (root.optString("app") != "p2pbeam") {
            error("Invalid backup file (not a p2pbeam backup)")
        }
        val app = context.applicationContext
        val mainPrefs = app.getSharedPreferences("p2pbeam", Context.MODE_PRIVATE)
        val libPrefs = app.getSharedPreferences("p2pbeam_library", Context.MODE_PRIVATE)
        val audioPrefs = app.getSharedPreferences("p2pbeam_pc_audio", Context.MODE_PRIVATE)
        val photoPrefs = app.getSharedPreferences("p2pbeam_photo_backup", Context.MODE_PRIVATE)

        val peers = root.optJSONArray("saved_peers") ?: JSONArray()
        mainPrefs.edit().putString("saved_peers", peers.toString()).apply()

        val libObj = root.optJSONObject("library")
        val bookmarks = libObj?.optJSONArray("folder_bookmarks") ?: JSONArray()
        val playlists = libObj?.optJSONArray("custom_playlists") ?: JSONArray()
        val playbackHistory = libObj?.optJSONObject("playlist_playback_history") ?: JSONObject()
        val trackBookmarks = libObj?.optJSONObject("track_bookmarks") ?: JSONObject()
        libPrefs.edit()
            .putString("folder_bookmarks", bookmarks.toString())
            .putString("custom_playlists", playlists.toString())
            .putString("playlist_playback_history", playbackHistory.toString())
            .putString("track_bookmarks", trackBookmarks.toString())
            .apply()

        val audioObj = root.optJSONObject("pc_audio")
        val channels = audioObj?.optJSONArray("saved_channels") ?: JSONArray()
        val preset = audioObj?.optString("buffer_preset", "balanced").orEmpty().ifBlank { "balanced" }
        val vol = (audioObj?.optDouble("volume", 1.0) ?: 1.0).toFloat().coerceIn(0f, 1f)
        audioPrefs.edit()
            .putString("saved_channels", channels.toString())
            .putString("buffer_preset", preset)
            .putFloat("volume", vol)
            .apply()

        val photoObj = root.optJSONObject("photo_backup")
        val hasPhotoCfg = photoObj != null
        if (photoObj != null) {
            photoPrefs.edit()
                .putBoolean("enabled", photoObj.optBoolean("enabled", false))
                .putString("source_path", photoObj.optString("source_path", ""))
                .putString("remote_dir", photoObj.optString("remote_dir", ""))
                .apply()
        }

        return BackupImportSummary(
            savedPeers = peers.length(),
            playlists = playlists.length(),
            bookmarks = bookmarks.length(),
            audioChannels = channels.length(),
            hasPhotoBackupConfig = hasPhotoCfg,
        )
    }

    private fun parseJsonArrayOrEmpty(raw: String?): JSONArray =
        runCatching { JSONArray(raw ?: "[]") }.getOrElse { JSONArray() }

    private fun parseJsonObjectOrEmpty(raw: String?): JSONObject =
        runCatching { JSONObject(raw ?: "{}") }.getOrElse { JSONObject() }
}
