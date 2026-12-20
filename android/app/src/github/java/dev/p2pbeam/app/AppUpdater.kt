package dev.p2pbeam.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

data class ReleaseInfo(
    val tagName: String,
    val htmlUrl: String,
    val body: String,
    val apkName: String,
    val apkDownloadUrl: String,
    val sha256Url: String?,
)

object AppUpdater {
    private const val LATEST_RELEASE_URL = "https://api.github.com/repos/incognitums/p2pbeam/releases/latest"
    private const val PREFS_NAME = "p2pbeam_updater"
    private const val KEY_LAST_CHECK_MS = "last_check_ms"
    private const val KEY_SKIPPED_TAG = "skipped_tag"
    private const val CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000

    private val mainHandler = Handler(Looper.getMainLooper())
    private val checkInFlight = AtomicBoolean(false)

    fun checkSilentlyIfDue(activity: Activity) {
        val prefs = activity.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val last = prefs.getLong(KEY_LAST_CHECK_MS, 0L)
        if (last > 0L && now - last < CHECK_INTERVAL_MS) return
        if (!checkInFlight.compareAndSet(false, true)) return

        val appCtx = activity.applicationContext
        val currentVersion = getCurrentVersionName(appCtx)
        thread(name = "p2pbeam-updater-check") {
            try {
                val release = fetchLatestRelease()
                prefs.edit().putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis()).apply()
                if (release != null) {
                    val skipped = prefs.getString(KEY_SKIPPED_TAG, null)
                    if (skipped != release.tagName && isNewerVersion(release.tagName, currentVersion)) {
                        mainHandler.post {
                            if (!activity.isFinishing && !activity.isDestroyed) {
                                showUpdateAvailableDialog(activity, release, currentVersion)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Silent check: ignore network/parse failures
            } finally {
                checkInFlight.set(false)
            }
        }
    }

    fun checkManual(activity: Activity) {
        if (!checkInFlight.compareAndSet(false, true)) {
            Toast.makeText(activity, "Already checking for updates...", Toast.LENGTH_SHORT).show()
            return
        }
        val appCtx = activity.applicationContext
        val currentVersion = getCurrentVersionName(appCtx)
        val checkingDialog = AlertDialog.Builder(activity)
            .setTitle("Checking for Updates")
            .setMessage("Contacting GitHub Releases...")
            .setCancelable(false)
            .create()
        checkingDialog.show()

        thread(name = "p2pbeam-updater-manual") {
            val result = runCatching { fetchLatestRelease() }
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis())
                .apply()
            mainHandler.post {
                checkInFlight.set(false)
                if (activity.isFinishing || activity.isDestroyed) return@post
                runCatching { checkingDialog.dismiss() }
                result.onSuccess { release ->
                    if (release == null) {
                        AlertDialog.Builder(activity)
                            .setTitle("No APK Found")
                            .setMessage("Latest GitHub Release does not contain an APK asset.")
                            .setPositiveButton("OK", null)
                            .show()
                    } else if (isNewerVersion(release.tagName, currentVersion)) {
                        showUpdateAvailableDialog(activity, release, currentVersion)
                    } else {
                        AlertDialog.Builder(activity)
                            .setTitle("You're Up to Date")
                            .setMessage("Current version: v$currentVersion\nLatest release: ${release.tagName}")
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }.onFailure { err ->
                    AlertDialog.Builder(activity)
                        .setTitle("Update Check Failed")
                        .setMessage(err.message ?: "Unable to reach GitHub Releases.")
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
        }
    }

    private fun getCurrentVersionName(context: Context): String {
        return try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.0.0"
        } catch (_: Exception) {
            "0.0.0"
        }
    }

    internal fun normalizeVersion(raw: String): List<Int> {
        val cleaned = raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
            .trim()
        if (cleaned.isEmpty()) return listOf(0)
        return cleaned.split('.').map { part ->
            part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
    }

    internal fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
        val remote = normalizeVersion(remoteTag)
        val local = normalizeVersion(currentVersion)
        val maxLen = maxOf(remote.size, local.size)
        for (i in 0 until maxLen) {
            val r = remote.getOrElse(i) { 0 }
            val l = local.getOrElse(i) { 0 }
            if (r != l) return r > l
        }
        return false
    }

    private fun fetchLatestRelease(): ReleaseInfo? {
        val conn = (URL(LATEST_RELEASE_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "p2pbeam-android")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("GitHub API returned HTTP $code")
            }
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val obj = JSONObject(text)
            val tag = obj.optString("tag_name", "").trim()
            val htmlUrl = obj.optString("html_url", "").trim()
            val body = obj.optString("body", "").trim()
            val assets = obj.optJSONArray("assets") ?: return null

            var preferredName: String? = null
            var preferredUrl: String? = null
            var fallbackName: String? = null
            var fallbackUrl: String? = null
            var sha256Url: String? = null

            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "")
                val dlUrl = asset.optString("browser_download_url", "")
                if (name.isBlank() || dlUrl.isBlank()) continue

                if (name.equals("SHA256SUMS.txt", ignoreCase = true)) {
                    sha256Url = dlUrl
                } else if (name.endsWith(".apk", ignoreCase = true)) {
                    if (fallbackUrl == null) {
                        fallbackName = name
                        fallbackUrl = dlUrl
                    }
                    if (name.startsWith("p2pbeam-android-", ignoreCase = true) &&
                        name.endsWith("-slim.apk", ignoreCase = true)
                    ) {
                        preferredName = name
                        preferredUrl = dlUrl
                    }
                }
            }

            val finalName = preferredName ?: fallbackName ?: return null
            val finalUrl = preferredUrl ?: fallbackUrl ?: return null
            if (tag.isBlank()) return null

            ReleaseInfo(
                tagName = tag,
                htmlUrl = htmlUrl,
                body = body,
                apkName = finalName,
                apkDownloadUrl = finalUrl,
                sha256Url = sha256Url,
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun showUpdateAvailableDialog(
        activity: Activity,
        release: ReleaseInfo,
        currentVersion: String,
    ) {
        val notes = release.body.take(800).let {
            if (release.body.length > 800) "$it…" else it
        }.ifBlank { "New release available on GitHub." }

        AlertDialog.Builder(activity)
            .setTitle("Update Available: ${release.tagName}")
            .setMessage("Current: v$currentVersion\nFile: ${release.apkName}\n\n$notes")
            .setPositiveButton("Download & Install") { _, _ ->
                startDownloadAndInstall(activity, release)
            }
            .setNeutralButton("Skip this version") { _, _ ->
                activity.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_SKIPPED_TAG, release.tagName)
                    .apply()
                Toast.makeText(activity, "Skipped ${release.tagName}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun startDownloadAndInstall(activity: Activity, release: ReleaseInfo) {
        val cancelled = AtomicBoolean(false)
        val pad = FileViewUi.dp(activity, 20)
        val statusTv = TextView(activity).apply {
            text = "Preparing download..."
            textSize = 13.5f
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = FileViewUi.dp(activity, 12)
            }
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, FileViewUi.dp(activity, 14), pad, FileViewUi.dp(activity, 6))
            addView(statusTv)
            addView(progressBar)
        }

        val dlg = AlertDialog.Builder(activity)
            .setTitle("Downloading ${release.tagName}")
            .setView(container)
            .setCancelable(false)
            .setNegativeButton("Cancel") { _, _ ->
                cancelled.set(true)
            }
            .create()
        dlg.show()

        val appCtx = activity.applicationContext
        thread(name = "p2pbeam-updater-download") {
            val updatesDir = File(appCtx.cacheDir, "updates")
            updatesDir.mkdirs()
            updatesDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(".apk", ignoreCase = true)) {
                    runCatching { f.delete() }
                }
            }
            val safeName = release.apkName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val targetApk = File(updatesDir, safeName)

            val outcome = runCatching {
                val conn = (URL(release.apkDownloadUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "p2pbeam-android")
                }
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        throw IllegalStateException("Download failed (HTTP $code)")
                    }
                    val total = conn.contentLengthLong
                    BufferedInputStream(conn.inputStream).use { input ->
                        FileOutputStream(targetApk).use { output ->
                            val buf = ByteArray(16 * 1024)
                            var downloaded = 0L
                            var lastPct = -1
                            while (true) {
                                if (cancelled.get()) {
                                    throw IllegalStateException("Download cancelled")
                                }
                                val read = input.read(buf)
                                if (read == -1) break
                                output.write(buf, 0, read)
                                downloaded += read
                                if (total > 0L) {
                                    val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        mainHandler.post {
                                            progressBar.isIndeterminate = false
                                            progressBar.progress = pct
                                            statusTv.text = "Downloading ${release.apkName} ($pct%)"
                                        }
                                    }
                                } else {
                                    val mb = String.format(Locale.US, "%.1f MB", downloaded / (1024.0 * 1024.0))
                                    mainHandler.post {
                                        statusTv.text = "Downloading ${release.apkName} ($mb)"
                                    }
                                }
                            }
                            output.flush()
                        }
                    }
                } finally {
                    conn.disconnect()
                }

                if (!release.sha256Url.isNullOrBlank()) {
                    mainHandler.post {
                        progressBar.isIndeterminate = true
                        statusTv.text = "Verifying SHA-256 checksum..."
                    }
                    val expectedHash = fetchExpectedSha256(release.sha256Url, release.apkName)
                    if (!expectedHash.isNullOrBlank()) {
                        val actualHash = computeSha256(targetApk)
                        if (!actualHash.equals(expectedHash, ignoreCase = true)) {
                            runCatching { targetApk.delete() }
                            throw IllegalStateException(
                                "SHA-256 mismatch!\nExpected: $expectedHash\nActual: $actualHash",
                            )
                        }
                    }
                }
                targetApk
            }

            mainHandler.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                runCatching { dlg.dismiss() }
                outcome.onSuccess { apkFile ->
                    launchInstaller(activity, apkFile)
                }.onFailure { err ->
                    runCatching { targetApk.delete() }
                    if (!cancelled.get()) {
                        AlertDialog.Builder(activity)
                            .setTitle("Download Error")
                            .setMessage(err.message ?: "Could not download update.")
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }
            }
        }
    }

    private fun fetchExpectedSha256(shaUrl: String, assetName: String): String? {
        val conn = (URL(shaUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "p2pbeam-android")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) return null
            val content = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            for (line in content.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val parts = trimmed.split(Regex("\\s+"), limit = 2)
                if (parts.size == 2) {
                    val hash = parts[0].trim()
                    val file = parts[1].trim().removePrefix("*").substringAfterLast('/')
                    if (file.equals(assetName, ignoreCase = true) && hash.length == 64) {
                        return hash.lowercase(Locale.US)
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    private fun launchInstaller(activity: Activity, apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            AlertDialog.Builder(activity)
                .setTitle("Install Permission Required")
                .setMessage("Allow p2pbeam to install unknown apps in Settings, then try installing the update again.")
                .setPositiveButton("Open Settings") { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}"),
                    ).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    runCatching { activity.startActivity(intent) }
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        val apkUri = FileProvider.getUriForFile(
            activity,
            "${activity.packageName}.fileprovider",
            apkFile,
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            activity.startActivity(installIntent)
        }.onFailure { err ->
            AlertDialog.Builder(activity)
                .setTitle("Cannot Launch Installer")
                .setMessage(err.message ?: "Unable to open Android package installer.")
                .setPositiveButton("OK", null)
                .show()
        }
    }
}
