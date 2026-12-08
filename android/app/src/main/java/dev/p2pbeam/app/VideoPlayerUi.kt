package dev.p2pbeam.app

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.util.Locale
import kotlin.math.abs

data class VideoItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val uri: Uri,
    val fallbackUri: Uri? = null,
    val isRemote: Boolean,
    val fileSize: Long = 0L,
    val downloadUrl: String? = null,
    val openExternalAction: (() -> Unit)? = null,
)

object VideoPlayerUi {

    private const val PREFS_POS = "p2pbeam_video_pos"
    private const val MAX_SAVED_POS = 150
    private const val TICK_MS = 400L
    private const val HIDE_OVERLAY_MS = 3500L
    private const val SKIP_MS = 10_000

    private fun dp(context: Context, v: Int): Int = FileViewUi.dp(context, v)

    private fun formatSpeed(speed: Float): String {
        return if (abs(speed - speed.toInt()) < 0.05f) {
            "${speed.toInt()}x"
        } else {
            String.format(Locale.US, "%.2gx", speed)
        }
    }

    private fun videoIconBtn(
        context: Context,
        drawableRes: Int,
        bgHex: String,
        sizeDp: Int,
        padDp: Int,
        onClick: () -> Unit,
    ): ImageView {
        val d = { v: Int -> dp(context, v) }
        val p = d(padDp)
        return ImageView(context).apply {
            setImageResource(drawableRes)
            setColorFilter(Color.WHITE)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(p, p, p, p)
            background = FileViewUi.ripplePill(bgHex, d(sizeDp / 2).toFloat())
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(d(sizeDp), d(sizeDp))
            setOnClickListener { onClick() }
        }
    }

    private fun videoTextPill(
        context: Context,
        label: String,
        bgHex: String = "#991E293B",
        widthDp: Int = 0,
        heightDp: Int = 38,
        padHDp: Int = 11,
        textSizeSp: Float = 13f,
        radiusDp: Int = 12,
        onClick: () -> Unit,
    ): TextView {
        val d = { v: Int -> dp(context, v) }
        return TextView(context).apply {
            text = label
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = null
            if (widthDp <= 0) setPadding(d(padHDp), 0, d(padHDp), 0)
            background = FileViewUi.ripplePill(bgHex, d(radiusDp).toFloat())
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                if (widthDp > 0) d(widthDp) else ViewGroup.LayoutParams.WRAP_CONTENT,
                d(heightDp),
            )
            setOnClickListener { onClick() }
        }
    }

    fun showPlayer(
        activity: Activity,
        items: List<VideoItem>,
        startIndex: Int,
        onSaveRemote: ((VideoItem) -> Unit)? = null,
    ) {
        if (items.isEmpty()) return
        if (AudioPlayerManager.getState().isPlaying) AudioPlayerManager.pause(activity)
        val d = { v: Int -> dp(activity, v) }
        val mainHandler = Handler(Looper.getMainLooper())

        var currentIndex = startIndex.coerceIn(0, items.lastIndex)
        var currentSpeed = 1.0f
        var controlsLocked = false
        var overlayVisible = true
        var isPrepared = false
        var triedFallback = false
        var preparedMp: MediaPlayer? = null
        var isSeeking = false
        var saveTicks = 0
        var dismissed = false

        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar)
        val rootStage = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        fun setSystemBarsVisible(show: Boolean) {
            try {
                val win = dialog.window ?: return
                val decor = win.peekDecorView() ?: return
                val ctrl = WindowCompat.getInsetsController(win, decor)
                ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                ctrl.isAppearanceLightStatusBars = false
                ctrl.isAppearanceLightNavigationBars = false
                if (show) {
                    ctrl.show(WindowInsetsCompat.Type.systemBars())
                } else {
                    ctrl.hide(WindowInsetsCompat.Type.systemBars())
                }
            } catch (_: Exception) {}
        }

        val videoView = VideoView(activity).apply {
            keepScreenOn = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
        }
        rootStage.addView(videoView)

        val loadingSpinner = ProgressBar(activity).apply {
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }
        rootStage.addView(loadingSpinner)

        val seekFeedbackTv = TextView(activity).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(d(16), d(9), d(16), d(9))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#B30F172A"))
                cornerRadius = d(20).toFloat()
            }
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ).apply { bottomMargin = d(96) }
        }
        rootStage.addView(seekFeedbackTv)

        val errorBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#E6090D16"))
            setPadding(d(24), d(24), d(24), d(24))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val errorTitleTv = TextView(activity).apply {
            text = "Playback Error"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, d(8))
        }
        val errorMsgTv = TextView(activity).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, d(18))
        }
        val errorBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val btnErrExternal = videoTextPill(activity, "↗ Open External", "#2563EB", padHDp = 14) {
            openExternal(activity, items[currentIndex])
        }
        val btnErrSave = videoTextPill(activity, "⬇ Save", "#16A34A", padHDp = 14) {
            onSaveRemote?.invoke(items[currentIndex])
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).leftMargin = d(8)
        }
        val btnErrClose = videoTextPill(activity, "✕ Close", "#1E293B", padHDp = 14) {
            dialog.dismiss()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).leftMargin = d(8)
        }
        errorBtnRow.addView(btnErrExternal)
        errorBtnRow.addView(btnErrSave)
        errorBtnRow.addView(btnErrClose)
        errorBox.addView(errorTitleTv)
        errorBox.addView(errorMsgTv)
        errorBox.addView(errorBtnRow)
        rootStage.addView(errorBox)

        // === CONTROLS OVERLAY ===
        val overlay = FrameLayout(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#B3090D16"))
            setPadding(d(12), d(10), d(12), d(10))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            )
        }
        val btnClose = videoTextPill(activity, "✕", "#1E293B", widthDp = 38, heightDp = 38, textSizeSp = 15f) {
            dialog.dismiss()
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(10), 0, d(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleTv = TextView(activity).apply {
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        val subtitleTv = TextView(activity).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(titleTv)
        titleCol.addView(subtitleTv)

        lateinit var btnLock: TextView
        lateinit var btnQueue: TextView
        lateinit var btnMore: TextView

        topBar.addView(btnClose)
        topBar.addView(titleCol)

        val centerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }
        val btnPrev = videoIconBtn(activity, android.R.drawable.ic_media_previous, "#991E293B", 46, 11, {})
        val btnBack10 = videoTextPill(activity, "-10s", "#991E293B", widthDp = 52, heightDp = 44, radiusDp = 22) {}
        val btnPlayPause = videoIconBtn(activity, android.R.drawable.ic_media_play, "#E62563EB", 64, 15, {})
        val btnFwd10 = videoTextPill(activity, "+10s", "#991E293B", widthDp = 52, heightDp = 44, radiusDp = 22) {}
        val btnNext = videoIconBtn(activity, android.R.drawable.ic_media_next, "#991E293B", 46, 11, {})

        fun gap(view: View, marginDp: Int) {
            (view.layoutParams as LinearLayout.LayoutParams).apply {
                leftMargin = d(marginDp)
                rightMargin = d(marginDp)
            }
        }
        gap(btnPrev, 6); gap(btnBack10, 6); gap(btnPlayPause, 8); gap(btnFwd10, 6); gap(btnNext, 6)
        if (items.size > 1) {
            centerRow.addView(btnPrev)
        }
        centerRow.addView(btnBack10)
        centerRow.addView(btnPlayPause)
        centerRow.addView(btnFwd10)
        if (items.size > 1) {
            centerRow.addView(btnNext)
        }

        val bottomBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#B3090D16"))
            setPadding(d(12), d(8), d(12), d(12))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            )
        }
        val posTv = TextView(activity).apply {
            text = "00:00"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        val seekBar = SeekBar(activity).apply {
            progressTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
            thumbTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#334155"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = d(8)
                marginEnd = d(8)
            }
        }
        val durTv = TextView(activity).apply {
            text = "00:00"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, d(8), 0)
        }
        val btnRotate = videoTextPill(activity, "⛶", "#1E293B", widthDp = 38, heightDp = 34, textSizeSp = 15f, radiusDp = 9) {}

        bottomBar.addView(posTv)
        bottomBar.addView(seekBar)
        bottomBar.addView(durTv)
        bottomBar.addView(btnRotate)

        overlay.addView(topBar)
        overlay.addView(centerRow)
        overlay.addView(bottomBar)
        rootStage.addView(overlay)

        val btnUnlock = videoTextPill(
            activity,
            "🔒 Tap to unlock",
            "#CC0F172A",
            heightDp = 38,
            padHDp = 14,
            textSizeSp = 12.5f,
            radiusDp = 19,
        ) {}.apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                d(38),
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { bottomMargin = d(28) }
        }
        rootStage.addView(btnUnlock)

        fun isPlayingSafe(): Boolean = try { isPrepared && videoView.isPlaying } catch (_: Exception) { false }

        val hideOverlayRunnable = Runnable {
            if (!dismissed && overlayVisible && isPlayingSafe()) {
                overlayVisible = false
                overlay.visibility = View.GONE
                setSystemBarsVisible(false)
            }
        }
        val hideUnlockRunnable = Runnable {
            btnUnlock.visibility = View.GONE
        }
        val hideFeedbackRunnable = Runnable {
            seekFeedbackTv.visibility = View.GONE
        }

        fun scheduleAutoHide() {
            mainHandler.removeCallbacks(hideOverlayRunnable)
            if (overlayVisible && !controlsLocked && isPlayingSafe()) {
                mainHandler.postDelayed(hideOverlayRunnable, HIDE_OVERLAY_MS)
            }
        }

        fun setOverlayShown(show: Boolean) {
            overlayVisible = show && !controlsLocked
            overlay.visibility = if (overlayVisible) View.VISIBLE else View.GONE
            if (overlayVisible) {
                setSystemBarsVisible(true)
                scheduleAutoHide()
            } else {
                setSystemBarsVisible(false)
                mainHandler.removeCallbacks(hideOverlayRunnable)
            }
        }

        fun showUnlockHint() {
            btnUnlock.visibility = View.VISIBLE
            mainHandler.removeCallbacks(hideUnlockRunnable)
            mainHandler.postDelayed(hideUnlockRunnable, 2500L)
        }

        fun saveCurPos() {
            if (!isPrepared) return
            val cur = items.getOrNull(currentIndex) ?: return
            val pos = try { videoView.currentPosition } catch (_: Exception) { 0 }
            val dur = try { videoView.duration } catch (_: Exception) { 0 }
            persistPosition(activity, cur.id, pos, dur)
        }

        fun updateHeaderText() {
            val item = items[currentIndex]
            titleTv.text = item.title
            val kindTag = if (item.isRemote) "Remote" else "Local"
            val speedTag = if (abs(currentSpeed - 1.0f) > 0.05f) " · ${formatSpeed(currentSpeed)}" else ""
            val countTag = if (items.size > 1) "${currentIndex + 1} / ${items.size} · " else ""
            subtitleTv.text = "$countTag$kindTag$speedTag"
        }

        fun updatePlayIcon() {
            val playing = isPlayingSafe()
            btnPlayPause.setImageResource(
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
            )
        }

        val tickRunnable = object : Runnable {
            override fun run() {
                if (dismissed) return
                if (isPrepared && !isSeeking) {
                    val pos = try { videoView.currentPosition.coerceAtLeast(0) } catch (_: Exception) { 0 }
                    val dur = try { videoView.duration.coerceAtLeast(0) } catch (_: Exception) { 0 }
                    seekBar.max = dur.coerceAtLeast(1)
                    seekBar.progress = pos.coerceIn(0, seekBar.max)
                    posTv.text = AudioPlayerManager.formatTimeMs(pos)
                    durTv.text = AudioPlayerManager.formatTimeMs(dur)
                    if (isPlayingSafe()) {
                        saveTicks++
                        if (saveTicks >= 12) {
                            saveTicks = 0
                            persistPosition(activity, items[currentIndex].id, pos, dur)
                        }
                    }
                }
                updatePlayIcon()
                mainHandler.postDelayed(this, TICK_MS)
            }
        }

        fun showSeekFeedback(text: String) {
            seekFeedbackTv.text = text
            seekFeedbackTv.visibility = View.VISIBLE
            mainHandler.removeCallbacks(hideFeedbackRunnable)
            mainHandler.postDelayed(hideFeedbackRunnable, 750L)
        }

        fun seekDelta(deltaMs: Int) {
            if (!isPrepared) return
            val pos = try { videoView.currentPosition } catch (_: Exception) { 0 }
            val dur = try { videoView.duration } catch (_: Exception) { 0 }
            val target = if (dur > 0) (pos + deltaMs).coerceIn(0, dur) else (pos + deltaMs).coerceAtLeast(0)
            try { videoView.seekTo(target) } catch (_: Exception) {}
            showSeekFeedback(if (deltaMs < 0) "⏪ -10s" else "⏩ +10s")
            scheduleAutoHide()
        }

        fun toggleRotation() {
            val isLand = activity.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            try {
                activity.requestedOrientation = if (isLand) {
                    ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                }
            } catch (_: Exception) {}
            scheduleAutoHide()
        }

        fun loadVideo(index: Int, useFallback: Boolean = false) {
            if (dismissed) return
            saveCurPos()
            currentIndex = index.coerceIn(0, items.lastIndex)
            val item = items[currentIndex]
            isPrepared = false
            preparedMp = null
            triedFallback = useFallback
            saveTicks = 0

            errorBox.visibility = View.GONE
            loadingSpinner.visibility = View.VISIBLE
            seekBar.progress = 0
            posTv.text = "00:00"
            durTv.text = "00:00"
            updateHeaderText()
            btnErrSave.visibility = if (item.isRemote && item.downloadUrl != null && onSaveRemote != null) {
                View.VISIBLE
            } else {
                View.GONE
            }

            val targetUri = if (useFallback && item.fallbackUri != null) item.fallbackUri else item.uri
            try {
                videoView.stopPlayback()
                videoView.setVideoURI(targetUri)
            } catch (e: Exception) {
                loadingSpinner.visibility = View.GONE
                errorTitleTv.text = "Cannot Load Video"
                errorMsgTv.text = e.message ?: "Unable to initialize video"
                errorBox.visibility = View.VISIBLE
            }
        }

        videoView.setOnPreparedListener { mp ->
            if (dismissed) return@setOnPreparedListener
            preparedMp = mp
            isPrepared = true
            loadingSpinner.visibility = View.GONE
            val dur = try { mp.duration.coerceAtLeast(0) } catch (_: Exception) { 0 }
            val saved = readSavedPosition(activity, items[currentIndex].id)
            if (saved in 5_000 until (dur - 10_000).coerceAtLeast(5_001)) {
                try { videoView.seekTo(saved) } catch (_: Exception) {}
            }
            try { videoView.start() } catch (_: Exception) {}
            if (abs(currentSpeed - 1.0f) > 0.05f) {
                applySpeed(mp, currentSpeed)
            }
            seekBar.max = dur.coerceAtLeast(1)
            durTv.text = AudioPlayerManager.formatTimeMs(dur)
            updatePlayIcon()
            scheduleAutoHide()
        }

        videoView.setOnCompletionListener {
            if (dismissed) return@setOnCompletionListener
            clearSavedPosition(activity, items[currentIndex].id)
            if (currentIndex + 1 < items.size) {
                loadVideo(currentIndex + 1)
            } else {
                updatePlayIcon()
                setOverlayShown(true)
            }
        }

        videoView.setOnErrorListener { _, what, extra ->
            if (dismissed) return@setOnErrorListener true
            val item = items[currentIndex]
            if (!triedFallback && item.fallbackUri != null && item.fallbackUri != item.uri) {
                loadVideo(currentIndex, useFallback = true)
                return@setOnErrorListener true
            }
            isPrepared = false
            loadingSpinner.visibility = View.GONE
            errorTitleTv.text = "Playback Error"
            errorMsgTv.text = "Android MediaPlayer cannot play this codec (code $what/$extra).\nOpen in VLC / MX Player or Save to device."
            errorBox.visibility = View.VISIBLE
            true
        }

        btnPrev.setOnClickListener {
            val prevIdx = if (currentIndex > 0) currentIndex - 1 else items.lastIndex
            loadVideo(prevIdx)
            scheduleAutoHide()
        }
        btnBack10.setOnClickListener { seekDelta(-SKIP_MS) }
        btnPlayPause.setOnClickListener {
            if (!isPrepared) return@setOnClickListener
            if (isPlayingSafe()) {
                try { videoView.pause() } catch (_: Exception) {}
                saveCurPos()
            } else {
                try { videoView.start() } catch (_: Exception) {}
                if (abs(currentSpeed - 1.0f) > 0.05f) {
                    applySpeed(preparedMp, currentSpeed)
                }
            }
            updatePlayIcon()
            scheduleAutoHide()
        }
        btnFwd10.setOnClickListener { seekDelta(SKIP_MS) }
        btnNext.setOnClickListener {
            val nextIdx = if (currentIndex + 1 < items.size) currentIndex + 1 else 0
            loadVideo(nextIdx)
            scheduleAutoHide()
        }
        btnRotate.setOnClickListener { toggleRotation() }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) posTv.text = AudioPlayerManager.formatTimeMs(progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {
                isSeeking = true
                mainHandler.removeCallbacks(hideOverlayRunnable)
            }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                isSeeking = false
                if (sb != null && isPrepared) {
                    try { videoView.seekTo(sb.progress) } catch (_: Exception) {}
                }
                scheduleAutoHide()
            }
        })

        btnLock = videoTextPill(activity, "🔓", "#1E293B", widthDp = 38, heightDp = 38, textSizeSp = 15f) {
            controlsLocked = true
            setOverlayShown(false)
            showUnlockHint()
        }
        btnQueue = videoTextPill(activity, "☰", "#1E293B", widthDp = 38, heightDp = 38, textSizeSp = 15f) {
            showVideoQueueSheet(activity, items, currentIndex) { selected ->
                loadVideo(selected)
                scheduleAutoHide()
            }
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).leftMargin = d(6)
        }
        btnMore = videoTextPill(activity, "⋮", "#1E293B", widthDp = 38, heightDp = 38, textSizeSp = 16f) {
            showMoreSheet(
                activity = activity,
                item = items[currentIndex],
                currentSpeed = currentSpeed,
                onPickSpeed = { newSpeed ->
                    currentSpeed = newSpeed
                    updateHeaderText()
                    if (isPlayingSafe()) {
                        applySpeed(preparedMp, newSpeed)
                    }
                    scheduleAutoHide()
                },
                onToggleRotate = { toggleRotation() },
                onLockControls = {
                    controlsLocked = true
                    setOverlayShown(false)
                    showUnlockHint()
                },
                onOpenExternal = { openExternal(activity, items[currentIndex]) },
                onSaveRemote = onSaveRemote,
            )
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).leftMargin = d(6)
        }

        topBar.addView(btnLock)
        if (items.size > 1) topBar.addView(btnQueue)
        topBar.addView(btnMore)

        btnUnlock.setOnClickListener {
            controlsLocked = false
            mainHandler.removeCallbacks(hideUnlockRunnable)
            btnUnlock.visibility = View.GONE
            setOverlayShown(true)
        }

        val detector = GestureDetector(
            activity,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (controlsLocked) {
                        if (btnUnlock.visibility == View.VISIBLE) {
                            btnUnlock.visibility = View.GONE
                        } else {
                            showUnlockHint()
                        }
                    } else {
                        setOverlayShown(!overlayVisible)
                    }
                    return true
                }
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (controlsLocked || !isPrepared) return true
                    val isLeft = e.x < rootStage.width / 2f
                    seekDelta(if (isLeft) -SKIP_MS else SKIP_MS)
                    return true
                }
            },
        )
        rootStage.setOnTouchListener { v, ev ->
            if (ev.action == MotionEvent.ACTION_UP) v.performClick()
            detector.onTouchEvent(ev)
        }

        ViewCompat.setOnApplyWindowInsetsListener(overlay) { _, insets ->
            val topCutout = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val nav = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            topBar.setPadding(d(12) + topCutout.left, d(10) + topCutout.top, d(12) + topCutout.right, d(10))
            bottomBar.setPadding(d(12) + nav.left, d(8), d(12) + nav.right, d(12) + nav.bottom)
            insets
        }

        dialog.setOnDismissListener {
            dismissed = true
            saveCurPos()
            mainHandler.removeCallbacksAndMessages(null)
            try { videoView.stopPlayback() } catch (_: Exception) {}
            try { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED } catch (_: Exception) {}
            setSystemBarsVisible(true)
        }

        dialog.setContentView(rootStage)
        FileViewUi.configureDarkFullscreenDialog(dialog, Color.BLACK)
        dialog.show()
        FileViewUi.finalizeDarkFullscreenDialog(dialog)
        ViewCompat.requestApplyInsets(overlay)
        setSystemBarsVisible(true)
        loadVideo(currentIndex)
        mainHandler.postDelayed(tickRunnable, TICK_MS)
    }

    private fun showMoreSheet(
        activity: Activity,
        item: VideoItem,
        currentSpeed: Float,
        onPickSpeed: (Float) -> Unit,
        onToggleRotate: () -> Unit,
        onLockControls: () -> Unit,
        onOpenExternal: () -> Unit,
        onSaveRemote: ((VideoItem) -> Unit)?,
    ) {
        val actions = mutableListOf(
            SheetAction(
                icon = "⏩",
                title = "Playback Speed (${formatSpeed(currentSpeed)})",
                subtitle = "Choose 0.75x – 2x",
                onClick = { showSpeedSheet(activity, currentSpeed, onPickSpeed) },
            ),
            SheetAction(
                icon = "⛶",
                title = "Rotate Landscape / Portrait",
                subtitle = "Switch screen orientation",
                onClick = onToggleRotate,
            ),
            SheetAction(
                icon = "🔒",
                title = "Lock Screen Controls",
                subtitle = "Prevent accidental touches while watching",
                onClick = onLockControls,
            ),
            SheetAction(
                icon = "↗",
                title = "Open in External App",
                subtitle = "Play in VLC, MX Player, or system player",
                onClick = onOpenExternal,
            ),
        )
        if (item.isRemote && item.downloadUrl != null && onSaveRemote != null) {
            actions.add(
                SheetAction(
                    icon = "↓",
                    iconResId = R.drawable.ic_download_tray,
                    iconBgHex = "#10B981",
                    title = "Save to Device",
                    subtitle = "Download ${item.title}",
                    accentHex = "#0B291E",
                    strokeHex = "#10B981",
                    onClick = { onSaveRemote(item) },
                ),
            )
        }
        FileViewUi.showActionBottomSheet(
            context = activity,
            icon = "🎬",
            title = item.title,
            subtitle = item.subtitle,
            actions = actions,
        )
    }

    private fun showSpeedSheet(
        activity: Activity,
        curSpeed: Float,
        onPick: (Float) -> Unit,
    ) {
        val speeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
        val actions = speeds.map { spd ->
            val selected = abs(curSpeed - spd) < 0.05f
            SheetAction(
                icon = if (selected) "✓" else "⏩",
                title = formatSpeed(spd),
                isSelected = selected,
                onClick = { onPick(spd) },
            )
        }
        FileViewUi.showActionBottomSheet(
            context = activity,
            icon = "⏩",
            title = "Video Speed",
            subtitle = "Current: ${formatSpeed(curSpeed)}",
            actions = actions,
        )
    }

    private fun showVideoQueueSheet(
        activity: Activity,
        items: List<VideoItem>,
        currentIndex: Int,
        onSelect: (Int) -> Unit,
    ) {
        val d = { v: Int -> dp(activity, v) }
        val dlg = BottomSheetDialog(activity)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = FileViewUi.topRoundedBg("#0F172A", "#24324D", d(22).toFloat())
            setPadding(d(16), d(10), d(16), d(16))
        }
        root.addView(View(activity).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#475569"))
                cornerRadius = d(3).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(d(42), d(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = d(12)
            }
        })
        val hdrRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(4), 0, d(4), d(12))
        }
        hdrRow.addView(TextView(activity).apply {
            text = "Videos (${items.size})"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F1F5F9"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        hdrRow.addView(videoTextPill(activity, "✕", "#1E293B", widthDp = 34, heightDp = 34, textSizeSp = 13f, radiusDp = 17) {
            dlg.dismiss()
        })
        root.addView(hdrRow)

        val maxH = (activity.resources.displayMetrics.heightPixels * 0.58f).toInt()
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxH)
        }
        val listCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        var activeCard: View? = null

        items.forEachIndexed { idx, v ->
            val isActive = idx == currentIndex
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(d(10), d(10), d(12), d(10))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (isActive) "#172554" else "#11192B"))
                    setStroke(d(1), Color.parseColor(if (isActive) "#38BDF8" else "#1E293B"))
                    cornerRadius = d(12).toFloat()
                }
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = d(7) }
                setOnClickListener {
                    dlg.dismiss()
                    onSelect(idx)
                }
            }
            if (isActive) activeCard = card

            card.addView(TextView(activity).apply {
                text = if (isActive) "▶" else String.format(Locale.US, "%02d", idx + 1)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isActive) 13f else 12f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.parseColor(if (isActive) "#FFFFFF" else "#94A3B8"))
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (isActive) "#2563EB" else "#1E293B"))
                    cornerRadius = d(9).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(d(34), d(34)).apply { marginEnd = d(10) }
            })
            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(activity).apply {
                text = v.title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                if (isActive) setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.parseColor(if (isActive) "#FFFFFF" else "#E2E8F0"))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            val sz = if (v.fileSize > 0L) FilePreviewUi.formatBytes(v.fileSize) else ""
            val meta = if (isActive) {
                if (sz.isNotEmpty()) "Playing · $sz" else "Playing"
            } else {
                sz
            }
            if (meta.isNotEmpty()) {
                textCol.addView(TextView(activity).apply {
                    text = meta
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTextColor(Color.parseColor(if (isActive) "#38BDF8" else "#64748B"))
                })
            }
            card.addView(textCol)
            listCol.addView(card)
        }
        scroll.addView(listCol)
        root.addView(scroll)
        dlg.setContentView(root)
        dlg.show()
        activeCard?.let { target ->
            scroll.post { scroll.scrollTo(0, (target.top - d(24)).coerceAtLeast(0)) }
        }
    }

    private fun openExternal(activity: Activity, item: VideoItem) {
        if (item.openExternalAction != null) {
            item.openExternalAction.invoke()
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(item.uri, "video/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            activity.startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(activity, "No external video app installed", Toast.LENGTH_SHORT).show()
        }
    }

    private fun applySpeed(mp: MediaPlayer?, speed: Float) {
        if (mp == null) return
        try {
            mp.playbackParams = mp.playbackParams.setSpeed(speed)
        } catch (_: Exception) {}
    }

    private fun persistPosition(context: Context, id: String, posMs: Int, durMs: Int) {
        if (durMs <= 0) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_POS, Context.MODE_PRIVATE)
        if (posMs < 5_000 || posMs >= durMs - 5_000) {
            if (prefs.contains(id)) prefs.edit().remove(id).apply()
            return
        }
        val editor = prefs.edit().putInt(id, posMs)
        val keys = prefs.all.keys
        if (keys.size > MAX_SAVED_POS) {
            val dropCount = keys.size - (MAX_SAVED_POS - 30)
            keys.filter { it != id }.take(dropCount).forEach { editor.remove(it) }
        }
        editor.apply()
    }

    private fun readSavedPosition(context: Context, id: String): Int {
        return context.applicationContext.getSharedPreferences(PREFS_POS, Context.MODE_PRIVATE).getInt(id, 0)
    }

    private fun clearSavedPosition(context: Context, id: String) {
        context.applicationContext.getSharedPreferences(PREFS_POS, Context.MODE_PRIVATE).edit().remove(id).apply()
    }
}
