package dev.p2pbeam.app

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

object DebugLogManager {

    private const val PREFS_NAME = "p2pbeam_debug"
    private const val KEY_ENABLED = "debug_logging_enabled"
    private const val MAX_DEBUG_BYTES = 1024L * 1024L
    private const val MAX_CRASH_BYTES = 256L * 1024L

    private val lock = Any()
    private val beamRegex = Regex("""(?<![%A-Za-z0-9_])(BEAM1E?|B2)\.[A-Za-z0-9_+=/.-]{12,}""")
    private val bearerRegex = Regex("""(?i)\bBearer\s+[A-Za-z0-9._-]+""")
    private val jsonSecretRegex = Regex("""("(?:token|masterSecret|password|passphrase|secret|lanToken)"\s*:\s*")([^"]*)(")""")
    private val querySecretRegex = Regex("""(?i)([?&](?:token|password|secret|passphrase)=)([^&\s]+)""")

    @Volatile
    private var cachedEnabled: Boolean? = null

    @Volatile
    private var crashInstalled = false

    private fun logDir(context: Context): File =
        File(context.applicationContext.filesDir, ".p2pbeam").apply { mkdirs() }

    private fun debugFile(context: Context): File = File(logDir(context), "debug.log")
    private fun debugBackupFile(context: Context): File = File(logDir(context), "debug.log.1")
    private fun crashFile(context: Context): File = File(logDir(context), "crash.log")
    private fun bridgeFile(context: Context): File = File(logDir(context), "p2pbeam.log")
    private fun bridgeBackupFile(context: Context): File = File(logDir(context), "p2pbeam.log.1")

    fun isEnabled(context: Context): Boolean {
        cachedEnabled?.let { return it }
        val v = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)
        cachedEnabled = v
        return v
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        cachedEnabled = enabled
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        val stateWord = if (enabled) "ENABLED" else "DISABLED"
        writeRawLine(app, "debug", "Debug logging $stateWord")
    }

    fun hasCrashLog(context: Context): Boolean {
        val f = crashFile(context)
        return f.exists() && f.length() > 0L
    }

    fun installCrashHandler(context: Context) {
        if (crashInstalled) return
        synchronized(lock) {
            if (crashInstalled) return
            val app = context.applicationContext
            val prev = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { t, throwable ->
                try {
                    val sw = StringWriter()
                    throwable.printStackTrace(PrintWriter(sw))
                    val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                    val pkg = runCatching {
                        @Suppress("DEPRECATION")
                        val info = app.packageManager.getPackageInfo(app.packageName, 0)
                        "${info.versionName} (${info.versionCode})"
                    }.getOrDefault("unknown")
                    val entry = sanitize(
                        "=== CRASH $ts | app=$pkg | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) | ${Build.MANUFACTURER} ${Build.MODEL} | thread=${t.name} ===\n" +
                            sw.toString() + "\n",
                    )
                    synchronized(lock) {
                        val cf = crashFile(app)
                        if (cf.exists() && cf.length() > MAX_CRASH_BYTES) {
                            cf.delete()
                        }
                        cf.appendText(entry)
                    }
                } catch (_: Exception) {}
                prev?.uncaughtException(t, throwable)
            }
            crashInstalled = true
        }
    }

    fun sanitize(raw: String): String {
        if (raw.isEmpty()) return raw
        var out = beamRegex.replace(raw) { m -> "${m.groupValues[1]}.[REDACTED]" }
        out = bearerRegex.replace(out, "Bearer [REDACTED]")
        out = jsonSecretRegex.replace(out) { m -> "${m.groupValues[1]}[REDACTED]${m.groupValues[3]}" }
        out = querySecretRegex.replace(out) { m -> "${m.groupValues[1]}[REDACTED]" }
        return out
    }

    fun log(context: Context, tag: String, msg: String) {
        if (!isEnabled(context)) return
        writeRawLine(context.applicationContext, tag, msg)
    }

    fun logError(context: Context, tag: String, msg: String, err: Throwable? = null) {
        if (!isEnabled(context)) return
        val detail = if (err == null) {
            msg
        } else {
            val frames = err.stackTrace.take(5).joinToString(" <- ") { "${it.fileName}:${it.lineNumber}" }
            "$msg | ${err.javaClass.simpleName}: ${err.message} [$frames]"
        }
        writeRawLine(context.applicationContext, tag, detail)
    }

    private fun writeRawLine(appContext: Context, tag: String, msg: String) {
        try {
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            val line = "[$ts] [$tag] ${sanitize(msg)}\n"
            synchronized(lock) {
                val f = debugFile(appContext)
                if (f.exists() && f.length() > MAX_DEBUG_BYTES) {
                    val bak = debugBackupFile(appContext)
                    if (bak.exists()) bak.delete()
                    f.renameTo(bak)
                }
                f.appendText(line)
            }
        } catch (_: Exception) {}
    }

    fun getTotalLogBytes(context: Context): Long {
        val candidates = listOf(
            debugFile(context),
            debugBackupFile(context),
            crashFile(context),
            bridgeFile(context),
            bridgeBackupFile(context),
        )
        return candidates.sumOf { if (it.exists()) it.length() else 0L }
    }

    fun clearLogs(context: Context): Long {
        val freed: Long
        synchronized(lock) {
            freed = getTotalLogBytes(context)
            listOf(
                debugFile(context),
                debugBackupFile(context),
                crashFile(context),
                bridgeFile(context),
                bridgeBackupFile(context),
            ).forEach { runCatching { if (it.exists()) it.delete() } }
            context.applicationContext.cacheDir
                ?.listFiles { _, name -> name.startsWith("p2pbeam-debug-") && name.endsWith(".log") }
                ?.forEach { runCatching { it.delete() } }
        }
        return freed
    }

    private fun readTail(file: File, maxLines: Int): String {
        if (!file.exists() || file.length() == 0L) return ""
        return runCatching {
            file.readLines().takeLast(maxLines).joinToString("\n")
        }.getOrDefault("")
    }

    fun buildDebugReport(
        context: Context,
        nodeLogsJson: JSONObject?,
        extraSummary: String = "",
    ): String {
        val app = context.applicationContext
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())
        val pkgStr = runCatching {
            @Suppress("DEPRECATION")
            val info = app.packageManager.getPackageInfo(app.packageName, 0)
            "${info.versionName} (vc ${info.versionCode})"
        }.getOrDefault("unknown")
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()

        val sb = StringBuilder()
        sb.appendLine("================ p2pbeam Debug Report ================")
        sb.appendLine("Generated : $now")
        sb.appendLine("App       : $pkgStr")
        sb.appendLine("Device    : ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / SDK ${Build.VERSION.SDK_INT}, $abi)")
        sb.appendLine("Debug Mode: ${if (isEnabled(app)) "ON" else "OFF"}")
        if (extraSummary.isNotBlank()) {
            sb.appendLine(sanitize(extraSummary.trim()))
        }
        sb.appendLine("======================================================")
        sb.appendLine()

        val crashTail = readTail(crashFile(app), 200)
        if (crashTail.isNotBlank()) {
            sb.appendLine("=== LAST CRASH LOG ===")
            sb.appendLine(sanitize(crashTail))
            sb.appendLine()
        }

        val nodeRuntimeErr = runCatching {
            val f = File(logDir(app), "android-runtime-error.txt")
            if (f.exists() && f.length() > 0L) f.readText(Charsets.UTF_8).takeLast(4096).trim() else ""
        }.getOrDefault("")
        if (nodeRuntimeErr.isNotBlank()) {
            sb.appendLine("=== NODE RUNTIME ERROR ===")
            sb.appendLine(sanitize(nodeRuntimeErr))
            sb.appendLine()
        }

        val dbgTail = readTail(debugFile(app), 400)
        sb.appendLine("=== ANDROID DEBUG LOG ===")
        if (dbgTail.isNotBlank()) {
            sb.appendLine(sanitize(dbgTail))
        } else {
            sb.appendLine(
                if (isEnabled(app)) {
                    "(No Android debug entries recorded yet.)"
                } else {
                    "(Debug Mode is currently OFF — turn ON in Settings -> Debug Logging to record detailed events.)"
                },
            )
        }
        sb.appendLine()

        if (nodeLogsJson != null) {
            sb.appendLine("=== NODE / P2PGATE LIVE LOGS (/api/logs) ===")
            val logsArr = nodeLogsJson.optJSONArray("logs")
            if (logsArr != null && logsArr.length() > 0) {
                for (i in 0 until logsArr.length()) {
                    sb.appendLine(sanitize(logsArr.optString(i, "")))
                }
            } else {
                sb.appendLine("(Empty)")
            }
            val persistedArr = nodeLogsJson.optJSONArray("persisted")
            if (persistedArr != null && persistedArr.length() > 0) {
                sb.appendLine()
                sb.appendLine("=== NODE PERSISTED LOGS ===")
                for (i in 0 until persistedArr.length()) {
                    sb.appendLine(sanitize(persistedArr.optString(i, "")))
                }
            }
            sb.appendLine()
        }

        val bridgeTail = readTail(bridgeFile(app), 250)
        sb.appendLine("=== CLIENT BRIDGE & TRANSFER LOG (p2pbeam.log) ===")
        sb.appendLine(if (bridgeTail.isNotBlank()) sanitize(bridgeTail) else "(Empty)")
        return sb.toString()
    }

    fun shareDebugReport(
        activity: Activity,
        reportText: String,
        onBeforeExternalLaunch: () -> Unit = {},
    ) {
        try {
            activity.cacheDir
                ?.listFiles { _, name -> name.startsWith("p2pbeam-debug-") && name.endsWith(".log") }
                ?.forEach { runCatching { it.delete() } }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val outFile = File(activity.cacheDir, "p2pbeam-debug-$stamp.log")
            outFile.writeText(reportText, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", outFile)
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "p2pbeam Debug Log ($stamp)")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            onBeforeExternalLaunch()
            activity.startActivity(Intent.createChooser(sendIntent, "Share Debug Log"))
        } catch (e: Exception) {
            Toast.makeText(activity, "Share failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    fun exportDebugReportToDownloads(activity: Activity, reportText: String): Result<String> {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val name = "p2pbeam-debug-$stamp.log"
        var target: DownloadTarget? = null
        return try {
            target = LocalStorageManager.openDownloadTarget(activity, name, isApk = false)
            target.outputStream.use { it.write(reportText.toByteArray(Charsets.UTF_8)) }
            target.directFile?.let { LocalStorageManager.notifyMediaScan(activity, it) }
            Result.success(target.savedLabel)
        } catch (e: Exception) {
            target?.cleanupOnError()
            Result.failure(e)
        }
    }

    fun showDebugLogViewerDialog(
        activity: Activity,
        reportText: String,
        onBeforeExternalLaunch: () -> Unit = {},
    ) {
        val d = { v: Int -> FileViewUi.dp(activity, v) }
        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#090D16"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(14), d(10), d(14), d(8))
        }
        topBar.addView(
            FileViewUi.pillButton(
                context = activity,
                text = "←",
                bgHex = "#162036",
                textColorHex = "#E2E8F0",
                textSizeSp = 18f,
                padHDp = 10,
                padVDp = 5,
                radiusDp = 12,
                bold = true,
                minWidthDp = 40,
                minHeightDp = 40,
            ) { dialog.dismiss() },
        )
        topBar.addView(TextView(activity).apply {
            text = "Debug Logs"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = d(10)
                marginEnd = d(6)
            }
        })
        topBar.addView(
            FileViewUi.pillButton(
                context = activity,
                text = "📋",
                bgHex = "#1E293B",
                textColorHex = "#E2E8F0",
                textSizeSp = 13f,
                padHDp = 10,
                padVDp = 7,
                radiusDp = 10,
                bold = true,
            ) {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("p2pbeam debug log", reportText))
                Toast.makeText(activity, "Debug log copied", Toast.LENGTH_SHORT).show()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = d(5) }
            },
        )
        topBar.addView(
            FileViewUi.pillButton(
                context = activity,
                text = "💾 Save",
                bgHex = "#166534",
                textColorHex = "#FFFFFF",
                textSizeSp = 12f,
                padHDp = 10,
                padVDp = 7,
                radiusDp = 10,
                bold = true,
            ) {
                thread {
                    val res = exportDebugReportToDownloads(activity, reportText)
                    activity.runOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        res.onSuccess { label ->
                            Toast.makeText(activity, "Saved: $label", Toast.LENGTH_LONG).show()
                        }.onFailure { err ->
                            Toast.makeText(activity, "Save failed: ${err.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = d(5) }
            },
        )
        topBar.addView(
            FileViewUi.pillButton(
                context = activity,
                text = "📤 Share",
                bgHex = "#2563EB",
                textColorHex = "#FFFFFF",
                textSizeSp = 12f,
                padHDp = 10,
                padVDp = 7,
                radiusDp = 10,
                bold = true,
            ) {
                shareDebugReport(activity, reportText, onBeforeExternalLaunch)
            },
        )
        root.addView(topBar)

        val logTv = TextView(activity).apply {
            text = reportText
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextIsSelectable(true)
            setPadding(d(14), d(8), d(14), d(18))
        }
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            addView(logTv)
        }
        root.addView(scroll)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            insets
        }
        dialog.setContentView(root)
        FileViewUi.configureDarkFullscreenDialog(dialog, Color.parseColor("#090D16"))
        dialog.show()
        FileViewUi.finalizeDarkFullscreenDialog(dialog)
        ViewCompat.requestApplyInsets(root)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }
}
