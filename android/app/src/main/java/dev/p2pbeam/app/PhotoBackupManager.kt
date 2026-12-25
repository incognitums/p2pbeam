package dev.p2pbeam.app

import android.content.Context
import android.os.Build
import android.os.Environment
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class PhotoBackupConfig(
    val enabled: Boolean,
    val sourcePath: String,
    val remoteDir: String,
    val lastBackupMs: Long,
    val lastBackedUpCount: Int,
)

data class PhotoBackupRunResult(
    val scanned: Int,
    val queued: Int,
    val skippedAlreadyExists: Int,
    val remoteDir: String,
)

object PhotoBackupManager {
    private const val PREFS_NAME = "p2pbeam_photo_backup"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SOURCE_PATH = "source_path"
    private const val KEY_REMOTE_DIR = "remote_dir"
    private const val KEY_LAST_BACKUP_MS = "last_backup_ms"
    private const val KEY_LAST_BACKUP_COUNT = "last_backup_count"
    private const val MAX_BATCH_FILES = 200
    const val AUTO_BACKUP_COOLDOWN_MS = 5 * 60 * 1000L

    fun defaultSourceDir(): String {
        val dcim = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
        val camera = File(dcim, "Camera")
        return if (camera.isDirectory) camera.absolutePath else dcim.absolutePath
    }

    fun defaultRemoteDir(): String {
        val model = (Build.MODEL ?: "Android").replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "Android" }
        return "PhoneBackup/$model"
    }

    fun getConfig(context: Context): PhotoBackupConfig {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val src = prefs.getString(KEY_SOURCE_PATH, "").orEmpty().ifBlank { defaultSourceDir() }
        val remote = prefs.getString(KEY_REMOTE_DIR, "").orEmpty().ifBlank { defaultRemoteDir() }
        return PhotoBackupConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            sourcePath = src,
            remoteDir = remote,
            lastBackupMs = prefs.getLong(KEY_LAST_BACKUP_MS, 0L),
            lastBackedUpCount = prefs.getInt(KEY_LAST_BACKUP_COUNT, 0),
        )
    }

    fun saveConfig(context: Context, enabled: Boolean, sourcePath: String, remoteDir: String) {
        val cleanRemote = remoteDir.trim().replace('\\', '/').trim('/')
            .ifBlank { defaultRemoteDir() }
        val cleanSource = sourcePath.trim().ifBlank { defaultSourceDir() }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, enabled)
            .putString(KEY_SOURCE_PATH, cleanSource)
            .putString(KEY_REMOTE_DIR, cleanRemote)
            .apply()
    }

    fun isAutoBackupEnabled(context: Context): Boolean = getConfig(context).enabled

    fun shouldRunAutoBackup(context: Context): Boolean {
        val cfg = getConfig(context)
        if (!cfg.enabled) return false
        return System.currentTimeMillis() - cfg.lastBackupMs >= AUTO_BACKUP_COOLDOWN_MS
    }

    fun runIncrementalBackup(
        context: Context,
        fileShareUrl: String,
    ): Result<PhotoBackupRunResult> = runCatching {
        val app = context.applicationContext
        val cfg = getConfig(app)
        val srcDir = File(cfg.sourcePath)
        if (!srcDir.exists() || !srcDir.isDirectory) {
            error("Source folder not found: ${cfg.sourcePath}")
        }

        // Ensure remote directory exists (ignore 409 / already exists)
        ensureRemoteDir(fileShareUrl, cfg.remoteDir)

        // Fetch existing remote entries (name -> size)
        val existing = fetchRemoteNameSizes(fileShareUrl, cfg.remoteDir)

        val localFiles = srcDir.listFiles()
            ?.filter { f ->
                f.isFile &&
                    !f.name.startsWith(".") &&
                    !f.name.startsWith(".trashed-") &&
                    !f.name.startsWith(".pending-")
            }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

        var queued = 0
        var skipped = 0
        for (file in localFiles) {
            val pair = file.name to file.length()
            if (existing.contains(pair)) {
                skipped++
                continue
            }
            if (queued >= MAX_BATCH_FILES) break
            TransferManager.enqueueLocalFileUpload(app, file, fileShareUrl, cfg.remoteDir)
            queued++
        }

        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putLong(KEY_LAST_BACKUP_MS, System.currentTimeMillis())
            .putInt(KEY_LAST_BACKUP_COUNT, queued)
            .apply()

        PhotoBackupRunResult(
            scanned = localFiles.size,
            queued = queued,
            skippedAlreadyExists = skipped,
            remoteDir = cfg.remoteDir,
        )
    }

    private fun ensureRemoteDir(fileShareUrl: String, remoteDir: String) {
        val parts = remoteDir.split('/').filter { it.isNotBlank() }
        var cur = ""
        for (part in parts) {
            cur = if (cur.isEmpty()) part else "$cur/$part"
            val conn = (URL("$fileShareUrl/api/mkdir").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            try {
                val payload = JSONObject().put("path", cur).toString()
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                conn.responseCode // trigger request; ignore 409/already exists
            } catch (_: Exception) {
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun fetchRemoteNameSizes(fileShareUrl: String, remoteDir: String): Set<Pair<String, Long>> {
        val encoded = URLEncoder.encode(remoteDir, "UTF-8")
        val conn = (URL("$fileShareUrl/api/list?path=$encoded").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 10000
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) return emptySet()
            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val json = JSONObject(body)
            val entries = json.optJSONArray("entries") ?: return emptySet()
            val out = mutableSetOf<Pair<String, Long>>()
            for (i in 0 until entries.length()) {
                val obj = entries.optJSONObject(i) ?: continue
                if (obj.optString("type") == "dir") continue
                out.add(obj.optString("name") to obj.optLong("size", -1L))
            }
            out
        } catch (_: Exception) {
            emptySet()
        } finally {
            conn.disconnect()
        }
    }
}
