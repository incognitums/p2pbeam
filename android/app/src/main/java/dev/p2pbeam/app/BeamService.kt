package dev.p2pbeam.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicInteger

class BeamService : Service() {

    companion object {
        private const val CHANNEL_ID = "p2pbeam_channel"
        private const val DONE_CHANNEL_ID = "p2pbeam_done_channel"
        private const val NOTIF_ID = 1001
        private const val DONE_NOTIF_BASE = 1010
        private const val ACTION_STOP = "dev.p2pbeam.app.STOP"
        private const val ACTION_CANCEL_TRANSFER = "dev.p2pbeam.app.CANCEL_TRANSFER"
        const val EXTRA_OPEN_QUEUE = "open_queue"

        @Volatile
        private var instance: BeamService? = null

        @Volatile
        private var wantTransferLocks = false

        private val doneSeq = AtomicInteger(0)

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
            instance?.applyTransferLockState(active)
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
            } catch (_: SecurityException) {}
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
                val done = NotificationChannel(
                    DONE_CHANNEL_ID,
                    "p2pbeam Transfer Alerts",
                    NotificationManager.IMPORTANCE_DEFAULT,
                )
                nm.createNotificationChannel(ongoing)
                nm.createNotificationChannel(done)
            }
        }

        private fun tapMainIntent(context: Context, openQueue: Boolean): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_QUEUE, openQueue)
            }
            val reqCode = if (openQueue) 12 else 11
            return PendingIntent.getActivity(
                context,
                reqCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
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
            } else {
                val idleText = if (queuedCount > 0) {
                    "$queuedCount transfer(s) waiting in queue"
                } else {
                    "Loopback P2P tunnel & file share running"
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

    override fun onCreate() {
        super.onCreate()
        createChannels(applicationContext)

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "p2pbeam:tunnel").apply {
            setReferenceCounted(false)
            acquire(60 * 60 * 1000L)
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

        if (wantTransferLocks) {
            applyTransferLockState(true)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            TransferManager.cancelAll(applicationContext)
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_CANCEL_TRANSFER) {
            TransferManager.cancelActive(applicationContext)
        }

        val notif = buildOngoingNotification(
            applicationContext,
            TransferManager.getActiveJob(),
            TransferManager.getQueuedCount(),
        )
        startForeground(NOTIF_ID, notif)
        instance = this
        if (wantTransferLocks) {
            applyTransferLockState(true)
        }
        NodeRuntimeBridge.ensureStarted(applicationContext)
        return START_STICKY
    }

    override fun onDestroy() {
        if (instance == this) {
            instance = null
        }
        wifiLock?.let { if (it.isHeld) it.release() }
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun applyTransferLockState(active: Boolean) {
        if (active) {
            wakeLock?.acquire(2 * 60 * 60 * 1000L)
            wifiLock?.let { if (!it.isHeld) it.acquire() }
        } else {
            wifiLock?.let { if (it.isHeld) it.release() }
        }
    }
}
