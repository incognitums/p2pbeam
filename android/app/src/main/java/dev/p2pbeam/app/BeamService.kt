package dev.p2pbeam.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.media.session.MediaSession
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

class BeamService : Service() {

    companion object {
        private const val CHANNEL_ID = "p2pbeam_channel"
        private const val MEDIA_CHANNEL_ID = "p2pbeam_media_channel"
        private const val DONE_CHANNEL_ID = "p2pbeam_done_channel"
        private const val NOTIF_ID = 1001
        private const val MEDIA_NOTIF_ID = 1002
        private const val DONE_NOTIF_BASE = 1010
        private const val ACTION_STOP = "dev.p2pbeam.app.STOP"
        private const val ACTION_STOP_SHARE = "dev.p2pbeam.app.STOP_SHARE"
        private const val ACTION_CANCEL_TRANSFER = "dev.p2pbeam.app.CANCEL_TRANSFER"
        private const val ACTION_AUDIO_PREV = "dev.p2pbeam.app.AUDIO_PREV"
        private const val ACTION_AUDIO_TOGGLE = "dev.p2pbeam.app.AUDIO_TOGGLE"
        private const val ACTION_AUDIO_NEXT = "dev.p2pbeam.app.AUDIO_NEXT"
        private const val ACTION_AUDIO_STOP = "dev.p2pbeam.app.AUDIO_STOP"
        private const val WAKELOCK_RENEW_MS = 45 * 60 * 1000L
        const val EXTRA_OPEN_QUEUE = "open_queue"
        const val EXTRA_OPEN_AUDIO = "open_audio"

        @Volatile
        private var instance: BeamService? = null

        @Volatile
        private var wantTransferLocks = false

        @Volatile
        private var wantShareLocks = false

        @Volatile
        private var wantSessionLocks = false

        @Volatile
        private var wantAudioLocks = false

        @Volatile
        private var activeSessionHost: String? = null

        @Volatile
        private var activeAudioTitle: String? = null

        @Volatile
        private var activeAudioSubtitle: String? = null

        @Volatile
        private var activeAudioPlaying = false

        @Volatile
        private var activeShareLabel: String? = null

        @Volatile
        private var activeShareExpiresAtMs: Long = 0L

        @Volatile
        private var activeShareTransfers: Int = 0

        private val doneSeq = AtomicInteger(0)

        private fun needsWakeLocks(): Boolean =
            wantTransferLocks || wantShareLocks || wantSessionLocks || wantAudioLocks

        fun ensureRunning(context: Context) {
            if (instance != null) return
            val appContext = context.applicationContext
            val intent = Intent(appContext, BeamService::class.java)
            ContextCompat.startForegroundService(appContext, intent)
        }

        fun setTransferLocks(context: Context, active: Boolean) {
            wantTransferLocks = active
            if (active) {
                ensureRunning(context)
            }
            instance?.applyTransferLockState(needsWakeLocks())
        }

        fun setSessionState(context: Context, connected: Boolean, hostName: String? = null) {
            val appContext = context.applicationContext
            wantSessionLocks = connected
            activeSessionHost = if (connected && !hostName.isNullOrBlank()) hostName else null
            if (connected) {
                ensureRunning(appContext)
            }
            instance?.let { svc ->
                svc.applyTransferLockState(needsWakeLocks())
                updateTransferNotification(
                    appContext,
                    TransferManager.getActiveJob(),
                    TransferManager.getQueuedCount(),
                )
            }
        }

        fun setAudioState(
            context: Context,
            active: Boolean,
            title: String? = null,
            subtitle: String? = null,
            isPlaying: Boolean = false,
        ) {
            val appContext = context.applicationContext
            wantAudioLocks = active && !title.isNullOrBlank()
            activeAudioTitle = if (wantAudioLocks) title else null
            activeAudioSubtitle = if (wantAudioLocks) subtitle else null
            activeAudioPlaying = wantAudioLocks && isPlaying
            if (wantAudioLocks) {
                ensureRunning(appContext)
            }
            instance?.let { svc ->
                svc.applyTransferLockState(needsWakeLocks())
                updateTransferNotification(
                    appContext,
                    TransferManager.getActiveJob(),
                    TransferManager.getQueuedCount(),
                )
            }
        }

        fun setShareState(
            context: Context,
            active: Boolean,
            label: String?,
            expiresAtMs: Long = 0L,
            transferCount: Int = 0,
        ) {
            val appContext = context.applicationContext
            wantShareLocks = active
            activeShareLabel = if (active && !label.isNullOrBlank()) label else null
            activeShareExpiresAtMs = if (active && expiresAtMs > 0L) expiresAtMs else 0L
            activeShareTransfers = if (active) transferCount.coerceAtLeast(0) else 0
            if (active) {
                ensureRunning(appContext)
            }
            instance?.let { svc ->
                svc.scheduleShareExpiryCheck(active, activeShareExpiresAtMs)
                svc.applyTransferLockState(needsWakeLocks())
                updateTransferNotification(
                    appContext,
                    TransferManager.getActiveJob(),
                    TransferManager.getQueuedCount(),
                )
            }
        }

        private fun stopLocalShareAsync(context: Context) {
            val rtFile = File(context.applicationContext.filesDir, ".p2pbeam/android-runtime.json")
            Thread {
                try {
                    if (!rtFile.exists()) return@Thread
                    val rt = JSONObject(rtFile.readText())
                    val port = rt.optInt("port", 18888)
                    val tok = rt.optString("token", "")
                    val conn = (URL("http://127.0.0.1:$port/api/share/stop").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 1500
                        readTimeout = 1500
                        setRequestProperty("Content-Type", "application/json")
                        if (tok.isNotBlank()) setRequestProperty("Authorization", "Bearer $tok")
                        doOutput = true
                        outputStream.use { it.write("{}".toByteArray(Charsets.UTF_8)) }
                    }
                    conn.responseCode
                    conn.disconnect()
                } catch (_: Exception) {
                }
            }.apply {
                isDaemon = true
                start()
            }
        }

        fun updateTransferNotification(
            context: Context,
            activeJob: TransferJob?,
            queuedCount: Int,
        ) {
            if (instance == null) return
            val appContext = context.applicationContext
            createChannels(appContext)
            val notif = buildOngoingNotification(appContext, activeJob, queuedCount)
            try {
                val nm = appContext.getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIF_ID, notif)
                syncSeparateMediaNotification(appContext, nm, activeJob)
            } catch (_: SecurityException) {}
        }

        private fun syncSeparateMediaNotification(
            context: Context,
            nm: NotificationManager?,
            activeJob: TransferJob?,
        ) {
            if (nm == null) return
            if (activeAudioTitle != null && (activeJob != null || activeShareLabel != null)) {
                nm.notify(MEDIA_NOTIF_ID, buildMediaNotification(context))
            } else {
                nm.cancel(MEDIA_NOTIF_ID)
            }
        }

        private fun cancelSeparateMediaNotification(context: Context) {
            try {
                context.applicationContext.getSystemService(NotificationManager::class.java)
                    ?.cancel(MEDIA_NOTIF_ID)
            } catch (_: Exception) {}
        }

        fun notifyTransferFinished(context: Context, job: TransferJob) {
            if (job.state != TransferState.DONE && job.state != TransferState.FAILED) return
            val appContext = context.applicationContext
            createChannels(appContext)

            val isDone = job.state == TransferState.DONE
            val isDownload = job.direction == TransferDirection.DOWNLOAD
            val title = when {
                isDone && isDownload -> "Download complete"
                isDone -> "Upload complete"
                isDownload -> "Download failed"
                else -> "Upload failed"
            }
            val text = if (isDone) {
                "${job.fileName} (${TransferManager.fmtBytes(job.bytesDone)})"
            } else {
                "${job.fileName}: ${job.errorMessage ?: "Transfer failed"}"
            }
            val icon = when {
                !isDone -> android.R.drawable.stat_notify_error
                isDownload -> android.R.drawable.stat_sys_download_done
                else -> android.R.drawable.stat_sys_upload_done
            }

            val notif = NotificationCompat.Builder(appContext, DONE_CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(icon)
                .setAutoCancel(true)
                .setContentIntent(tapMainIntent(appContext, openQueue = true))
                .build()

            val id = DONE_NOTIF_BASE + (doneSeq.incrementAndGet() % 20)
            try {
                val nm = appContext.getSystemService(NotificationManager::class.java)
                nm?.notify(id, notif)
            } catch (_: SecurityException) {}
        }

        private fun createChannels(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                val ongoing = NotificationChannel(
                    CHANNEL_ID,
                    "p2pbeam Tunnel & Transfers",
                    NotificationManager.IMPORTANCE_LOW,
                )
                val media = NotificationChannel(
                    MEDIA_CHANNEL_ID,
                    "p2pbeam Audio Player",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    setShowBadge(false)
                }
                val done = NotificationChannel(
                    DONE_CHANNEL_ID,
                    "p2pbeam Transfer Alerts",
                    NotificationManager.IMPORTANCE_DEFAULT,
                )
                nm.createNotificationChannel(ongoing)
                nm.createNotificationChannel(media)
                nm.createNotificationChannel(done)
            }
        }

        private fun tapMainIntent(
            context: Context,
            openQueue: Boolean,
            openAudio: Boolean = false,
        ): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_QUEUE, openQueue)
                if (openAudio) putExtra(EXTRA_OPEN_AUDIO, true)
            }
            val reqCode = when {
                openAudio -> 13
                openQueue -> 12
                else -> 11
            }
            return PendingIntent.getActivity(
                context,
                reqCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun audioActionIntent(context: Context, reqCode: Int, action: String): PendingIntent {
            return PendingIntent.getService(
                context,
                reqCode,
                Intent(context, BeamService::class.java).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun buildMediaNotification(context: Context): Notification {
            val toggleIcon = if (activeAudioPlaying) {
                android.R.drawable.ic_media_pause
            } else {
                android.R.drawable.ic_media_play
            }
            val toggleLabel = if (activeAudioPlaying) "Pause" else "Play"
            val prevAction = Notification.Action.Builder(
                Icon.createWithResource(context, android.R.drawable.ic_media_previous),
                "Previous",
                audioActionIntent(context, 3, ACTION_AUDIO_PREV),
            ).build()
            val toggleAction = Notification.Action.Builder(
                Icon.createWithResource(context, toggleIcon),
                toggleLabel,
                audioActionIntent(context, 4, ACTION_AUDIO_TOGGLE),
            ).build()
            val nextAction = Notification.Action.Builder(
                Icon.createWithResource(context, android.R.drawable.ic_media_next),
                "Next",
                audioActionIntent(context, 5, ACTION_AUDIO_NEXT),
            ).build()

            val style = Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2)
            val tok: MediaSession.Token? = AudioPlayerManager.getMediaSessionToken()
            if (tok != null) {
                style.setMediaSession(tok)
            }

            val builder = Notification.Builder(context, MEDIA_CHANNEL_ID)
                .setContentTitle(activeAudioTitle ?: "p2pbeam Audio")
                .setContentText(activeAudioSubtitle ?: "Audio player")
                .setSmallIcon(toggleIcon)
                .setOngoing(activeAudioPlaying)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setContentIntent(tapMainIntent(context, openQueue = false, openAudio = true))
                .addAction(prevAction)
                .addAction(toggleAction)
                .addAction(nextAction)
                .setStyle(style)
            AudioPlayerManager.getCurrentArtwork()?.let { builder.setLargeIcon(it) }
            return builder.build()
        }

        private fun buildOngoingNotification(
            context: Context,
            activeJob: TransferJob?,
            queuedCount: Int,
        ): Notification {
            val stopIntent = PendingIntent.getService(
                context,
                0,
                Intent(context, BeamService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(tapMainIntent(context, openQueue = false))

            if (activeJob != null) {
                val verb = if (activeJob.direction == TransferDirection.DOWNLOAD) {
                    "Downloading"
                } else {
                    "Uploading"
                }
                val title = if (queuedCount > 0) {
                    "$verb ${activeJob.fileName} (+$queuedCount queued)"
                } else {
                    "$verb ${activeJob.fileName}"
                }
                val indeterminate = activeJob.totalBytes <= 0L || activeJob.bytesDone == 0L
                val cancelIntent = PendingIntent.getService(
                    context,
                    1,
                    Intent(context, BeamService::class.java).setAction(ACTION_CANCEL_TRANSFER),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val icon = if (activeJob.direction == TransferDirection.DOWNLOAD) {
                    android.R.drawable.stat_sys_download
                } else {
                    android.R.drawable.stat_sys_upload
                }
                builder
                    .setContentTitle(title)
                    .setContentText(activeJob.statusText)
                    .setSmallIcon(icon)
                    .setProgress(100, activeJob.progressPercent(), indeterminate)
                    .addAction(android.R.drawable.ic_delete, "Cancel", cancelIntent)
                    .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            } else if (activeShareLabel != null) {
                val stopShareIntent = PendingIntent.getService(
                    context,
                    2,
                    Intent(context, BeamService::class.java).setAction(ACTION_STOP_SHARE),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val rem = AuthGuardUi.formatRemainingTime(activeShareExpiresAtMs)
                val parts = mutableListOf("Sharing ${activeShareLabel}")
                if (activeShareTransfers > 0) parts.add("$activeShareTransfers transfer(s)")
                if (rem.isNotBlank()) parts.add(rem)
                parts.add("Background ready")
                builder
                    .setContentTitle("Sharing over P2P (Air-Drive)")
                    .setContentText(parts.joinToString(" · "))
                    .setSmallIcon(android.R.drawable.stat_sys_upload)
                    .setProgress(0, 0, false)
                    .addAction(android.R.drawable.ic_media_pause, "Stop Share", stopShareIntent)
                    .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop All", stopIntent)
            } else if (activeAudioTitle != null) {
                return buildMediaNotification(context)
            } else {
                val host = activeSessionHost
                val idleText = when {
                    queuedCount > 0 -> "$queuedCount transfer(s) waiting in queue"
                    host != null -> "Connected to $host · Background keep-alive"
                    else -> "Loopback P2P tunnel & file share running"
                }
                builder
                    .setContentTitle("p2pbeam active")
                    .setContentText(idleText)
                    .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                    .setProgress(0, 0, false)
                    .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            }
            return builder.build()
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val renewHandler = Handler(Looper.getMainLooper())
    private val wakeRenewRunnable = object : Runnable {
        override fun run() {
            if (needsWakeLocks()) {
                try { wakeLock?.acquire(2 * 60 * 60 * 1000L) } catch (_: Exception) {}
                renewHandler.postDelayed(this, WAKELOCK_RENEW_MS)
            }
        }
    }
    private val shareExpiryRunnable = Runnable {
        if (wantShareLocks && activeShareExpiresAtMs > 0L && System.currentTimeMillis() >= activeShareExpiresAtMs) {
            wantShareLocks = false
            activeShareLabel = null
            activeShareExpiresAtMs = 0L
            activeShareTransfers = 0
            applyTransferLockState(needsWakeLocks())
            updateTransferNotification(
                applicationContext,
                TransferManager.getActiveJob(),
                TransferManager.getQueuedCount(),
            )
        }
    }

    private fun scheduleShareExpiryCheck(active: Boolean, expiresAtMs: Long) {
        renewHandler.removeCallbacks(shareExpiryRunnable)
        if (active && expiresAtMs > 0L) {
            val delayMs = (expiresAtMs - System.currentTimeMillis()).coerceAtLeast(0L) + 1500L
            renewHandler.postDelayed(shareExpiryRunnable, delayMs)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannels(applicationContext)

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "p2pbeam:tunnel").apply {
            setReferenceCounted(false)
        }

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wm.createWifiLock(lockMode, "p2pbeam:wifi").apply {
            setReferenceCounted(false)
        }

        if (needsWakeLocks()) {
            applyTransferLockState(true)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            renewHandler.removeCallbacks(shareExpiryRunnable)
            wantShareLocks = false
            wantSessionLocks = false
            wantAudioLocks = false
            activeSessionHost = null
            activeAudioTitle = null
            activeAudioSubtitle = null
            activeAudioPlaying = false
            activeShareLabel = null
            activeShareExpiresAtMs = 0L
            activeShareTransfers = 0
            wantTransferLocks = false
            AudioPlayerManager.stop(applicationContext)
            PcAudioReceiver.stop(applicationContext)
            cancelSeparateMediaNotification(applicationContext)
            stopLocalShareAsync(applicationContext)
            TransferManager.cancelAll(applicationContext)
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_AUDIO_PREV -> AudioPlayerManager.previous(applicationContext)
            ACTION_AUDIO_TOGGLE -> {
                if (PcAudioReceiver.getState().isActive) {
                    PcAudioReceiver.stop(applicationContext)
                } else {
                    AudioPlayerManager.togglePlayPause(applicationContext)
                }
            }
            ACTION_AUDIO_NEXT -> AudioPlayerManager.next(applicationContext)
            ACTION_AUDIO_STOP -> {
                AudioPlayerManager.stop(applicationContext)
                if (PcAudioReceiver.getState().isActive) {
                    PcAudioReceiver.stop(applicationContext)
                }
            }
        }

        if (intent?.action == ACTION_STOP_SHARE) {
            renewHandler.removeCallbacks(shareExpiryRunnable)
            wantShareLocks = false
            activeShareLabel = null
            activeShareExpiresAtMs = 0L
            activeShareTransfers = 0
            stopLocalShareAsync(applicationContext)
            applyTransferLockState(needsWakeLocks())
            val activeJob = TransferManager.getActiveJob()
            val n = buildOngoingNotification(
                applicationContext,
                activeJob,
                TransferManager.getQueuedCount(),
            )
            startForeground(NOTIF_ID, n)
            val nm = applicationContext.getSystemService(NotificationManager::class.java)
            syncSeparateMediaNotification(applicationContext, nm, activeJob)
            return START_STICKY
        }

        if (intent?.action == ACTION_CANCEL_TRANSFER) {
            TransferManager.cancelActive(applicationContext)
        }

        val activeJob = TransferManager.getActiveJob()
        val notif = buildOngoingNotification(
            applicationContext,
            activeJob,
            TransferManager.getQueuedCount(),
        )
        startForeground(NOTIF_ID, notif)
        instance = this
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        syncSeparateMediaNotification(applicationContext, nm, activeJob)
        scheduleShareExpiryCheck(wantShareLocks, activeShareExpiresAtMs)
        if (needsWakeLocks()) {
            applyTransferLockState(true)
        }
        NodeRuntimeBridge.ensureStarted(applicationContext)
        return START_STICKY
    }

    override fun onDestroy() {
        renewHandler.removeCallbacks(wakeRenewRunnable)
        renewHandler.removeCallbacks(shareExpiryRunnable)
        if (instance == this) {
            instance = null
        }
        wifiLock?.let { if (it.isHeld) it.release() }
        wakeLock?.let { if (it.isHeld) it.release() }
        cancelSeparateMediaNotification(applicationContext)
        super.onDestroy()
    }

    override fun onTimeout(startId: Int) {
        renewHandler.removeCallbacks(shareExpiryRunnable)
        wantShareLocks = false
        wantSessionLocks = false
        wantAudioLocks = false
        wantTransferLocks = false
        activeSessionHost = null
        activeAudioTitle = null
        activeAudioSubtitle = null
        activeAudioPlaying = false
        activeShareLabel = null
        activeShareExpiresAtMs = 0L
        activeShareTransfers = 0
        applyTransferLockState(false)
        AudioPlayerManager.stop(applicationContext)
        cancelSeparateMediaNotification(applicationContext)
        stopLocalShareAsync(applicationContext)
        TransferManager.cancelAll(applicationContext)
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun applyTransferLockState(active: Boolean) {
        renewHandler.removeCallbacks(wakeRenewRunnable)
        if (active) {
            try { wakeLock?.acquire(2 * 60 * 60 * 1000L) } catch (_: Exception) {}
            wifiLock?.let { if (!it.isHeld) it.acquire() }
            renewHandler.postDelayed(wakeRenewRunnable, WAKELOCK_RENEW_MS)
        } else {
            wifiLock?.let { if (it.isHeld) it.release() }
            wakeLock?.let { if (it.isHeld) it.release() }
        }
    }
}
