package dev.p2pbeam.app

import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.text.TextUtils
import android.util.TypedValue
import android.util.Xml
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import kotlin.math.max
import kotlin.math.min

enum class PreviewKind {
    IMAGE,
    TEXT,
    PDF,
    OFFICE,
    MEDIA,
    UNSUPPORTED,
}

sealed class PreviewSource {
    abstract val displayName: String
    abstract val fileSize: Long
    abstract val mimeType: String

    data class Remote(
        override val displayName: String,
        override val fileSize: Long,
        override val mimeType: String,
        val relPath: String,
        val downloadUrl: String,
        val streamUrl: String,
        val headers: Map<String, String> = emptyMap(),
        val mtimeMs: Long = 0L,
    ) : PreviewSource()

    data class Local(
        val entry: LocalEntry,
    ) : PreviewSource() {
        override val displayName: String get() = entry.name
        override val fileSize: Long get() = entry.size
        override val mimeType: String get() = entry.mimeType
    }
}

data class PreviewCallbacks(
    val onSaveRemoteToDevice: ((onFinished: (File?) -> Unit) -> Unit)? = null,
    val onCopyLink: (() -> Unit)? = null,
)

object FilePreviewUi {

    private const val MAX_CACHE_BYTES = 80L * 1024L * 1024L
    private const val MAX_TEXT_PREVIEW_BYTES = 512 * 1024
    private const val MAX_OFFICE_CHARS = 200_000
    private const val MAX_EXCEL_ROWS_PER_SHEET = 500

    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")
    private val OFFICE_EXTS = setOf("docx", "pptx", "xlsx")
    private val MEDIA_EXTS = setOf(
        "mp4", "mkv", "webm", "mov", "m4v", "3gp", "avi",
        "mp3", "m4a", "aac", "wav", "ogg", "flac", "opus",
    )
    private val TEXT_EXTS = setOf(
        "txt", "md", "markdown", "log", "json", "jsonl", "ndjson", "csv", "tsv",
        "xml", "html", "htm", "css", "js", "mjs", "cjs", "ts", "tsx", "jsx",
        "kt", "kts", "java", "py", "sh", "bash", "zsh", "ps1", "bat", "cmd",
        "yaml", "yml", "toml", "ini", "cfg", "conf", "env", "properties",
        "gradle", "sql", "c", "h", "cpp", "hpp", "rs", "go", "rb", "php",
        "swift", "dart", "svg", "gitignore", "dockerfile", "makefile",
    )
    private val TEXT_FILENAMES = setOf(
        "readme", "license", "licence", "makefile", "dockerfile", "procfile",
        ".gitignore", ".gitattributes", ".editorconfig", ".env", ".npmrc",
    )

    fun detectKind(name: String, mimeType: String): PreviewKind {
        val ext = extensionOf(name)
        val mime = mimeType.lowercase(Locale.ROOT).substringBefore(';').trim()
        val baseLower = name.lowercase(Locale.ROOT)
        if (ext == "svg" || mime == "image/svg+xml") return PreviewKind.TEXT
        if (mime == "application/pdf" || ext == "pdf") return PreviewKind.PDF
        if (ext in OFFICE_EXTS || mime.startsWith("application/vnd.openxmlformats-officedocument.")) {
            return if (ext in OFFICE_EXTS) PreviewKind.OFFICE else PreviewKind.UNSUPPORTED
        }
        if (mime.startsWith("image/") || ext in IMAGE_EXTS) return PreviewKind.IMAGE
        if (mime.startsWith("video/") || mime.startsWith("audio/") || ext in MEDIA_EXTS) {
            return PreviewKind.MEDIA
        }
        if (
            mime.startsWith("text/") ||
            mime in setOf(
                "application/json", "application/xml", "application/javascript",
                "application/x-javascript", "application/yaml", "application/x-yaml",
                "application/toml",
            ) ||
            ext in TEXT_EXTS ||
            baseLower in TEXT_FILENAMES
        ) {
            return PreviewKind.TEXT
        }
        return PreviewKind.UNSUPPORTED
    }

    fun isPreviewable(name: String, mimeType: String): Boolean {
        return detectKind(name, mimeType) != PreviewKind.UNSUPPORTED
    }

    fun previewCacheDir(context: Context): File {
        return File(context.cacheDir, "preview-cache").apply { mkdirs() }
    }

    fun getCacheSizeBytes(context: Context): Long {
        val dir = previewCacheDir(context)
        return dir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L
    }

    fun clearCache(context: Context): Long {
        val dir = previewCacheDir(context)
        var freed = 0L
        dir.listFiles()?.forEach { f ->
            if (f.isFile) {
                freed += f.length()
                f.delete()
            }
        }
        return freed
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "-"
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }

    fun openPreview(
        context: Context,
        source: PreviewSource,
        callbacks: PreviewCallbacks = PreviewCallbacks(),
    ) {
        val kind = detectKind(source.displayName, source.mimeType)
        val mainHandler = Handler(Looper.getMainLooper())
        val executor = Executors.newSingleThreadExecutor()
        val cancelled = AtomicBoolean(false)

        var activePdfRenderer: PdfRenderer? = null
        var activePdfFd: ParcelFileDescriptor? = null
        var activePdfPage: PdfRenderer.Page? = null
        val pdfLock = Any()
        var videoViewRef: VideoView? = null
        var resolvedCachedFile: File? = null

        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#090D16"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        // === TOP TOOLBAR ===
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(dp(context, 10), dp(context, 10), dp(context, 10), dp(context, 10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        val btnClose = pillActionView(context, "✕", "#1E293B", "#E2E8F0").apply {
            setOnClickListener { dialog.dismiss() }
        }
        topBar.addView(btnClose)

        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 10), 0, dp(context, 8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleTv = TextView(context).apply {
            text = source.displayName
            setTextColor(Color.parseColor("#F1F5F9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        val kindLabel = when (kind) {
            PreviewKind.IMAGE -> "Image"
            PreviewKind.TEXT -> "Text"
            PreviewKind.PDF -> "PDF"
            PreviewKind.OFFICE -> extensionOf(source.displayName).uppercase(Locale.ROOT)
            PreviewKind.MEDIA -> if (isAudioOnly(source.displayName, source.mimeType)) "Audio" else "Video"
            PreviewKind.UNSUPPORTED -> "File"
        }
        val subtitleTv = TextView(context).apply {
            text = "${formatBytes(source.fileSize)} • $kindLabel"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(titleTv)
        titleCol.addView(subtitleTv)
        topBar.addView(titleCol)

        if (source is PreviewSource.Remote && callbacks.onSaveRemoteToDevice != null) {
            val btnSave = FileViewUi.iconPillButton(
                context = context,
                iconResId = R.drawable.ic_download_tray,
                text = "Save",
                bgHex = "#16A34A",
                textColorHex = "#FFFFFF",
                textSizeSp = 12f,
                padHDp = 10,
                padVDp = 6,
                radiusDp = 9,
                iconSizeDp = 14,
                bold = true,
            ) {
                callbacks.onSaveRemoteToDevice.invoke { saved ->
                    mainHandler.post {
                        if (saved != null) {
                            Toast.makeText(context, "Saved: ${saved.name}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            topBar.addView(btnSave, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(context, 6) })
        }

        val btnOpenExt = pillActionView(context, "↗ Open", "#1E293B", "#38BDF8").apply {
            setOnClickListener {
                openWithExternalApp(
                    context = context,
                    source = source,
                    cachedFile = resolvedCachedFile,
                    kind = kind,
                    executor = executor,
                    mainHandler = mainHandler,
                    cancelled = cancelled,
                )
            }
        }
        topBar.addView(btnOpenExt)
        root.addView(topBar)

        root.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })

        // === BODY STAGE ===
        val stage = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(stage)

        // Loading overlay
        val loadingBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(context, 24), dp(context, 24), dp(context, 24), dp(context, 24))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val spinner = ProgressBar(context).apply {
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
        }
        val loadingTv = TextView(context).apply {
            text = "Loading preview..."
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(0, dp(context, 12), 0, 0)
        }
        loadingBox.addView(spinner)
        loadingBox.addView(loadingTv)
        stage.addView(loadingBox)

        fun showMessageState(icon: String, heading: String, detail: String, showOpenButton: Boolean = true) {
            mainHandler.post {
                if (cancelled.get()) return@post
                stage.removeAllViews()
                val box = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(dp(context, 28), dp(context, 28), dp(context, 28), dp(context, 28))
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                }
                box.addView(TextView(context).apply {
                    text = icon
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 44f)
                    gravity = Gravity.CENTER
                })
                box.addView(TextView(context).apply {
                    text = heading
                    setTextColor(Color.parseColor("#F1F5F9"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    setTypeface(typeface, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setPadding(0, dp(context, 12), 0, dp(context, 6))
                })
                box.addView(TextView(context).apply {
                    text = detail
                    setTextColor(Color.parseColor("#94A3B8"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    gravity = Gravity.CENTER
                    setPadding(0, 0, 0, dp(context, 18))
                })
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                }
                if (showOpenButton) {
                    row.addView(pillActionView(context, "↗ Open with External App", "#2563EB", "#FFFFFF").apply {
                        setOnClickListener {
                            openWithExternalApp(
                                context = context,
                                source = source,
                                cachedFile = resolvedCachedFile,
                                kind = kind,
                                executor = executor,
                                mainHandler = mainHandler,
                                cancelled = cancelled,
                            )
                        }
                    })
                }
                if (source is PreviewSource.Remote && callbacks.onCopyLink != null) {
                    row.addView(pillActionView(context, "📋 Copy Link", "#1E293B", "#E2E8F0").apply {
                        setOnClickListener { callbacks.onCopyLink.invoke() }
                    }, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { leftMargin = dp(context, 8) })
                }
                box.addView(row)
                stage.addView(box)
            }
        }

        dialog.setOnDismissListener {
            cancelled.set(true)
            (context as? Activity)?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            try {
                videoViewRef?.stopPlayback()
            } catch (_: Exception) {
            }
            executor.submit {
                synchronized(pdfLock) {
                    try { activePdfPage?.close() } catch (_: Exception) {}
                    activePdfPage = null
                    try { activePdfRenderer?.close() } catch (_: Exception) {}
                    activePdfRenderer = null
                    try { activePdfFd?.close() } catch (_: Exception) {}
                    activePdfFd = null
                }
            }
            executor.shutdown()
        }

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

        when (kind) {
            PreviewKind.UNSUPPORTED -> {
                showMessageState(
                    icon = "📦",
                    heading = source.displayName,
                    detail = "${formatBytes(source.fileSize)} • In-app preview is not supported for this file type.\nSave to device or open with an installed app.",
                )
            }

            PreviewKind.MEDIA -> {
                setupMediaPreview(
                    context = context,
                    source = source,
                    stage = stage,
                    loadingTv = loadingTv,
                    showError = { msg -> showMessageState("🎬", "Playback Error", msg) },
                    onVideoViewCreated = { vv -> videoViewRef = vv },
                )
            }

            PreviewKind.TEXT -> {
                executor.execute {
                    try {
                        mainHandler.post { loadingTv.text = "Reading text stream..." }
                        val result = loadTextPreview(context, source, cancelled)
                        if (cancelled.get()) return@execute
                        if (result.isBinary) {
                            showMessageState(
                                icon = "📄",
                                heading = "Binary Content Detected",
                                detail = "This file contains binary data and cannot be displayed cleanly as UTF-8 text.",
                            )
                            return@execute
                        }
                        mainHandler.post {
                            if (cancelled.get()) return@post
                            showTextView(
                                context = context,
                                stage = stage,
                                bannerText = if (result.truncated) {
                                    "Showing first ${formatBytes(result.bytesRead.toLong())} of ${formatBytes(source.fileSize)}"
                                } else {
                                    null
                                },
                                bodyText = result.text,
                                monospace = true,
                            )
                        }
                    } catch (e: Exception) {
                        if (!cancelled.get()) {
                            showMessageState("⚠️", "Cannot Load Text", e.message ?: "Unknown error")
                        }
                    }
                }
            }

            PreviewKind.IMAGE -> {
                executor.execute {
                    try {
                        val file = resolveFileForPreview(context, source, cancelled) { msg ->
                            mainHandler.post { loadingTv.text = msg }
                        }
                        if (cancelled.get()) return@execute
                        resolvedCachedFile = file
                        mainHandler.post { loadingTv.text = "Decoding image..." }
                        val bitmap = decodeSampledBitmap(file, 2048, 2048)
                            ?: throw IllegalStateException("Unsupported or corrupt image data")
                        if (cancelled.get()) return@execute
                        mainHandler.post {
                            if (cancelled.get()) return@post
                            stage.removeAllViews()
                            val zoomView = ZoomImageView(context).apply {
                                layoutParams = FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                )
                                setImageBitmap(bitmap)
                            }
                            stage.addView(zoomView)
                            val hint = TextView(context).apply {
                                text = "Pinch or double-tap to zoom"
                                setTextColor(Color.parseColor("#CBD5E1"))
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                                setPadding(dp(context, 10), dp(context, 4), dp(context, 10), dp(context, 4))
                                background = GradientDrawable().apply {
                                    setColor(Color.parseColor("#88090D16"))
                                    cornerRadius = dp(context, 999).toFloat()
                                }
                                layoutParams = FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
                                ).apply { bottomMargin = dp(context, 14) }
                            }
                            stage.addView(hint)
                        }
                    } catch (e: Exception) {
                        if (!cancelled.get()) {
                            showMessageState("🖼️", "Cannot Preview Image", e.message ?: "Decode failed")
                        }
                    }
                }
            }

            PreviewKind.OFFICE -> {
                executor.execute {
                    try {
                        val file = resolveFileForPreview(context, source, cancelled) { msg ->
                            mainHandler.post { loadingTv.text = msg }
                        }
                        if (cancelled.get()) return@execute
                        resolvedCachedFile = file
                        mainHandler.post { loadingTv.text = "Extracting document text..." }
                        val ext = extensionOf(source.displayName)
                        val extracted = extractOfficeText(file, ext)
                        if (cancelled.get()) return@execute
                        val banner = when (ext) {
                            "docx" -> "Word Quick Text Preview • Use ↗ Open for full layout & images"
                            "pptx" -> "PowerPoint Slide Text Preview • Use ↗ Open for slide deck view"
                            "xlsx" -> "Excel Quick Table Preview • Use ↗ Open for full workbook"
                            else -> "Document Quick Text Preview"
                        }
                        mainHandler.post {
                            if (cancelled.get()) return@post
                            showTextView(
                                context = context,
                                stage = stage,
                                bannerText = banner,
                                bodyText = extracted.ifBlank { "(No readable text nodes found inside .$ext archive)" },
                                monospace = (ext == "xlsx"),
                            )
                        }
                    } catch (e: Exception) {
                        if (!cancelled.get()) {
                            showMessageState(
                                "📄",
                                "Cannot Extract .${extensionOf(source.displayName)}",
                                "${e.message ?: "Unsupported archive layout"}\nTap ↗ Open to view with an Office app.",
                            )
                        }
                    }
                }
            }

            PreviewKind.PDF -> {
                executor.execute {
                    try {
                        val file = resolveFileForPreview(context, source, cancelled) { msg ->
                            mainHandler.post { loadingTv.text = msg }
                        }
                        if (cancelled.get()) return@execute
                        resolvedCachedFile = file
                        mainHandler.post { loadingTv.text = "Opening PDF..." }
                        val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                        val renderer = try {
                            PdfRenderer(fd)
                        } catch (sec: SecurityException) {
                            fd.close()
                            showMessageState(
                                "🔒",
                                "Password-Protected PDF",
                                "This PDF requires a password. Tap ↗ Open to view it in an external PDF reader.",
                            )
                            return@execute
                        } catch (t: Throwable) {
                            fd.close()
                            throw t
                        }

                        val pageCount = renderer.pageCount
                        if (pageCount <= 0) {
                            renderer.close()
                            fd.close()
                            showMessageState("📕", "Empty PDF", "This PDF has 0 pages.")
                            return@execute
                        }

                        synchronized(pdfLock) {
                            activePdfFd = fd
                            activePdfRenderer = renderer
                        }

                        mainHandler.post {
                            if (cancelled.get()) return@post
                            stage.removeAllViews()

                            val pdfRoot = LinearLayout(context).apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams = FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                )
                            }

                            val zoomView = ZoomImageView(context).apply {
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    0,
                                    1f,
                                )
                            }
                            pdfRoot.addView(zoomView)

                            val pagerBar = LinearLayout(context).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                setBackgroundColor(Color.parseColor("#0F172A"))
                                setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 10))
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                )
                            }
                            val btnPrev = pillActionView(context, "◀ Prev", "#1E293B", "#E2E8F0")
                            val pageLabel = TextView(context).apply {
                                text = "Page 1 / $pageCount"
                                setTextColor(Color.parseColor("#F1F5F9"))
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                                setTypeface(typeface, Typeface.BOLD)
                                gravity = Gravity.CENTER
                                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            }
                            val btnNext = pillActionView(context, "Next ▶", "#1E293B", "#E2E8F0")
                            pagerBar.addView(btnPrev)
                            pagerBar.addView(pageLabel)
                            pagerBar.addView(btnNext)
                            pdfRoot.addView(pagerBar)
                            stage.addView(pdfRoot)

                            var currentIdx = 0

                            fun updateButtons() {
                                btnPrev.isEnabled = currentIdx > 0
                                btnPrev.alpha = if (currentIdx > 0) 1f else 0.4f
                                btnNext.isEnabled = currentIdx < pageCount - 1
                                btnNext.alpha = if (currentIdx < pageCount - 1) 1f else 0.4f
                                pageLabel.text = "Page ${currentIdx + 1} / $pageCount"
                            }

                            fun renderPage(index: Int) {
                                currentIdx = index.coerceIn(0, pageCount - 1)
                                updateButtons()
                                executor.execute {
                                    if (cancelled.get()) return@execute
                                    val renderedBmp = synchronized(pdfLock) {
                                        val r = activePdfRenderer ?: return@synchronized null
                                        try { activePdfPage?.close() } catch (_: Exception) {}
                                        activePdfPage = null
                                        val page = r.openPage(currentIdx)
                                        activePdfPage = page
                                        val displayW = context.resources.displayMetrics.widthPixels.coerceAtLeast(1080)
                                        val targetW = min(2048, max(displayW, 1200))
                                        val aspect = page.height.toFloat() / max(1, page.width).toFloat()
                                        val targetH = min(3200, max(1, (targetW * aspect).toInt()))
                                        val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                                        Canvas(bmp).drawColor(Color.WHITE)
                                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                        page.close()
                                        activePdfPage = null
                                        bmp
                                    } ?: return@execute

                                    mainHandler.post {
                                        if (!cancelled.get()) {
                                            zoomView.setImageBitmap(renderedBmp)
                                        }
                                    }
                                }
                            }

                            btnPrev.setOnClickListener { if (currentIdx > 0) renderPage(currentIdx - 1) }
                            btnNext.setOnClickListener { if (currentIdx < pageCount - 1) renderPage(currentIdx + 1) }
                            renderPage(0)
                        }
                    } catch (e: Exception) {
                        if (!cancelled.get()) {
                            showMessageState("📕", "Cannot Preview PDF", e.message ?: "Failed to open PDF")
                        }
                    }
                }
            }
        }
    }

    private fun setupMediaPreview(
        context: Context,
        source: PreviewSource,
        stage: FrameLayout,
        loadingTv: TextView,
        showError: (String) -> Unit,
        onVideoViewCreated: (VideoView) -> Unit,
    ) {
        AudioPlayerManager.pause(context)
        val audioOnly = isAudioOnly(source.displayName, source.mimeType)
        loadingTv.text = if (audioOnly) "Buffering audio..." else "Buffering video stream..."

        stage.removeAllViews()
        val container = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val videoView = VideoView(context).apply {
            keepScreenOn = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
        }
        onVideoViewCreated(videoView)
        container.addView(videoView)

        if (audioOnly) {
            val audioBadge = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(context, 24), dp(context, 24), dp(context, 24), dp(context, 64))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            }
            audioBadge.addView(TextView(context).apply {
                text = "🎵"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 56f)
                gravity = Gravity.CENTER
            })
            audioBadge.addView(TextView(context).apply {
                text = source.displayName
                setTextColor(Color.parseColor("#F1F5F9"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(0, dp(context, 12), 0, dp(context, 4))
            })
            audioBadge.addView(TextView(context).apply {
                text = "Tap screen to show playback controls"
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.CENTER
            })
            container.addView(audioBadge)
        }

        val progress = ProgressBar(context).apply {
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }
        if (!audioOnly) {
            container.addView(progress)
        }

        val mediaController = MediaController(context)
        mediaController.setAnchorView(container)
        videoView.setMediaController(mediaController)

        var preparedMp: MediaPlayer? = null
        var videoSpeed = 1.0f

        if (!audioOnly) {
            val videoBar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(context, 8), dp(context, 8), dp(context, 8), dp(context, 8))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END,
                )
            }
            fun vChip(label: String, onClick: (TextView) -> Unit): TextView {
                val tv = pillActionView(context, label, "#B31E293B", "#F8FAFC").apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { leftMargin = dp(context, 6) }
                }
                tv.setOnClickListener { onClick(tv) }
                return tv
            }
            videoBar.addView(vChip("-10s") {
                try { videoView.seekTo((videoView.currentPosition - 10_000).coerceAtLeast(0)) } catch (_: Exception) {}
            })
            videoBar.addView(vChip("+10s") {
                try {
                    val dur = videoView.duration
                    val nextPos = videoView.currentPosition + 10_000
                    videoView.seekTo(if (dur > 0) nextPos.coerceAtMost(dur) else nextPos)
                } catch (_: Exception) {}
            })
            val speedSteps = listOf(1.0f, 1.25f, 1.5f, 2.0f, 0.75f)
            videoBar.addView(vChip("1x") { tv ->
                val idx = speedSteps.indexOfFirst { kotlin.math.abs(it - videoSpeed) < 0.05f }
                videoSpeed = speedSteps[(idx + 1) % speedSteps.size]
                tv.text = if (kotlin.math.abs(videoSpeed - videoSpeed.toInt()) < 0.05f) {
                    "${videoSpeed.toInt()}x"
                } else {
                    String.format(Locale.US, "%.2gx", videoSpeed)
                }
                try {
                    val mp = preparedMp
                    if (mp != null) mp.playbackParams = mp.playbackParams.setSpeed(videoSpeed)
                } catch (_: Exception) {}
            })
            val act = context as? Activity
            if (act != null) {
                var isLandscape = act.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                val initLabel = if (isLandscape) "⛶ Portrait" else "⛶ Landscape"
                videoBar.addView(vChip(initLabel) { tv ->
                    isLandscape = !isLandscape
                    act.requestedOrientation = if (isLandscape) {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    } else {
                        ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    }
                    tv.text = if (isLandscape) "⛶ Portrait" else "⛶ Landscape"
                })
            }
            container.addView(videoBar)
        }

        videoView.setOnPreparedListener { mp ->
            preparedMp = mp
            progress.visibility = View.GONE
            videoView.start()
            if (kotlin.math.abs(videoSpeed - 1.0f) > 0.05f) {
                try { mp.playbackParams = mp.playbackParams.setSpeed(videoSpeed) } catch (_: Exception) {}
            }
            try {
                mediaController.show(2500)
            } catch (_: Exception) {
            }
        }
        var triedFallback = false
        videoView.setOnErrorListener { _, what, extra ->
            if (!triedFallback && source is PreviewSource.Remote && source.downloadUrl != source.streamUrl) {
                triedFallback = true
                loadingTv.text = "Retrying stream..."
                val fbUri = Uri.parse(source.downloadUrl)
                if (source.headers.isEmpty()) videoView.setVideoURI(fbUri) else videoView.setVideoURI(fbUri, source.headers)
                return@setOnErrorListener true
            }
            progress.visibility = View.GONE
            showError("Android MediaPlayer cannot play this codec (code $what/$extra).\nTap ↗ Open to stream or play in VLC / MX Player.")
            true
        }

        stage.addView(container)

        try {
            when (source) {
                is PreviewSource.Local -> {
                    val uri = LocalStorageManager.getSharableUri(context, source.entry)
                        ?: throw IllegalStateException("Cannot resolve local media URI")
                    videoView.setVideoURI(uri)
                }
                is PreviewSource.Remote -> {
                    val uri = Uri.parse(source.streamUrl)
                    if (source.headers.isEmpty()) {
                        videoView.setVideoURI(uri)
                    } else {
                        videoView.setVideoURI(uri, source.headers)
                    }
                }
            }
        } catch (e: Exception) {
            showError(e.message ?: "Unable to initialize player")
        }
    }

    private fun showTextView(
        context: Context,
        stage: FrameLayout,
        bannerText: String?,
        bodyText: String,
        monospace: Boolean,
    ) {
        stage.removeAllViews()
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        if (!bannerText.isNullOrBlank()) {
            col.addView(TextView(context).apply {
                text = bannerText
                setTextColor(Color.parseColor("#FDE68A"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setBackgroundColor(Color.parseColor("#1E1B18"))
                setPadding(dp(context, 14), dp(context, 8), dp(context, 14), dp(context, 8))
            })
        }
        val scroll = ScrollView(context).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val tv = TextView(context).apply {
            text = bodyText
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (monospace) 12.5f else 14f)
            typeface = if (monospace) Typeface.MONOSPACE else Typeface.SANS_SERIF
            setLineSpacing(dp(context, 3).toFloat(), 1.1f)
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 24))
            setTextIsSelectable(true)
        }
        scroll.addView(tv)
        col.addView(scroll)
        stage.addView(col)
    }

    private data class TextPreviewResult(
        val text: String,
        val bytesRead: Int,
        val truncated: Boolean,
        val isBinary: Boolean,
    )

    private fun loadTextPreview(
        context: Context,
        source: PreviewSource,
        cancelled: AtomicBoolean,
    ): TextPreviewResult {
        val out = ByteArrayOutputStream()
        var reachedLimit = false

        fun readLimited(stream: InputStream) {
            val buf = ByteArray(16 * 1024)
            while (!cancelled.get()) {
                val remaining = MAX_TEXT_PREVIEW_BYTES - out.size()
                if (remaining <= 0) {
                    // Check if 1 more byte exists to report truncation accurately
                    if (stream.read() != -1) {
                        reachedLimit = true
                    }
                    break
                }
                val n = stream.read(buf, 0, min(buf.size, remaining))
                if (n < 0) break
                out.write(buf, 0, n)
            }
        }

        when (source) {
            is PreviewSource.Local -> {
                val direct = source.entry.filePath?.let { File(it) }?.takeIf { it.isFile && it.canRead() }
                if (direct != null) {
                    FileInputStream(direct).use { readLimited(it) }
                } else {
                    val uri = LocalStorageManager.getSharableUri(context, source.entry)
                        ?: throw IllegalStateException("Cannot resolve local file URI")
                    context.contentResolver.openInputStream(uri)?.use { readLimited(it) }
                        ?: throw IllegalStateException("Cannot open local file stream")
                }
            }

            is PreviewSource.Remote -> {
                val conn = (URL(source.downloadUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    source.headers.forEach { (k, v) -> setRequestProperty(k, v) }
                }
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        throw IllegalStateException("HTTP $code while reading file")
                    }
                    conn.inputStream.use { readLimited(it) }
                } finally {
                    conn.disconnect()
                }
            }
        }

        val bytes = out.toByteArray()
        val hasUtf16Bom = bytes.size >= 2 &&
            ((bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) ||
                (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()))
        if (!hasUtf16Bom) {
            val sampleLen = min(bytes.size, 4096)
            for (i in 0 until sampleLen) {
                if (bytes[i] == 0.toByte()) {
                    return TextPreviewResult("", bytes.size, reachedLimit, isBinary = true)
                }
            }
        }

        val charset = when {
            bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> Charsets.UTF_16LE
            bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> Charsets.UTF_16BE
            else -> Charsets.UTF_8
        }
        val decoded = String(bytes, charset)
        return TextPreviewResult(
            text = decoded,
            bytesRead = bytes.size,
            truncated = reachedLimit || source.fileSize > bytes.size,
            isBinary = false,
        )
    }

    private fun resolveFileForPreview(
        context: Context,
        source: PreviewSource,
        cancelled: AtomicBoolean,
        onStatus: (String) -> Unit,
    ): File {
        return when (source) {
            is PreviewSource.Local -> {
                val direct = source.entry.filePath?.let { File(it) }?.takeIf { it.isFile && it.canRead() }
                if (direct != null) return direct
                // Copy SAF/MediaStore uri to cache so PdfRenderer / ZipInputStream / Exif work reliably
                val cacheDir = previewCacheDir(context)
                val ext = extensionOf(source.entry.name)
                val key = sha256Hex("${source.entry.name}|${source.entry.size}|${source.entry.mtimeMs}|${source.entry.contentUri}")
                val target = File(cacheDir, if (ext.isNotEmpty()) "$key.$ext" else key)
                if (target.isFile && target.length() > 0L) {
                    target.setLastModified(System.currentTimeMillis())
                    return target
                }
                val tmp = File(cacheDir, "${target.name}.tmp")
                val uri = LocalStorageManager.getSharableUri(context, source.entry)
                    ?: throw IllegalStateException("Cannot resolve local file URI")
                onStatus("Preparing local file...")
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tmp).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (!cancelled.get()) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                        }
                    }
                } ?: throw IllegalStateException("Cannot open local file URI")
                if (cancelled.get()) {
                    tmp.delete()
                    throw InterruptedException("Cancelled")
                }
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) tmp.copyTo(target, overwrite = true).also { tmp.delete() }
                target.setLastModified(System.currentTimeMillis())
                evictCacheIfNeeded(cacheDir, keepFile = target)
                target
            }

            is PreviewSource.Remote -> {
                val cacheDir = previewCacheDir(context)
                val ext = extensionOf(source.displayName)
                val key = sha256Hex("${source.downloadUrl}|${source.fileSize}|${source.mtimeMs}")
                val target = File(cacheDir, if (ext.isNotEmpty()) "$key.$ext" else key)
                if (target.isFile && (source.fileSize <= 0 || target.length() == source.fileSize)) {
                    target.setLastModified(System.currentTimeMillis())
                    return target
                }
                val tmp = File(cacheDir, "${target.name}.tmp")
                onStatus("Downloading for preview...")
                val conn = (URL(source.downloadUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 60_000
                    source.headers.forEach { (k, v) -> setRequestProperty(k, v) }
                }
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        throw IllegalStateException("HTTP $code downloading file")
                    }
                    val total = if (conn.contentLengthLong > 0L) conn.contentLengthLong else source.fileSize
                    var downloaded = 0L
                    var lastPct = -1
                    conn.inputStream.use { input ->
                        FileOutputStream(tmp).use { output ->
                            val buf = ByteArray(64 * 1024)
                            while (!cancelled.get()) {
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                                downloaded += n
                                if (total > 0L) {
                                    val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                    if (pct != lastPct && (pct % 5 == 0 || pct == 100)) {
                                        lastPct = pct
                                        onStatus("Downloading preview... $pct%")
                                    }
                                } else {
                                    onStatus("Downloading preview... ${formatBytes(downloaded)}")
                                }
                            }
                        }
                    }
                    if (cancelled.get()) {
                        tmp.delete()
                        throw InterruptedException("Cancelled")
                    }
                    if (target.exists()) target.delete()
                    if (!tmp.renameTo(target)) tmp.copyTo(target, overwrite = true).also { tmp.delete() }
                    target.setLastModified(System.currentTimeMillis())
                    evictCacheIfNeeded(cacheDir, keepFile = target)
                    target
                } catch (t: Throwable) {
                    tmp.delete()
                    throw t
                } finally {
                    conn.disconnect()
                }
            }
        }
    }

    private fun evictCacheIfNeeded(dir: File, keepFile: File? = null) {
        val files = dir.listFiles()?.filter { it.isFile }?.toMutableList() ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_CACHE_BYTES) return
        val targetBytes = (MAX_CACHE_BYTES * 85L) / 100L
        files.sortBy { it.lastModified() }
        for (f in files) {
            if (total <= targetBytes) break
            if (keepFile != null && f.absolutePath == keepFile.absolutePath) continue
            val len = f.length()
            if (f.delete()) {
                total -= len
            }
        }
    }

    private fun decodeSampledBitmap(file: File, reqWidth: Int, reqHeight: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        val rawW = opts.outWidth
        val rawH = opts.outHeight
        if (rawW <= 0 || rawH <= 0) return null

        var inSampleSize = 1
        while ((rawW / inSampleSize) > reqWidth * 2 || (rawH / inSampleSize) > reqHeight * 2) {
            inSampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val base = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null
        val rotation = readExifRotationDegrees(file)
        if (rotation == 0) return base
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        val rotated = Bitmap.createBitmap(base, 0, 0, base.width, base.height, matrix, true)
        if (rotated !== base) base.recycle()
        return rotated
    }

    private fun readExifRotationDegrees(file: File): Int {
        return try {
            val exif = ExifInterface(file.absolutePath)
            when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (_: Exception) {
            0
        }
    }

    private fun extractOfficeText(file: File, ext: String): String {
        return when (ext) {
            "docx" -> extractDocx(file)
            "pptx" -> extractPptx(file)
            "xlsx" -> extractXlsx(file)
            else -> ""
        }
    }

    private fun extractDocx(file: File): String {
        val entries = readZipXmlEntries(file) { name ->
            name == "word/document.xml"
        }
        val docBytes = entries["word/document.xml"]
            ?: throw IllegalStateException("word/document.xml missing")
        val sb = StringBuilder()
        parseXmlText(docBytes, sb, MAX_OFFICE_CHARS) { tag, eventType, xpp ->
            when {
                eventType == XmlPullParser.TEXT -> sb.append(xpp.text)
                eventType == XmlPullParser.START_TAG && (tag == "br" || tag == "cr") -> sb.append('\n')
                eventType == XmlPullParser.START_TAG && tag == "tab" -> sb.append('\t')
                eventType == XmlPullParser.END_TAG && tag == "p" -> {
                    if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append('\n')
                }
            }
        }
        return sb.toString().trim()
    }

    private fun extractPptx(file: File): String {
        val slideRegex = Regex("^ppt/slides/slide(\\d+)\\.xml$")
        val entries = readZipXmlEntries(file) { name -> slideRegex.matches(name) }
        if (entries.isEmpty()) throw IllegalStateException("No slides found inside .pptx")
        val sorted = entries.keys.sortedBy { name ->
            slideRegex.find(name)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: Int.MAX_VALUE
        }
        val sb = StringBuilder()
        for (slideName in sorted) {
            if (sb.length >= MAX_OFFICE_CHARS) break
            val num = slideRegex.find(slideName)?.groupValues?.getOrNull(1) ?: "?"
            if (sb.isNotEmpty()) sb.append("\n\n")
            sb.append("── Slide $num ──\n")
            val slideBytes = entries[slideName] ?: continue
            var insideParagraphText = false
            parseXmlText(slideBytes, sb, MAX_OFFICE_CHARS) { tag, eventType, xpp ->
                when {
                    eventType == XmlPullParser.START_TAG && tag == "t" -> insideParagraphText = true
                    eventType == XmlPullParser.END_TAG && tag == "t" -> insideParagraphText = false
                    eventType == XmlPullParser.TEXT && insideParagraphText -> sb.append(xpp.text)
                    eventType == XmlPullParser.START_TAG && tag == "br" -> sb.append('\n')
                    eventType == XmlPullParser.END_TAG && tag == "p" -> {
                        if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append('\n')
                    }
                }
            }
        }
        return sb.toString().trim()
    }

    private fun extractXlsx(file: File): String {
        val sheetRegex = Regex("^xl/worksheets/sheet(\\d+)\\.xml$")
        val entries = readZipXmlEntries(file) { name ->
            name == "xl/sharedStrings.xml" || sheetRegex.matches(name)
        }
        val sharedStrings = entries["xl/sharedStrings.xml"]?.let { parseSharedStrings(it) } ?: emptyList()
        val sheetNames = entries.keys.filter { sheetRegex.matches(it) }.sortedBy { name ->
            sheetRegex.find(name)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: Int.MAX_VALUE
        }
        if (sheetNames.isEmpty()) throw IllegalStateException("No worksheets found inside .xlsx")

        val sb = StringBuilder()
        for (sheetKey in sheetNames) {
            if (sb.length >= MAX_OFFICE_CHARS) break
            val num = sheetRegex.find(sheetKey)?.groupValues?.getOrNull(1) ?: "?"
            if (sb.isNotEmpty()) sb.append("\n\n")
            sb.append("── Sheet $num ──\n")
            val bytes = entries[sheetKey] ?: continue
            val rowCells = mutableListOf<String>()
            var rowCount = 0
            var cellType = ""
            var inValueTag = false
            var inInlineText = false
            val cellBuf = StringBuilder()

            val xpp = Xml.newPullParser()
            xpp.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            xpp.setInput(bytes.inputStream(), "UTF-8")
            var ev = xpp.eventType
            sheetLoop@ while (ev != XmlPullParser.END_DOCUMENT && sb.length < MAX_OFFICE_CHARS) {
                val tag = xpp.name?.substringAfter(':') ?: ""
                when (ev) {
                    XmlPullParser.START_TAG -> when (tag) {
                        "row" -> {
                            if (rowCount >= MAX_EXCEL_ROWS_PER_SHEET) {
                                sb.append("... (truncated after $MAX_EXCEL_ROWS_PER_SHEET rows)\n")
                                break@sheetLoop
                            }
                            rowCells.clear()
                        }
                        "c" -> {
                            cellType = xpp.getAttributeValue(null, "t") ?: ""
                            cellBuf.setLength(0)
                        }
                        "v" -> inValueTag = true
                        "t" -> if (cellType == "inlineStr") inInlineText = true
                    }
                    XmlPullParser.TEXT -> {
                        if (inValueTag || inInlineText) {
                            cellBuf.append(xpp.text)
                        }
                    }
                    XmlPullParser.END_TAG -> when (tag) {
                        "v" -> inValueTag = false
                        "t" -> inInlineText = false
                        "c" -> {
                            val raw = cellBuf.toString()
                            val resolved = if (cellType == "s") {
                                val idx = raw.trim().toIntOrNull()
                                if (idx != null && idx in sharedStrings.indices) sharedStrings[idx] else raw
                            } else {
                                raw
                            }
                            rowCells.add(resolved.replace('\n', ' '))
                        }
                        "row" -> {
                            if (rowCells.any { it.isNotBlank() }) {
                                sb.append(rowCells.joinToString("  |  ")).append('\n')
                                rowCount++
                            }
                        }
                    }
                }
                ev = xpp.next()
            }
        }
        return sb.toString().trim()
    }

    private fun parseSharedStrings(bytes: ByteArray): List<String> {
        val list = mutableListOf<String>()
        val xpp = Xml.newPullParser()
        xpp.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        xpp.setInput(bytes.inputStream(), "UTF-8")
        val itemBuf = StringBuilder()
        var inSi = false
        var inText = false
        var ev = xpp.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            val tag = xpp.name?.substringAfter(':') ?: ""
            when (ev) {
                XmlPullParser.START_TAG -> {
                    if (tag == "si") {
                        inSi = true
                        itemBuf.setLength(0)
                    } else if (inSi && tag == "t") {
                        inText = true
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inSi && inText) itemBuf.append(xpp.text)
                }
                XmlPullParser.END_TAG -> {
                    if (tag == "t") inText = false
                    if (tag == "si") {
                        inSi = false
                        list.add(itemBuf.toString())
                    }
                }
            }
            ev = xpp.next()
        }
        return list
    }

    private inline fun parseXmlText(
        bytes: ByteArray,
        sb: StringBuilder,
        charLimit: Int,
        handler: (tag: String, eventType: Int, xpp: XmlPullParser) -> Unit,
    ) {
        val xpp = Xml.newPullParser()
        xpp.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        xpp.setInput(bytes.inputStream(), "UTF-8")
        var ev = xpp.eventType
        while (ev != XmlPullParser.END_DOCUMENT && sb.length < charLimit) {
            val tag = xpp.name?.substringAfter(':') ?: ""
            handler(tag, ev, xpp)
            ev = xpp.next()
        }
    }

    private fun readZipXmlEntries(file: File, filter: (String) -> Boolean): Map<String, ByteArray> {
        val map = linkedMapOf<String, ByteArray>()
        ZipInputStream(BufferedInputStream(FileInputStream(file))).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (!entry.isDirectory && filter(entry.name)) {
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = zis.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > 8 * 1024 * 1024) break
                    }
                    map[entry.name] = out.toByteArray()
                }
                zis.closeEntry()
            }
        }
        return map
    }

    private fun openWithExternalApp(
        context: Context,
        source: PreviewSource,
        cachedFile: File?,
        kind: PreviewKind,
        executor: java.util.concurrent.ExecutorService,
        mainHandler: Handler,
        cancelled: AtomicBoolean,
    ) {
        val ext = extensionOf(source.displayName)
        val mime = source.mimeType.takeIf { it.isNotBlank() && it != "application/octet-stream" }
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "*/*"

        when {
            source is PreviewSource.Local -> {
                val uri = LocalStorageManager.getSharableUri(context, source.entry)
                if (uri == null) {
                    Toast.makeText(context, "Cannot resolve local file URI", Toast.LENGTH_SHORT).show()
                } else {
                    launchViewIntent(context, uri, mime)
                }
            }
            cachedFile != null && cachedFile.isFile -> {
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", cachedFile)
                launchViewIntent(context, uri, mime)
            }
            kind == PreviewKind.MEDIA && source is PreviewSource.Remote -> {
                launchViewIntent(context, Uri.parse(source.streamUrl), mime)
            }
            source is PreviewSource.Remote -> {
                Toast.makeText(context, "Downloading ${source.displayName}...", Toast.LENGTH_SHORT).show()
                executor.execute {
                    try {
                        val file = resolveFileForPreview(context, source, cancelled) { }
                        mainHandler.post {
                            if (!cancelled.get()) {
                                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                                launchViewIntent(context, uri, mime)
                            }
                        }
                    } catch (e: Exception) {
                        mainHandler.post {
                            Toast.makeText(context, "Failed: ${e.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
    }

    private fun launchViewIntent(context: Context, uri: Uri, mime: String) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(Intent.createChooser(intent, "Open with"))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "No app installed to open $mime", Toast.LENGTH_SHORT).show()
        }
    }

    private fun pillActionView(context: Context, label: String, bgHex: String, fgHex: String): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.parseColor(fgHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(context, 12), dp(context, 7), dp(context, 12), dp(context, 7))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(context, 999).toFloat()
            }
        }
    }

    fun isAudioFile(name: String, mime: String = ""): Boolean = isAudioOnly(name, mime)

    fun isVideoFile(name: String, mime: String = ""): Boolean =
        !isAudioOnly(name, mime) && detectKind(name, mime) == PreviewKind.MEDIA

    private fun isAudioOnly(name: String, mime: String): Boolean {
        val ext = extensionOf(name)
        return mime.lowercase(Locale.ROOT).startsWith("audio/") ||
            ext in setOf("mp3", "m4a", "aac", "wav", "ogg", "flac", "opus")
    }

    private fun extensionOf(name: String): String {
        return name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun dp(context: Context, value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics,
        ).toInt()
    }

    private class ZoomImageView(context: Context) : ImageView(context) {
        private val matrixValues = FloatArray(9)
        private val drawMatrix = Matrix()
        private var currentScale = 1f
        private val minScale = 1f
        private val maxScale = 5f
        private val focusPoint = PointF()

        private val scaleDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    focusPoint.set(detector.focusX, detector.focusY)
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val target = (currentScale * detector.scaleFactor).coerceIn(minScale, maxScale)
                    val factor = target / currentScale
                    currentScale = target
                    drawMatrix.postScale(factor, factor, detector.focusX, detector.focusY)
                    clampTranslation()
                    imageMatrix = drawMatrix
                    return true
                }
            },
        )

        private val gestureDetector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (currentScale > 1.05f) {
                        fitToScreen()
                    } else {
                        val factor = 2.5f / currentScale
                        currentScale = 2.5f
                        drawMatrix.postScale(factor, factor, e.x, e.y)
                        clampTranslation()
                        imageMatrix = drawMatrix
                    }
                    return true
                }

                override fun onScroll(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    distanceX: Float,
                    distanceY: Float,
                ): Boolean {
                    if (currentScale <= 1.01f) return false
                    drawMatrix.postTranslate(-distanceX, -distanceY)
                    clampTranslation()
                    imageMatrix = drawMatrix
                    return true
                }
            },
        )

        init {
            scaleType = ScaleType.MATRIX
            setBackgroundColor(Color.parseColor("#090D16"))
        }

        override fun setImageBitmap(bm: Bitmap?) {
            super.setImageBitmap(bm)
            post { fitToScreen() }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            fitToScreen()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val s = scaleDetector.onTouchEvent(event)
            val g = gestureDetector.onTouchEvent(event)
            parent?.requestDisallowInterceptTouchEvent(currentScale > 1.01f || event.pointerCount > 1)
            return s || g || super.onTouchEvent(event)
        }

        private fun fitToScreen() {
            val d = drawable ?: return
            val vw = width.toFloat()
            val vh = height.toFloat()
            if (vw <= 0f || vh <= 0f) return
            val dw = d.intrinsicWidth.toFloat()
            val dh = d.intrinsicHeight.toFloat()
            if (dw <= 0f || dh <= 0f) return

            val src = RectF(0f, 0f, dw, dh)
            val dst = RectF(0f, 0f, vw, vh)
            drawMatrix.reset()
            drawMatrix.setRectToRect(src, dst, Matrix.ScaleToFit.CENTER)
            currentScale = 1f
            imageMatrix = drawMatrix
        }

        private fun clampTranslation() {
            val d = drawable ?: return
            val vw = width.toFloat()
            val vh = height.toFloat()
            if (vw <= 0f || vh <= 0f) return
            val rect = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
            drawMatrix.mapRect(rect)
            var dx = 0f
            var dy = 0f
            if (rect.width() <= vw) {
                dx = (vw - rect.width()) / 2f - rect.left
            } else {
                if (rect.left > 0f) dx = -rect.left
                if (rect.right < vw) dx = vw - rect.right
            }
            if (rect.height() <= vh) {
                dy = (vh - rect.height()) / 2f - rect.top
            } else {
                if (rect.top > 0f) dy = -rect.top
                if (rect.bottom < vh) dy = vh - rect.bottom
            }
            drawMatrix.postTranslate(dx, dy)
            drawMatrix.getValues(matrixValues)
        }
    }
}
