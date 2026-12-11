package dev.p2pbeam.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class TransferDirection {
    DOWNLOAD,
    UPLOAD,
}

enum class TransferState {
    QUEUED,
    RUNNING,
    DONE,
    FAILED,
    CANCELLED,
}

data class TransferJob(
    val id: String,
    val direction: TransferDirection,
    val fileName: String,
    val sourceUrl: String = "",
    val fileShareUrl: String = "",
    val remoteDir: String = "",
    val relativeSubdir: String = "",
    val stagedFilePath: String = "",
    val state: TransferState = TransferState.QUEUED,
    val bytesDone: Long = 0L,
    val totalBytes: Long = -1L,
    val speedMbps: Double = 0.0,
    val statusText: String = "Queued",
    val errorMessage: String? = null,
    val savedLabel: String? = null,
    val sha256: String? = null,
    val apkFilePath: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
) {
    fun progressPercent(): Int {
        if (state == TransferState.DONE) return 100
        if (totalBytes <= 0L) return 0
        return ((bytesDone * 100L) / totalBytes).toInt().coerceIn(0, 100)
    }

    fun isTerminal(): Boolean {
        return state == TransferState.DONE ||
            state == TransferState.FAILED ||
            state == TransferState.CANCELLED
    }
}

/**
 * Process-wide FIFO background transfer queue and 3-channel chunk transfer engine.
 * Keeps queued downloads and uploads running under [BeamService] even when UI pauses.
 */
object TransferManager {

    interface Listener {
        fun onQueueUpdated(jobs: List<TransferJob>, activeJob: TransferJob?)
        fun onTransferCompleted(job: TransferJob)
    }

    private class InternalJob(
        var snapshot: TransferJob,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        val stagedLatch: CountDownLatch? = null,
        @Volatile var stagingError: String? = null,
        val isTempStaged: Boolean = true,
    )

    private const val CHUNK_SIZE = 1024L * 1024L
    private const val LOG_MAX_BYTES = 512L * 1024L

    private val lock = Any()
    private val jobs = mutableListOf<InternalJob>()
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stageExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "p2pbeam-upload-stage")
    }

    @Volatile
    private var workerRunning = false

    @Volatile
    private var cleanedOrphans = false

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun getJobsSnapshot(): List<TransferJob> = synchronized(lock) {
        jobs.map { it.snapshot }
    }

    fun getActiveJob(): TransferJob? = synchronized(lock) {
        jobs.firstOrNull { it.snapshot.state == TransferState.RUNNING }?.snapshot
    }

    fun getQueuedCount(): Int = synchronized(lock) {
        jobs.count { it.snapshot.state == TransferState.QUEUED }
    }

    fun getActiveCount(): Int = synchronized(lock) {
        jobs.count {
            it.snapshot.state == TransferState.RUNNING ||
                it.snapshot.state == TransferState.QUEUED
        }
    }

    fun enqueueDownload(context: Context, urlStr: String, relativeSubdir: String = ""): TransferJob {
        val appContext = context.applicationContext
        cleanupOrphanTempFiles(appContext)
        val safeName = deriveDownloadName(urlStr)
        val id = UUID.randomUUID().toString().replace("-", "").take(12)
        val job = TransferJob(
            id = id,
            direction = TransferDirection.DOWNLOAD,
            fileName = safeName,
            sourceUrl = urlStr,
            relativeSubdir = relativeSubdir,
            state = TransferState.QUEUED,
            statusText = if (relativeSubdir.isBlank()) "Queued download: $safeName" else "Queued: $relativeSubdir/$safeName",
        )
        synchronized(lock) {
            jobs.add(InternalJob(job))
        }
        BeamService.ensureRunning(appContext)
        notifyQueueState(appContext)
        ensureWorker(appContext)
        return job
    }

    fun enqueueUploads(
        context: Context,
        uris: List<Uri>,
        fileShareUrl: String,
        remoteDir: String,
    ): List<TransferJob> {
        val appContext = context.applicationContext
        val sources = uris.mapIndexed { idx, uri ->
            val rawName = resolveUriDisplayName(appContext, uri, idx)
            rawName to { ctx: Context -> ctx.contentResolver.openInputStream(uri) }
        }
        return enqueueUploadSources(appContext, sources, fileShareUrl, remoteDir)
    }

    fun enqueueLocalFileUpload(
        context: Context,
        file: File,
        fileShareUrl: String,
        remoteDir: String,
    ): TransferJob {
        val appContext = context.applicationContext
        cleanupOrphanTempFiles(appContext)
        val safeName = file.name
            .replace(Regex("[\\x00-\\x1f<>:\"/\\\\|?*]"), "_")
            .ifBlank { "file.bin" }
        val id = UUID.randomUUID().toString().replace("-", "").take(12)
        val total = if (file.exists()) file.length() else -1L
        val job = TransferJob(
            id = id,
            direction = TransferDirection.UPLOAD,
            fileName = safeName,
            fileShareUrl = fileShareUrl,
            remoteDir = remoteDir,
            stagedFilePath = file.absolutePath,
            state = TransferState.QUEUED,
            totalBytes = total,
            statusText = "Queued upload: $safeName (${fmtBytes(maxOf(0L, total))})",
        )
        synchronized(lock) {
            jobs.add(InternalJob(job, stagedLatch = null, isTempStaged = false))
        }
        BeamService.ensureRunning(appContext)
        notifyQueueState(appContext)
        ensureWorker(appContext)
        return job
    }

    private fun enqueueUploadSources(
        appContext: Context,
        sources: List<Pair<String, (Context) -> InputStream?>>,
        fileShareUrl: String,
        remoteDir: String,
    ): List<TransferJob> {
        cleanupOrphanTempFiles(appContext)
        if (sources.isEmpty()) return emptyList()

        val stageDir = File(appContext.cacheDir, "transfer-queue").apply { mkdirs() }
        val created = mutableListOf<Pair<(Context) -> InputStream?, InternalJob>>()

        synchronized(lock) {
            for ((rawName, opener) in sources) {
                val safeName = rawName
                    .replace(Regex("[\\x00-\\x1f<>:\"/\\\\|?*]"), "_")
                    .ifBlank { "file.bin" }
                val id = UUID.randomUUID().toString().replace("-", "").take(12)
                val stageFile = File(stageDir, "up-$id.tmp")
                val job = TransferJob(
                    id = id,
                    direction = TransferDirection.UPLOAD,
                    fileName = safeName,
                    fileShareUrl = fileShareUrl,
                    remoteDir = remoteDir,
                    stagedFilePath = stageFile.absolutePath,
                    state = TransferState.QUEUED,
                    statusText = "Preparing local copy...",
                )
                val internal = InternalJob(job, stagedLatch = CountDownLatch(1))
                jobs.add(internal)
                created.add(opener to internal)
            }
        }

        BeamService.ensureRunning(appContext)
        notifyQueueState(appContext)

        // Stage inputs immediately into app cache so background uploads outlive temporary grants.
        for ((opener, internal) in created) {
            stageExecutor.execute {
                val targetFile = File(internal.snapshot.stagedFilePath)
                try {
                    if (internal.cancelled.get()) {
                        deleteQuietly(targetFile)
                        return@execute
                    }
                    opener(appContext)?.use { inp ->
                        targetFile.outputStream().use { out -> inp.copyTo(out) }
                    } ?: throw IllegalStateException("Cannot read ${internal.snapshot.fileName}")
                    if (internal.cancelled.get()) {
                        deleteQuietly(targetFile)
                        return@execute
                    }
                    val len = targetFile.length()
                    updateJobSnapshot(internal) { cur ->
                        if (cur.state == TransferState.QUEUED) {
                            cur.copy(
                                totalBytes = len,
                                statusText = "Queued upload: ${cur.fileName} (${fmtBytes(len)})",
                            )
                        } else {
                            cur
                        }
                    }
                    notifyQueueState(appContext)
                } catch (e: Exception) {
                    deleteQuietly(targetFile)
                    internal.stagingError = e.message ?: "Cannot stage file"
                } finally {
                    internal.stagedLatch?.countDown()
                }
            }
        }

        ensureWorker(appContext)
        return created.map { it.second.snapshot }
    }

    fun cancelJob(context: Context, id: String) {
        val appContext = context.applicationContext
        var cancelledQueued = false
        synchronized(lock) {
            val item = jobs.firstOrNull { it.snapshot.id == id } ?: return
            if (item.snapshot.isTerminal()) return
            item.cancelled.set(true)
            if (item.snapshot.state == TransferState.QUEUED) {
                item.snapshot = item.snapshot.copy(
                    state = TransferState.CANCELLED,
                    statusText = "Cancelled",
                    errorMessage = "Cancelled",
                )
                if (item.isTempStaged &&
                    item.snapshot.direction == TransferDirection.UPLOAD &&
                    item.snapshot.stagedFilePath.isNotEmpty()
                ) {
                    deleteQuietly(File(item.snapshot.stagedFilePath))
                }
                cancelledQueued = true
            } else {
                item.snapshot = item.snapshot.copy(statusText = "Cancelling ${item.snapshot.fileName}...")
            }
        }
        if (cancelledQueued) {
            appendClientLog(appContext, "Transfer cancelled")
        }
        notifyQueueState(appContext)
    }

    fun cancelActive(context: Context) {
        val activeId = getActiveJob()?.id ?: return
        cancelJob(context, activeId)
    }

    fun cancelAll(context: Context) {
        val appContext = context.applicationContext
        var hadQueued = false
        synchronized(lock) {
            for (item in jobs) {
                if (item.snapshot.isTerminal()) continue
                item.cancelled.set(true)
                if (item.snapshot.state == TransferState.QUEUED) {
                    item.snapshot = item.snapshot.copy(
                        state = TransferState.CANCELLED,
                        statusText = "Cancelled",
                        errorMessage = "Cancelled",
                    )
                    if (item.isTempStaged &&
                        item.snapshot.direction == TransferDirection.UPLOAD &&
                        item.snapshot.stagedFilePath.isNotEmpty()
                    ) {
                        deleteQuietly(File(item.snapshot.stagedFilePath))
                    }
                    hadQueued = true
                } else {
                    item.snapshot = item.snapshot.copy(statusText = "Cancelling...")
                }
            }
        }
        if (hadQueued) {
            appendClientLog(appContext, "Cancelled queued transfers")
        }
        notifyQueueState(appContext)
    }

    fun retryJob(context: Context, id: String): Boolean {
        val appContext = context.applicationContext
        val ok = synchronized(lock) {
            val item = jobs.firstOrNull { it.snapshot.id == id } ?: return@synchronized false
            val cur = item.snapshot
            if (cur.state != TransferState.FAILED && cur.state != TransferState.CANCELLED) {
                return@synchronized false
            }
            if (cur.direction == TransferDirection.UPLOAD) {
                val staged = cur.stagedFilePath
                if (staged.isEmpty() || !File(staged).exists()) {
                    item.snapshot = cur.copy(
                        state = TransferState.FAILED,
                        statusText = "Staged file missing; select file again",
                        errorMessage = "Staged file missing",
                    )
                    return@synchronized false
                }
            }
            item.cancelled.set(false)
            item.stagingError = null
            item.snapshot = cur.copy(
                state = TransferState.QUEUED,
                bytesDone = 0L,
                speedMbps = 0.0,
                statusText = "Queued retry: ${cur.fileName}",
                errorMessage = null,
                savedLabel = null,
                sha256 = null,
                apkFilePath = null,
            )
            true
        }
        if (ok) {
            BeamService.ensureRunning(appContext)
            ensureWorker(appContext)
        }
        notifyQueueState(appContext)
        return ok
    }

    fun clearFinished(context: Context) {
        val appContext = context.applicationContext
        synchronized(lock) {
            val iter = jobs.iterator()
            while (iter.hasNext()) {
                val item = iter.next()
                if (item.snapshot.isTerminal()) {
                    if (item.isTempStaged && item.snapshot.stagedFilePath.isNotEmpty()) {
                        deleteQuietly(File(item.snapshot.stagedFilePath))
                    }
                    iter.remove()
                }
            }
        }
        notifyQueueState(appContext)
    }

    fun fmtBytes(bytes: Long): String {
        return when {
            bytes < 1024L -> "$bytes B"
            bytes < 1_048_576L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            bytes < 1_073_741_824L -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
            else -> String.format(Locale.US, "%.1f GB", bytes / 1_073_741_824.0)
        }
    }

    fun appendClientLog(context: Context, msg: String) {
        DebugLogManager.log(context, "transfer", msg)
        try {
            val dir = File(context.applicationContext.filesDir, ".p2pbeam").apply { mkdirs() }
            val f = File(dir, "p2pbeam.log")
            if (f.exists() && f.length() > LOG_MAX_BYTES) {
                val bak = File(dir, "p2pbeam.log.1")
                if (bak.exists()) bak.delete()
                f.renameTo(bak)
            }
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            f.appendText("[$ts] [android] $msg\n")
        } catch (_: Exception) {}
    }

    fun readClientLogTail(context: Context, maxLines: Int = 30): String {
        return try {
            val f = File(context.applicationContext.filesDir, ".p2pbeam/p2pbeam.log")
            if (!f.exists()) "" else f.readLines().takeLast(maxLines).joinToString("\n")
        } catch (_: Exception) {
            ""
        }
    }

    private fun ensureWorker(appContext: Context) {
        synchronized(lock) {
            if (workerRunning) return
            workerRunning = true
        }
        Thread({ workerLoop(appContext) }, "p2pbeam-transfer-worker").start()
    }

    private fun workerLoop(appContext: Context) {
        BeamService.setTransferLocks(appContext, true)
        var respawn = false
        try {
            while (true) {
                val next = synchronized(lock) {
                    val found = jobs.firstOrNull { it.snapshot.state == TransferState.QUEUED }
                    if (found == null) {
                        workerRunning = false
                    }
                    found
                } ?: break

                runSingleJob(appContext, next)
            }
        } finally {
            synchronized(lock) {
                val hasPending = jobs.any { it.snapshot.state == TransferState.QUEUED }
                if (hasPending && !workerRunning) {
                    workerRunning = true
                    respawn = true
                } else if (!hasPending) {
                    workerRunning = false
                }
            }
            if (respawn) {
                Thread({ workerLoop(appContext) }, "p2pbeam-transfer-worker").start()
            } else {
                BeamService.setTransferLocks(appContext, false)
                notifyQueueState(appContext)
            }
        }
    }

    private fun runSingleJob(appContext: Context, item: InternalJob) {
        val initial = updateJobSnapshot(item) { cur ->
            cur.copy(
                state = TransferState.RUNNING,
                bytesDone = 0L,
                speedMbps = 0.0,
                statusText = if (cur.direction == TransferDirection.DOWNLOAD) {
                    "Starting download ${cur.fileName}..."
                } else {
                    "Preparing upload ${cur.fileName}..."
                },
                errorMessage = null,
            )
        }
        notifyQueueState(appContext)

        try {
            if (item.cancelled.get()) {
                throw CancelledTransferException()
            }
            if (initial.direction == TransferDirection.DOWNLOAD) {
                runDownload(appContext, item)
            } else {
                runUpload(appContext, item)
            }
        } catch (_: CancelledTransferException) {
            if (item.isTempStaged &&
                item.snapshot.direction == TransferDirection.UPLOAD &&
                item.snapshot.stagedFilePath.isNotEmpty()
            ) {
                deleteQuietly(File(item.snapshot.stagedFilePath))
            }
            updateJobSnapshot(item) { cur ->
                cur.copy(
                    state = TransferState.CANCELLED,
                    speedMbps = 0.0,
                    statusText = "Cancelled ${cur.fileName}",
                    errorMessage = "Cancelled",
                )
            }
            appendClientLog(appContext, "${item.snapshot.direction.name.lowercase()} cancelled: ${item.snapshot.fileName}")
            notifyQueueState(appContext)
        } catch (e: Exception) {
            val msg = e.message?.ifBlank { null } ?: "Transfer failed"
            if (msg == "Cancelled" || item.cancelled.get()) {
                if (item.isTempStaged &&
                    item.snapshot.direction == TransferDirection.UPLOAD &&
                    item.snapshot.stagedFilePath.isNotEmpty()
                ) {
                    deleteQuietly(File(item.snapshot.stagedFilePath))
                }
                updateJobSnapshot(item) { cur ->
                    cur.copy(
                        state = TransferState.CANCELLED,
                        speedMbps = 0.0,
                        statusText = "Cancelled ${cur.fileName}",
                        errorMessage = "Cancelled",
                    )
                }
                appendClientLog(appContext, "${item.snapshot.direction.name.lowercase()} cancelled: ${item.snapshot.fileName}")
                notifyQueueState(appContext)
                return
            }
            val failed = updateJobSnapshot(item) { cur ->
                cur.copy(
                    state = TransferState.FAILED,
                    speedMbps = 0.0,
                    statusText = "Failed: $msg",
                    errorMessage = msg,
                )
            }
            val prefix = if (failed.direction == TransferDirection.DOWNLOAD) "Download" else "Upload"
            appendClientLog(appContext, "$prefix failed (${failed.fileName}): $msg")
            notifyQueueState(appContext)
            emitCompletion(appContext, failed)
        }
    }

    private fun runDownload(appContext: Context, item: InternalJob) {
        val urlStr = item.snapshot.sourceUrl
        val safeName = item.snapshot.fileName
        val isApk = safeName.endsWith(".apk", ignoreCase = true)
        val isZip = urlStr.contains("/api/download-zip")

        var effectiveUrl = if (!isZip && safeName.any { it.code > 0x7E }) {
            buildDavFallbackUrl(urlStr) ?: urlStr
        } else {
            urlStr
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val target = LocalStorageManager.openDownloadTarget(
            appContext,
            safeName,
            isApk,
            item.snapshot.relativeSubdir,
        )
        val finalName = target.finalName
        val savedLabel = target.savedLabel
        var apkFile: File? = null
        val outStream = target.outputStream

        var downloaded = 0L
        var totalBytes = -1L
        val lastUiUpdate = AtomicLong(0L)
        val startMs = System.currentTimeMillis()

        try {
            outStream.use { output ->
                if (isZip) {
                    var zipErr: Exception? = null
                    for (attempt in 0 until 4) {
                        if (item.cancelled.get()) throw CancelledTransferException()
                        var conn: HttpURLConnection? = null
                        try {
                            conn = (URL(effectiveUrl).openConnection() as HttpURLConnection).apply {
                                connectTimeout = 5000
                                readTimeout = 30000
                                setRequestProperty("Connection", "close")
                            }
                            val code = conn.responseCode
                            if (code !in 200..299) {
                                val errDetail = readHttpErrorDetail(conn)
                                if (code == 400 && errDetail.contains("content-disposition", ignoreCase = true)) {
                                    throw NonRetryableHttpException("Server cannot zip non-ASCII folder name (update p2pbeam server)")
                                }
                                if (code == 403 || code == 404) {
                                    throw NonRetryableHttpException(if (errDetail.isNotBlank()) "HTTP $code: $errDetail" else "HTTP $code")
                                }
                                throw java.io.IOException(if (errDetail.isNotBlank()) "HTTP $code: $errDetail" else "HTTP $code")
                            }
                            totalBytes = conn.contentLengthLong
                            conn.inputStream.use { input ->
                                val buf = ByteArray(65536)
                                while (true) {
                                    if (item.cancelled.get()) throw CancelledTransferException()
                                    val n = input.read(buf)
                                    if (n <= 0) break
                                    output.write(buf, 0, n)
                                    digest.update(buf, 0, n)
                                    downloaded += n
                                    emitProgressThrottled(
                                        appContext = appContext,
                                        item = item,
                                        lastUpdate = lastUiUpdate,
                                        done = downloaded,
                                        total = totalBytes,
                                        startMs = startMs,
                                        labelPrefix = "Downloading $safeName",
                                    )
                                }
                            }
                            zipErr = null
                            break
                        } catch (e: CancelledTransferException) {
                            throw e
                        } catch (e: NonRetryableHttpException) {
                            throw e
                        } catch (e: Exception) {
                            DebugLogManager.log(appContext, "transfer", "zip retry ${item.snapshot.fileName} attempt=${attempt + 1}: ${e.javaClass.simpleName}: ${e.message}")
                            checkLocalClientAuthError(appContext)?.let { throw NonRetryableHttpException(it) }
                            zipErr = e
                            if (downloaded > 0 || item.cancelled.get()) break
                            sleepCancellable(500L * (attempt + 1), item.cancelled)
                        } finally {
                            try { conn?.disconnect() } catch (_: Exception) {}
                        }
                    }
                    if (zipErr != null) throw zipErr
                } else {
                    var probeErr: Exception? = null
                    for (attempt in 0 until 6) {
                        if (item.cancelled.get()) throw CancelledTransferException()
                        var probeConn: HttpURLConnection? = null
                        val routeTag = if (effectiveUrl.contains("/dav/")) "/dav/" else "/api/download"
                        try {
                            probeConn = (URL(effectiveUrl).openConnection() as HttpURLConnection).apply {
                                connectTimeout = 5000
                                readTimeout = 25000
                                setRequestProperty("Connection", "close")
                                setRequestProperty("Range", "bytes=0-0")
                            }
                            val code = probeConn.responseCode
                            if (code !in 200..299) {
                                val errDetail = readHttpErrorDetail(probeConn)
                                if (effectiveUrl != urlStr && (code == 404 || code == 405)) {
                                    DebugLogManager.log(appContext, "transfer", "probe /dav/ HTTP $code ($errDetail), switching to /api/download for ${item.snapshot.fileName}")
                                    effectiveUrl = urlStr
                                    continue
                                }
                                if (code == 400 && effectiveUrl == urlStr) {
                                    val davUrl = buildDavFallbackUrl(urlStr)
                                    if (davUrl != null) {
                                        DebugLogManager.log(appContext, "transfer", "probe /api/download HTTP 400 ($errDetail), switching to /dav/ fallback for ${item.snapshot.fileName}")
                                        effectiveUrl = davUrl
                                        continue
                                    }
                                }
                                if (code == 403 || code == 404) {
                                    throw NonRetryableHttpException(if (errDetail.isNotBlank()) "HTTP $code: $errDetail" else "HTTP $code")
                                }
                                throw java.io.IOException(if (errDetail.isNotBlank()) "HTTP $code: $errDetail" else "HTTP $code")
                            }
                            val probeCr = probeConn.getHeaderField("Content-Range")
                            if (probeCr != null && probeCr.contains("/")) {
                                probeCr.substringAfterLast("/").trim().toLongOrNull()?.let { totalBytes = it }
                            } else if (probeConn.contentLengthLong >= 0) {
                                totalBytes = probeConn.contentLengthLong
                            }
                            probeConn.inputStream.use { it.readBytes() }
                            probeErr = null
                            break
                        } catch (e: NonRetryableHttpException) {
                            throw e
                        } catch (e: Exception) {
                            DebugLogManager.log(appContext, "transfer", "probe retry [$routeTag] ${item.snapshot.fileName} attempt=${attempt + 1}: ${e.javaClass.simpleName}: ${e.message}")
                            checkLocalClientAuthError(appContext)?.let { throw NonRetryableHttpException(it) }
                            probeErr = e
                            sleepCancellable(500L * (attempt + 1), item.cancelled)
                        } finally {
                            try { probeConn?.disconnect() } catch (_: Exception) {}
                        }
                    }
                    if (probeErr != null) throw probeErr

                    if (totalBytes > CHUNK_SIZE) {
                        val tempPart = File(appContext.cacheDir, "dl-${item.snapshot.id}.part")
                        try {
                            RandomAccessFile(tempPart, "rw").use { it.setLength(totalBytes) }
                            val chunks = mutableListOf<Pair<Long, Long>>()
                            var off = 0L
                            while (off < totalBytes) {
                                val end = minOf(totalBytes - 1L, off + CHUNK_SIZE - 1L)
                                chunks.add(off to end)
                                off = end + 1L
                            }
                            val nextIdx = AtomicInteger(0)
                            val doneBytes = AtomicLong(0L)
                            val firstErr = AtomicReference<Exception?>(null)
                            val pool = Executors.newFixedThreadPool(3)
                            RandomAccessFile(tempPart, "rw").channel.use { ch ->
                                val tasks = (0 until minOf(3, chunks.size)).map {
                                    pool.submit {
                                        while (firstErr.get() == null && !item.cancelled.get()) {
                                            val idx = nextIdx.getAndIncrement()
                                            if (idx >= chunks.size) break
                                            val (cStart, cEnd) = chunks[idx]
                                            val expectedLen = (cEnd - cStart + 1L).toInt()
                                            var data: ByteArray? = null
                                            var err: Exception? = null
                                            for (attempt in 0 until 8) {
                                                if (item.cancelled.get()) {
                                                    err = CancelledTransferException()
                                                    break
                                                }
                                                try {
                                                    val c = (URL(effectiveUrl).openConnection() as HttpURLConnection).apply {
                                                        connectTimeout = 5000
                                                        readTimeout = 25000
                                                        setRequestProperty("Connection", "close")
                                                        setRequestProperty("Range", "bytes=$cStart-$cEnd")
                                                    }
                                                    val bytes = c.inputStream.use { it.readBytes() }
                                                    if (bytes.size != expectedLen) {
                                                        throw java.io.EOFException("short chunk ${bytes.size}/$expectedLen")
                                                    }
                                                    data = bytes
                                                    err = null
                                                    break
                                                } catch (e: Exception) {
                                                    DebugLogManager.log(appContext, "transfer", "chunk retry ${item.snapshot.fileName} attempt=${attempt + 1}: ${e.javaClass.simpleName}: ${e.message}")
                                                    val authErr = checkLocalClientAuthError(appContext)
                                                    if (authErr != null) {
                                                        err = NonRetryableHttpException(authErr)
                                                        break
                                                    }
                                                    err = e
                                                    sleepCancellable(500L * (attempt + 1), item.cancelled)
                                                }
                                            }
                                            if (err != null) {
                                                firstErr.compareAndSet(null, err)
                                                break
                                            }
                                            val buf = ByteBuffer.wrap(data!!)
                                            var pos = cStart
                                            while (buf.hasRemaining()) {
                                                pos += ch.write(buf, pos)
                                            }
                                            val cur = doneBytes.addAndGet(expectedLen.toLong())
                                            emitProgressThrottled(
                                                appContext = appContext,
                                                item = item,
                                                lastUpdate = lastUiUpdate,
                                                done = cur,
                                                total = totalBytes,
                                                startMs = startMs,
                                                labelPrefix = "Downloading $safeName (3ch)",
                                            )
                                        }
                                    }
                                }
                                pool.shutdown()
                                tasks.forEach { it.get() }
                            }
                            if (item.cancelled.get()) throw CancelledTransferException()
                            firstErr.get()?.let { throw it }

                            tempPart.inputStream().use { inp ->
                                val buf = ByteArray(65536)
                                while (true) {
                                    if (item.cancelled.get()) throw CancelledTransferException()
                                    val n = inp.read(buf)
                                    if (n <= 0) break
                                    output.write(buf, 0, n)
                                    digest.update(buf, 0, n)
                                    downloaded += n
                                }
                            }
                        } finally {
                            deleteQuietly(tempPart)
                        }
                    } else {
                        var smErr: Exception? = null
                        for (attempt in 0 until 4) {
                            if (item.cancelled.get()) throw CancelledTransferException()
                            try {
                                val c = (URL(effectiveUrl).openConnection() as HttpURLConnection).apply {
                                    connectTimeout = 5000
                                    readTimeout = 20000
                                    setRequestProperty("Connection", "close")
                                }
                                val bytes = c.inputStream.use { it.readBytes() }
                                output.write(bytes)
                                digest.update(bytes)
                                downloaded = bytes.size.toLong()
                                smErr = null
                                break
                            } catch (e: NonRetryableHttpException) {
                                throw e
                            } catch (e: Exception) {
                                DebugLogManager.log(appContext, "transfer", "small retry ${item.snapshot.fileName} attempt=${attempt + 1}: ${e.javaClass.simpleName}: ${e.message}")
                                checkLocalClientAuthError(appContext)?.let { throw NonRetryableHttpException(it) }
                                smErr = e
                                sleepCancellable(400L * (attempt + 1), item.cancelled)
                            }
                        }
                        if (smErr != null) throw smErr
                    }
                }
            }
            if (target.directFile != null) {
                LocalStorageManager.notifyMediaScan(appContext, target.directFile)
                if (isApk) apkFile = target.directFile
            } else if (isApk && target.contentUri != null) {
                val dir = File(appContext.filesDir, "downloads").apply { mkdirs() }
                val out = File(dir, finalName)
                apkFile = out
                appContext.contentResolver.openInputStream(target.contentUri)?.use { inp ->
                    out.outputStream().use { itOut -> inp.copyTo(itOut) }
                }
            }
        } catch (e: Exception) {
            target.cleanupOnError()
            deleteQuietly(apkFile)
            throw e
        }

        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        val elapsedSec = maxOf(0.1, (System.currentTimeMillis() - startMs) / 1000.0)
        val mbps = (downloaded / 1048576.0) / elapsedSec
        val doneJob = updateJobSnapshot(item) { cur ->
            cur.copy(
                state = TransferState.DONE,
                bytesDone = downloaded,
                totalBytes = maxOf(downloaded, totalBytes),
                speedMbps = mbps,
                statusText = "Saved $savedLabel (${fmtBytes(downloaded)})",
                savedLabel = savedLabel,
                sha256 = sha,
                apkFilePath = apkFile?.absolutePath,
            )
        }
        appendClientLog(appContext, "Saved $savedLabel (${fmtBytes(downloaded)})")
        notifyQueueState(appContext)
        emitCompletion(appContext, doneJob)
    }

    private fun runUpload(appContext: Context, item: InternalJob) {
        item.stagedLatch?.await()
        if (item.cancelled.get()) throw CancelledTransferException()
        item.stagingError?.let { throw IllegalStateException(it) }

        val snap = item.snapshot
        val tempFile = File(snap.stagedFilePath)
        if (!tempFile.exists()) {
            throw IllegalStateException("Staged upload file missing")
        }

        val safeName = snap.fileName
        val targetDir = snap.remoteDir
        val fileShareUrl = snap.fileShareUrl.ifBlank { "http://127.0.0.1:18894" }
        val total = tempFile.length()
        val startMs = System.currentTimeMillis()
        val dirQ = if (targetDir.isNotEmpty()) "&dir=" + Uri.encode(targetDir) else ""
        val lastUiUpdate = AtomicLong(0L)

        updateJobSnapshot(item) { cur ->
            cur.copy(
                totalBytes = total,
                statusText = "Uploading $safeName (${fmtBytes(total)})...",
            )
        }
        notifyQueueState(appContext)

        if (total <= CHUNK_SIZE) {
            val u = "$fileShareUrl/api/upload?name=" + Uri.encode(safeName) + dirQ
            var err: Exception? = null
            for (attempt in 0 until 4) {
                if (item.cancelled.get()) throw CancelledTransferException()
                try {
                    val conn = (URL(u).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 5000
                        readTimeout = 25000
                        setRequestProperty("Connection", "close")
                        setRequestProperty("Content-Length", total.toString())
                        doOutput = true
                        setFixedLengthStreamingMode(total)
                    }
                    conn.outputStream.use { out ->
                        tempFile.inputStream().use { inp -> inp.copyTo(out) }
                    }
                    verifyUploadResponse(conn)
                    err = null
                    break
                } catch (e: NonRetryableHttpException) {
                    throw e
                } catch (e: Exception) {
                    DebugLogManager.log(appContext, "transfer", "upload retry ${item.snapshot.fileName} attempt=${attempt + 1}: ${e.javaClass.simpleName}: ${e.message}")
                    checkLocalClientAuthError(appContext)?.let { throw NonRetryableHttpException(it) }
                    err = e
                    sleepCancellable(350L * (attempt + 1), item.cancelled)
                }
            }
            if (err != null) throw err
        } else {
            val uid = UUID.randomUUID().toString().replace("-", "").take(16)
            val chunks = mutableListOf<Pair<Long, Long>>()
            var off = 0L
            while (off < total) {
                val end = minOf(total, off + CHUNK_SIZE)
                chunks.add(off to end)
                off = end
            }
            val nextIdx = AtomicInteger(0)
            val sentBytes = AtomicLong(0L)
            val firstErr = AtomicReference<Exception?>(null)
            val pool = Executors.newFixedThreadPool(minOf(3, chunks.size))

            RandomAccessFile(tempFile, "r").channel.use { ch ->
                val tasks = (0 until minOf(3, chunks.size)).map {
                    pool.submit {
                        while (firstErr.get() == null && !item.cancelled.get()) {
                            val cIdx = nextIdx.getAndIncrement()
                            if (cIdx >= chunks.size) break
                            val (cStart, cEnd) = chunks[cIdx]
                            val len = (cEnd - cStart).toInt()
                            val data = ByteArray(len)
                            val bb = ByteBuffer.wrap(data)
                            var rPos = cStart
                            while (bb.hasRemaining()) {
                                val n = ch.read(bb, rPos)
                                if (n <= 0) break
                                rPos += n
                            }
                            val chunkUrl = "$fileShareUrl/api/upload?name=" + Uri.encode(safeName) + dirQ +
                                "&uploadId=$uid&offset=$cStart&final=0"
                            var err: Exception? = null
                            for (attempt in 0 until 6) {
                                if (item.cancelled.get()) {
                                    err = CancelledTransferException()
                                    break
                                }
                                try {
                                    val c = (URL(chunkUrl).openConnection() as HttpURLConnection).apply {
                                        requestMethod = "POST"
                                        connectTimeout = 5000
                                        readTimeout = 25000
                                        setRequestProperty("Connection", "close")
                                        doOutput = true
                                        setFixedLengthStreamingMode(len)
                                    }
                                    c.outputStream.use { it.write(data) }
                                    verifyUploadResponse(c)
                                    err = null
                                    break
                                } catch (e: NonRetryableHttpException) {
                                    err = e
                                    break
                                } catch (e: Exception) {
                                    DebugLogManager.log(appContext, "transfer", "upload chunk retry ${item.snapshot.fileName} attempt=${attempt + 1}: ${e.javaClass.simpleName}: ${e.message}")
                                    val authErr = checkLocalClientAuthError(appContext)
                                    if (authErr != null) {
                                        err = NonRetryableHttpException(authErr)
                                        break
                                    }
                                    err = e
                                    sleepCancellable(400L * (attempt + 1), item.cancelled)
                                }
                            }
                            if (err != null) {
                                firstErr.compareAndSet(null, err)
                                break
                            }
                            val cur = sentBytes.addAndGet(len.toLong())
                            emitProgressThrottled(
                                appContext = appContext,
                                item = item,
                                lastUpdate = lastUiUpdate,
                                done = cur,
                                total = total,
                                startMs = startMs,
                                labelPrefix = "Uploading $safeName (3ch)",
                            )
                        }
                    }
                }
                pool.shutdown()
                tasks.forEach { it.get() }
            }
            if (item.cancelled.get()) throw CancelledTransferException()
            firstErr.get()?.let { throw it }

            val finalUrl = "$fileShareUrl/api/upload?name=" + Uri.encode(safeName) + dirQ +
                "&uploadId=$uid&offset=$total&final=1"
            var finErr: Exception? = null
            for (attempt in 0 until 4) {
                if (item.cancelled.get()) throw CancelledTransferException()
                try {
                    val c = (URL(finalUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 5000
                        readTimeout = 30000
                        setRequestProperty("Connection", "close")
                        doOutput = true
                        setFixedLengthStreamingMode(0)
                    }
                    c.outputStream.use {}
                    verifyUploadResponse(c)
                    finErr = null
                    break
                } catch (e: NonRetryableHttpException) {
                    throw e
                } catch (e: Exception) {
                    DebugLogManager.log(appContext, "transfer", "upload final retry ${item.snapshot.fileName} attempt=${attempt + 1}: ${e.javaClass.simpleName}: ${e.message}")
                    checkLocalClientAuthError(appContext)?.let { throw NonRetryableHttpException(it) }
                    finErr = e
                    sleepCancellable(400L * (attempt + 1), item.cancelled)
                }
            }
            if (finErr != null) throw finErr
        }

        // Only delete cache staging temp files; never delete user-owned ALL_FILES sources.
        if (item.isTempStaged) {
            deleteQuietly(tempFile)
        }
        val elapsedSec = maxOf(0.1, (System.currentTimeMillis() - startMs) / 1000.0)
        val mbps = (total / 1048576.0) / elapsedSec
        val destLabel = if (targetDir.isEmpty()) "/$safeName" else "/$targetDir/$safeName"
        val doneJob = updateJobSnapshot(item) { cur ->
            cur.copy(
                state = TransferState.DONE,
                bytesDone = total,
                totalBytes = total,
                speedMbps = mbps,
                statusText = "Uploaded $destLabel (${fmtBytes(total)})",
                savedLabel = destLabel,
            )
        }
        appendClientLog(appContext, "Uploaded $safeName (${fmtBytes(total)}) to /${targetDir}")
        notifyQueueState(appContext)
        emitCompletion(appContext, doneJob)
    }

    private fun emitProgressThrottled(
        appContext: Context,
        item: InternalJob,
        lastUpdate: AtomicLong,
        done: Long,
        total: Long,
        startMs: Long,
        labelPrefix: String,
    ) {
        val now = System.currentTimeMillis()
        val prev = lastUpdate.get()
        if (now - prev < 250L && (total <= 0L || done < total)) return
        if (!lastUpdate.compareAndSet(prev, now)) return

        val elapsedSec = maxOf(0.1, (now - startMs) / 1000.0)
        val mbps = (done / 1048576.0) / elapsedSec
        val speedStr = String.format(Locale.US, "%.1f", mbps)
        val text = if (total > 0L) {
            val pct = ((done * 100L) / total).toInt().coerceIn(0, 99)
            "$labelPrefix: $pct% (${fmtBytes(done)} / ${fmtBytes(total)}) • $speedStr MB/s"
        } else {
            "$labelPrefix: ${fmtBytes(done)} • $speedStr MB/s"
        }
        updateJobSnapshot(item) { cur ->
            if (cur.state == TransferState.RUNNING) {
                cur.copy(
                    bytesDone = done,
                    totalBytes = total,
                    speedMbps = mbps,
                    statusText = text,
                )
            } else {
                cur
            }
        }
        notifyQueueState(appContext)
    }

    private fun updateJobSnapshot(
        item: InternalJob,
        transform: (TransferJob) -> TransferJob,
    ): TransferJob {
        synchronized(lock) {
            val updated = transform(item.snapshot)
            item.snapshot = updated
            return updated
        }
    }

    private fun notifyQueueState(appContext: Context) {
        val (snapshotList, active, queued) = synchronized(lock) {
            val list = jobs.map { it.snapshot }
            val run = list.firstOrNull { it.state == TransferState.RUNNING }
            val qCount = list.count { it.state == TransferState.QUEUED }
            Triple(list, run, qCount)
        }
        BeamService.updateTransferNotification(appContext, active, queued)
        mainHandler.post {
            for (listener in listeners) {
                listener.onQueueUpdated(snapshotList, active)
            }
        }
    }

    private fun emitCompletion(appContext: Context, job: TransferJob) {
        BeamService.notifyTransferFinished(appContext, job)
        mainHandler.post {
            for (listener in listeners) {
                listener.onTransferCompleted(job)
            }
        }
    }

    private fun deriveDownloadName(urlStr: String): String {
        val parsedUri = Uri.parse(urlStr)
        val rawPath = parsedUri.getQueryParameter("path")?.trim('/')?.substringAfterLast('/')
        val isZip = urlStr.contains("/api/download-zip")
        val fallback = if (isZip) "beam-share.zip" else "beam-download.bin"
        val rawName = if (!rawPath.isNullOrBlank()) {
            if (isZip) "$rawPath.zip" else rawPath
        } else {
            fallback
        }
        return sanitizeDownloadFileName(rawName, fallback)
    }

    private fun sanitizeDownloadFileName(raw: String, fallback: String): String {
        val cleaned = raw
            .replace(Regex("[\\x00-\\x1f<>:\"/\\\\|?*]"), "_")
            .trim()
            .trimStart('.')
            .trim()
        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return fallback
        if (cleaned.toByteArray(Charsets.UTF_8).size <= 200) return cleaned
        val dot = cleaned.lastIndexOf('.')
        if (dot > 0) {
            val ext = cleaned.substring(dot)
            val extBytes = ext.toByteArray(Charsets.UTF_8).size
            if (extBytes in 1..16) {
                val stemMax = (200 - extBytes).coerceAtLeast(16)
                val truncatedStem = truncateUtf8(cleaned.substring(0, dot), stemMax)
                if (truncatedStem.isNotEmpty()) return truncatedStem + ext
            }
        }
        return truncateUtf8(cleaned, 200).ifBlank { fallback }
    }

    private fun truncateUtf8(s: String, maxBytes: Int): String {
        if (maxBytes <= 0 || s.isEmpty()) return ""
        if (s.toByteArray(Charsets.UTF_8).size <= maxBytes) return s
        val sb = StringBuilder()
        var bytes = 0
        var i = 0
        while (i < s.length) {
            val cp = Character.codePointAt(s, i)
            val count = Character.charCount(cp)
            val slice = s.substring(i, i + count)
            val sliceBytes = slice.toByteArray(Charsets.UTF_8).size
            if (bytes + sliceBytes > maxBytes) break
            sb.append(slice)
            bytes += sliceBytes
            i += count
        }
        return sb.toString().trimEnd()
    }

    private fun buildDavFallbackUrl(urlStr: String): String? {
        val parsed = Uri.parse(urlStr)
        if (parsed.path != "/api/download") return null
        val rel = parsed.getQueryParameter("path")?.trim('/') ?: return null
        if (rel.isBlank()) return null
        val segs = rel.split('/').filter { it.isNotEmpty() }
        if (segs.isEmpty() || segs.any { it == "." || it == ".." }) return null
        val scheme = parsed.scheme ?: return null
        val auth = parsed.encodedAuthority ?: return null
        val encodedSegs = segs.joinToString("/") { Uri.encode(it) }
        return "$scheme://$auth/dav/$encodedSegs"
    }

    private fun readHttpErrorDetail(conn: HttpURLConnection): String {
        return try {
            val raw = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty().trim()
            if (raw.isEmpty()) return ""
            val parsedErr = try {
                JSONObject(raw).optString("error", "")
            } catch (_: Exception) {
                ""
            }
            (parsedErr.ifBlank { raw }).take(160)
        } catch (_: Exception) {
            ""
        }
    }

    private fun resolveUriDisplayName(context: Context, uri: Uri, index: Int): String {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val n = c.getString(idx)
                        if (!n.isNullOrBlank()) return n
                    }
                }
            }
        } catch (_: Exception) {}
        return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "upload_${index + 1}.bin"
    }

    private fun cleanupOrphanTempFiles(appContext: Context) {
        if (cleanedOrphans) return
        synchronized(lock) {
            if (cleanedOrphans || jobs.isNotEmpty()) return
            cleanedOrphans = true
        }
        try {
            File(appContext.cacheDir, "transfer-queue").listFiles()?.forEach { deleteQuietly(it) }
            appContext.cacheDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("dl-") && f.name.endsWith(".part")) deleteQuietly(f)
                if (f.name.startsWith("up-") && f.name.endsWith(".tmp")) deleteQuietly(f)
            }
        } catch (_: Exception) {}
    }

    private fun sleepCancellable(ms: Long, cancelled: AtomicBoolean) {
        var rem = ms
        while (rem > 0L && !cancelled.get()) {
            val step = minOf(rem, 100L)
            Thread.sleep(step)
            rem -= step
        }
    }

    private fun deleteQuietly(f: File?) {
        if (f != null && f.exists()) {
            try {
                f.delete()
            } catch (_: Exception) {}
        }
    }

    private fun verifyUploadResponse(conn: HttpURLConnection) {
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val resp = stream?.bufferedReader()?.readText().orEmpty()
        val j = try {
            JSONObject(resp)
        } catch (_: Exception) {
            JSONObject()
        }
        if (code in 200..299 && j.optBoolean("ok")) return

        val rawErr = j.optString("error", "HTTP $code")
        val friendly = when (rawErr) {
            "FILE_TOO_LARGE" -> "File exceeds server limit (FILE_TOO_LARGE)"
            "DAILY_QUOTA_EXCEEDED" -> "Server daily upload quota exceeded"
            "INBOX_DISABLED" -> "Server upload is disabled (Read-Only)"
            else -> rawErr
        }
        if (code in 400..499) {
            throw NonRetryableHttpException(friendly)
        }
        throw IllegalStateException(friendly)
    }

    private fun fetchLocalAuthErrorOnce(appContext: Context): String? {
        return try {
            val rt = File(appContext.filesDir, ".p2pbeam/android-runtime.json")
            val token = if (rt.exists()) {
                try {
                    JSONObject(rt.readText()).optString("token", "")
                } catch (_: Exception) {
                    ""
                }
            } else {
                ""
            }
            val conn = (URL("http://127.0.0.1:18888/api/status").openConnection() as HttpURLConnection).apply {
                connectTimeout = 1500
                readTimeout = 1500
                setRequestProperty("Connection", "close")
                if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer $token")
            }
            val code = conn.responseCode
            if (code !in 200..299) return null
            val body = conn.inputStream?.bufferedReader()?.readText().orEmpty()
            val ae = JSONObject(body).optJSONObject("authError") ?: return null
            val title = ae.optString("title", "Access Declined")
            val message = ae.optString("message", "Server rejected this device")
            "$title: $message"
        } catch (_: Exception) {
            null
        }
    }

    private fun checkLocalClientAuthError(appContext: Context): String? {
        fetchLocalAuthErrorOnce(appContext)?.let { return it }
        try {
            Thread.sleep(150L)
        } catch (_: InterruptedException) {
            return null
        }
        return fetchLocalAuthErrorOnce(appContext)
    }

    private class CancelledTransferException : RuntimeException("Cancelled")

    private class NonRetryableHttpException(message: String) : RuntimeException(message)
}
