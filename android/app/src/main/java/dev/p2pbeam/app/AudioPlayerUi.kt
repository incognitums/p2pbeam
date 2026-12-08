package dev.p2pbeam.app

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.util.Locale
import kotlin.math.abs

class MiniPlayerHolder(
    val root: LinearLayout,
    val progress: ProgressBar,
    val iconTv: TextView,
    val titleTv: TextView,
    val subTv: TextView,
    val btnPlayPause: ImageView,
)

object AudioPlayerUi {

    private fun dp(context: Context, v: Int): Int = FileViewUi.dp(context, v)

    private fun formatSpeed(speed: Float): String {
        return if (abs(speed - speed.toInt()) < 0.05f) {
            "${speed.toInt()}x"
        } else {
            String.format(Locale.US, "%.2gx", speed)
        }
    }

    private fun mediaIconButton(
        context: Context,
        drawableRes: Int,
        bgHex: String,
        widthDp: Int,
        heightDp: Int,
        radiusDp: Int,
        padDp: Int,
        onClick: () -> Unit,
    ): ImageView {
        val p = dp(context, padDp)
        return ImageView(context).apply {
            setImageResource(drawableRes)
            setColorFilter(Color.WHITE)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(p, p, p, p)
            background = FileViewUi.ripplePill(bgHex, dp(context, radiusDp).toFloat())
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(dp(context, widthDp), dp(context, heightDp))
            setOnClickListener { onClick() }
        }
    }

    private fun roundTextButton(
        context: Context,
        text: String,
        bgHex: String,
        textColorHex: String,
        textSizeSp: Float,
        widthDp: Int,
        heightDp: Int,
        radiusDp: Int,
        onClick: () -> Unit,
    ): TextView {
        return TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor(textColorHex))
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = null
            background = FileViewUi.ripplePill(bgHex, dp(context, radiusDp).toFloat())
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(dp(context, widthDp), dp(context, heightDp))
            setOnClickListener { onClick() }
        }
    }

    fun createMiniPlayer(
        context: Context,
        onOpenFull: () -> Unit,
    ): MiniPlayerHolder {
        val d = { v: Int -> dp(context, v) }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        root.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })

        val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, d(3))
        }
        root.addView(progress)

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(12), d(7), d(8), d(7))
        }

        val infoArea = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onOpenFull() }
        }
        val iconTv = TextView(context).apply {
            text = "🎵"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(0, 0, d(10), 0)
        }
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleTv = TextView(context).apply {
            setTextColor(Color.parseColor("#F1F5F9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        val subTv = TextView(context).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(titleTv)
        textCol.addView(subTv)
        infoArea.addView(iconTv)
        infoArea.addView(textCol)
        row.addView(infoArea)

        fun miniIconBtn(drawableRes: Int, bgHex: String, onClick: () -> Unit): ImageView {
            return mediaIconButton(
                context = context,
                drawableRes = drawableRes,
                bgHex = bgHex,
                widthDp = 36,
                heightDp = 34,
                radiusDp = 8,
                padDp = 7,
                onClick = onClick,
            ).apply {
                (layoutParams as LinearLayout.LayoutParams).leftMargin = d(5)
            }
        }

        val btnPrev = miniIconBtn(android.R.drawable.ic_media_previous, "#1E293B") { AudioPlayerManager.previous(context) }
        val btnPlayPause = miniIconBtn(android.R.drawable.ic_media_play, "#2563EB") { AudioPlayerManager.togglePlayPause(context) }
        val btnNext = miniIconBtn(android.R.drawable.ic_media_next, "#1E293B") { AudioPlayerManager.next(context) }
        val btnClose = roundTextButton(
            context = context,
            text = "✕",
            bgHex = "#1E293B",
            textColorHex = "#F8FAFC",
            textSizeSp = 12.5f,
            widthDp = 34,
            heightDp = 34,
            radiusDp = 8,
        ) { AudioPlayerManager.stop(context) }.apply {
            (layoutParams as LinearLayout.LayoutParams).leftMargin = d(5)
        }

        row.addView(btnPrev)
        row.addView(btnPlayPause)
        row.addView(btnNext)
        row.addView(btnClose)
        root.addView(row)

        return MiniPlayerHolder(
            root = root,
            progress = progress,
            iconTv = iconTv,
            titleTv = titleTv,
            subTv = subTv,
            btnPlayPause = btnPlayPause,
        )
    }

    fun bindMiniPlayer(holder: MiniPlayerHolder, state: AudioPlayerState) {
        val track = state.currentTrack
        if (track == null) {
            holder.root.visibility = View.GONE
            return
        }
        holder.root.visibility = View.VISIBLE
        val dur = state.durationMs.coerceAtLeast(1)
        holder.progress.max = dur
        holder.progress.progress = state.positionMs.coerceIn(0, dur)
        holder.iconTv.text = if (state.isBuffering) "⏳" else "🎵"
        holder.titleTv.text = track.title
        val speedTag = if (abs(state.speed - 1.0f) > 0.05f) " · ${formatSpeed(state.speed)}" else ""
        holder.subTv.text = when {
            state.error != null -> state.error
            state.isBuffering -> "Buffering…"
            else -> "${AudioPlayerManager.formatTimeMs(state.positionMs)} / ${AudioPlayerManager.formatTimeMs(state.durationMs)}$speedTag"
        }
        holder.btnPlayPause.setImageResource(
            if (state.isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
        )
    }

    fun showFullPlayer(
        activity: Activity,
        onOpenMyPlaylists: (() -> Unit)? = null,
        onSaveRemoteTrack: ((AudioTrack) -> Unit)? = null,
    ) {
        val d = { v: Int -> dp(activity, v) }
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
            setPadding(d(16), d(12), d(16), d(8))
        }
        val btnMinimize = roundTextButton(
            context = activity,
            text = "▾",
            bgHex = "#162036",
            textColorHex = "#E2E8F0",
            textSizeSp = 19f,
            widthDp = 40,
            heightDp = 40,
            radiusDp = 12,
        ) { dialog.dismiss() }
        val trackMetaBadge = TextView(activity).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnQueueTop = roundTextButton(
            context = activity,
            text = "☰",
            bgHex = "#162036",
            textColorHex = "#E2E8F0",
            textSizeSp = 17f,
            widthDp = 40,
            heightDp = 40,
            radiusDp = 12,
        ) { showQueueSheet(activity, onOpenMyPlaylists) }

        topBar.addView(btnMinimize)
        topBar.addView(trackMetaBadge)
        topBar.addView(btnQueueTop)
        root.addView(topBar)

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(d(22), d(12), d(22), d(24))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        body.addView(View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.5f)
        })

        val artBox = TextView(activity).apply {
            text = "🎵"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 72f)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#111C33"))
                setStroke(d(1), Color.parseColor("#1E3A5F"))
                cornerRadius = d(22).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(d(216), d(216)).apply { bottomMargin = d(28) }
        }
        body.addView(artBox)

        body.addView(View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.5f)
        })

        val infoRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(14) }
        }
        val infoCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = d(10)
            }
        }
        val titleTv = TextView(activity).apply {
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.5f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(4) }
        }
        val subtitleTv = TextView(activity).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(3) }
        }
        val statusTv = TextView(activity).apply {
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        infoCol.addView(titleTv)
        infoCol.addView(subtitleTv)
        infoCol.addView(statusTv)

        val btnMore = roundTextButton(
            context = activity,
            text = "⋮",
            bgHex = "#162036",
            textColorHex = "#E2E8F0",
            textSizeSp = 19f,
            widthDp = 40,
            heightDp = 40,
            radiusDp = 20,
        ) { showMoreOptionsSheet(activity, onSaveRemoteTrack) }

        infoRow.addView(infoCol)
        infoRow.addView(btnMore)
        body.addView(infoRow)

        var isSeeking = false
        val seekBar = SeekBar(activity).apply {
            progressTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
            thumbTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#1E293B"))
            setPadding(d(4), 0, d(4), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {}
                override fun onStartTrackingTouch(sb: SeekBar?) { isSeeking = true }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    isSeeking = false
                    if (sb != null) AudioPlayerManager.seekTo(sb.progress)
                }
            })
        }
        body.addView(seekBar)

        val timeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(d(4), d(4), d(4), d(20))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val posTv = TextView(activity).apply {
            text = "00:00"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val durTv = TextView(activity).apply {
            text = "00:00"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.END
        }
        timeRow.addView(posTv)
        timeRow.addView(durTv)
        body.addView(timeRow)

        val transportRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(8) }
        }
        fun spacer(): View = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }

        val btnShuffle = roundTextButton(
            context = activity,
            text = "⇄",
            bgHex = "#11192B",
            textColorHex = "#64748B",
            textSizeSp = 17f,
            widthDp = 42,
            heightDp = 42,
            radiusDp = 21,
        ) { AudioPlayerManager.toggleShuffle() }
        val btnPrev = mediaIconButton(
            context = activity,
            drawableRes = android.R.drawable.ic_media_previous,
            bgHex = "#162036",
            widthDp = 46,
            heightDp = 46,
            radiusDp = 23,
            padDp = 11,
        ) { AudioPlayerManager.previous(activity) }
        val btnMainPlay = mediaIconButton(
            context = activity,
            drawableRes = android.R.drawable.ic_media_play,
            bgHex = "#2563EB",
            widthDp = 66,
            heightDp = 66,
            radiusDp = 33,
            padDp = 16,
        ) { AudioPlayerManager.togglePlayPause(activity) }
        val btnNext = mediaIconButton(
            context = activity,
            drawableRes = android.R.drawable.ic_media_next,
            bgHex = "#162036",
            widthDp = 46,
            heightDp = 46,
            radiusDp = 23,
            padDp = 11,
        ) { AudioPlayerManager.next(activity) }
        val btnRepeat = roundTextButton(
            context = activity,
            text = "↻",
            bgHex = "#11192B",
            textColorHex = "#64748B",
            textSizeSp = 17f,
            widthDp = 42,
            heightDp = 42,
            radiusDp = 21,
        ) { AudioPlayerManager.toggleRepeatOne() }

        transportRow.addView(btnShuffle)
        transportRow.addView(spacer())
        transportRow.addView(btnPrev)
        transportRow.addView(spacer())
        transportRow.addView(btnMainPlay)
        transportRow.addView(spacer())
        transportRow.addView(btnNext)
        transportRow.addView(spacer())
        transportRow.addView(btnRepeat)
        body.addView(transportRow)
        root.addView(body)

        val listener = object : AudioPlayerListener {
            override fun onAudioStateChanged(state: AudioPlayerState) {
                val track = state.currentTrack
                if (track == null) {
                    if (dialog.isShowing) dialog.dismiss()
                    return
                }
                val kindTag = if (track.isRemote) "Remote" else "Local"
                trackMetaBadge.text = "${state.currentIndex + 1} / ${state.tracks.size} · $kindTag"
                titleTv.text = track.title
                subtitleTv.text = track.subtitle

                val metaBadges = mutableListOf<String>()
                if (abs(state.speed - 1.0f) > 0.05f) metaBadges.add(formatSpeed(state.speed))
                val remMs = state.sleepEndsAtMs - System.currentTimeMillis()
                if (remMs > 0L) metaBadges.add("🌙 ${((remMs + 59_999L) / 60_000L)}m")
                val badgeTail = if (metaBadges.isNotEmpty()) " · ${metaBadges.joinToString(" · ")}" else ""

                statusTv.text = when {
                    state.error != null -> state.error
                    state.isBuffering -> "Buffering stream…"
                    state.isPlaying -> "Playing in background$badgeTail"
                    else -> "Paused$badgeTail"
                }
                statusTv.setTextColor(
                    Color.parseColor(if (state.error != null) "#F87171" else "#38BDF8"),
                )

                val maxDur = state.durationMs.coerceAtLeast(1)
                seekBar.max = maxDur
                if (!isSeeking) {
                    seekBar.progress = state.positionMs.coerceIn(0, maxDur)
                }
                posTv.text = AudioPlayerManager.formatTimeMs(state.positionMs)
                durTv.text = AudioPlayerManager.formatTimeMs(state.durationMs)
                btnMainPlay.setImageResource(
                    if (state.isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                )

                btnShuffle.background = FileViewUi.ripplePill(
                    if (state.shuffle) "#1E293B" else "#11192B",
                    d(21).toFloat(),
                )
                btnShuffle.setTextColor(Color.parseColor(if (state.shuffle) "#38BDF8" else "#64748B"))

                btnRepeat.text = if (state.repeatOne) "↻1" else "↻"
                btnRepeat.background = FileViewUi.ripplePill(
                    if (state.repeatOne) "#1E293B" else "#11192B",
                    d(21).toFloat(),
                )
                btnRepeat.setTextColor(Color.parseColor(if (state.repeatOne) "#38BDF8" else "#64748B"))
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            insets
        }
        dialog.setOnDismissListener { AudioPlayerManager.removeListener(listener) }
        dialog.setContentView(root)
        FileViewUi.configureDarkFullscreenDialog(dialog, Color.parseColor("#090D16"))
        dialog.show()
        FileViewUi.finalizeDarkFullscreenDialog(dialog)
        ViewCompat.requestApplyInsets(root)
        AudioPlayerManager.addListener(listener)
    }

    private fun showMoreOptionsSheet(
        activity: Activity,
        onSaveRemoteTrack: ((AudioTrack) -> Unit)?,
    ) {
        val st = AudioPlayerManager.getState()
        val track = st.currentTrack ?: return
        val remMs = st.sleepEndsAtMs - System.currentTimeMillis()
        val sleepSub = if (remMs > 0L) {
            "${((remMs + 59_999L) / 60_000L)}m remaining · tap to change"
        } else {
            "Off · tap to set timer"
        }
        val actions = mutableListOf(
            SheetAction(
                icon = "⏩",
                title = "Playback Speed (${formatSpeed(st.speed)})",
                subtitle = "Tap to choose 0.75x – 2x",
                onClick = { showSpeedPickerSheet(activity) },
            ),
            SheetAction(
                icon = "🌙",
                title = "Sleep Timer",
                subtitle = sleepSub,
                onClick = { showSleepTimerPickerSheet(activity) },
            ),
            SheetAction(
                icon = "⏪",
                title = "Rewind 15s",
                subtitle = "Jump back 15 seconds",
                onClick = { AudioPlayerManager.seekBy(-15_000) },
            ),
            SheetAction(
                icon = "⏭",
                title = "Forward 15s",
                subtitle = "Jump forward 15 seconds",
                onClick = { AudioPlayerManager.seekBy(15_000) },
            ),
            SheetAction(
                icon = "➕",
                title = "Add to Playlist",
                subtitle = "Save ${track.title} to a custom playlist",
                onClick = {
                    LibraryUi.showAddToPlaylistSheet(
                        activity,
                        listOf(LibraryStore.fromAudioTrack(track)),
                        track.title,
                    )
                },
            ),
        )
        if (track.isRemote && track.downloadUrl != null && onSaveRemoteTrack != null) {
            actions.add(
                SheetAction(
                    icon = "↓",
                    iconResId = R.drawable.ic_download_tray,
                    iconBgHex = "#10B981",
                    title = "Save to Device",
                    subtitle = "Download ${track.title}",
                    accentHex = "#0B291E",
                    strokeHex = "#10B981",
                    onClick = { onSaveRemoteTrack.invoke(track) },
                ),
            )
        }
        actions.add(
            SheetAction(
                icon = "⏹",
                title = "Stop & Close Player",
                subtitle = "Stop background playback and hide mini-bar",
                accentHex = "#2A1215",
                strokeHex = "#7F1D1D",
                titleColorHex = "#FCA5A5",
                onClick = { AudioPlayerManager.stop(activity) },
            ),
        )
        FileViewUi.showActionBottomSheet(
            context = activity,
            icon = "🎵",
            title = track.title,
            subtitle = track.subtitle,
            actions = actions,
        )
    }

    private fun showSpeedPickerSheet(activity: Activity) {
        val curSpeed = AudioPlayerManager.getState().speed
        val options = listOf(
            0.75f to "Slower · careful listening",
            1.0f to "Normal speed",
            1.25f to "Slightly faster · podcasts & dharma",
            1.5f to "Fast · audiobooks & lectures",
            1.75f to "Very fast",
            2.0f to "Double speed",
        )
        val actions = options.map { (spd, desc) ->
            val selected = abs(curSpeed - spd) < 0.05f
            SheetAction(
                icon = if (selected) "✓" else "⏩",
                title = formatSpeed(spd),
                subtitle = desc,
                isSelected = selected,
                onClick = { AudioPlayerManager.setSpeed(spd) },
            )
        }
        FileViewUi.showActionBottomSheet(
            context = activity,
            icon = "⏩",
            title = "Playback Speed",
            subtitle = "Current: ${formatSpeed(curSpeed)}",
            actions = actions,
        )
    }

    private fun showSleepTimerPickerSheet(activity: Activity) {
        val remMs = AudioPlayerManager.getState().sleepEndsAtMs - System.currentTimeMillis()
        val isActive = remMs > 0L
        val sub = if (isActive) {
            "${((remMs + 59_999L) / 60_000L)} minute(s) remaining"
        } else {
            "Currently off"
        }
        val options = listOf(
            0 to ("Off" to "Keep playing until stopped manually"),
            15 to ("15 minutes" to "Pause automatically after 15 min"),
            30 to ("30 minutes" to "Pause automatically after 30 min"),
            45 to ("45 minutes" to "Pause automatically after 45 min"),
            60 to ("60 minutes" to "Pause automatically after 1 hour"),
        )
        val actions = options.map { (mins, pair) ->
            val selected = mins == 0 && !isActive
            SheetAction(
                icon = if (mins == 0) "✕" else "🌙",
                title = pair.first,
                subtitle = pair.second,
                isSelected = selected,
                onClick = { AudioPlayerManager.setSleepTimerMinutes(activity, mins) },
            )
        }
        FileViewUi.showActionBottomSheet(
            context = activity,
            icon = "🌙",
            title = "Sleep Timer",
            subtitle = sub,
            actions = actions,
        )
    }

    private fun showQueueSheet(
        activity: Activity,
        onOpenMyPlaylists: (() -> Unit)? = null,
    ) {
        val st = AudioPlayerManager.getState()
        if (st.tracks.isEmpty()) return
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
        val hdrCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = d(10)
            }
        }
        hdrCol.addView(TextView(activity).apply {
            text = "Playlist (${st.tracks.size})"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F1F5F9"))
        })
        val folderSub = st.currentTrack?.subtitle.orEmpty()
        if (folderSub.isNotBlank()) {
            hdrCol.addView(TextView(activity).apply {
                text = folderSub
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setTextColor(Color.parseColor("#94A3B8"))
            })
        }
        val btnClose = roundTextButton(
            context = activity,
            text = "✕",
            bgHex = "#1E293B",
            textColorHex = "#E2E8F0",
            textSizeSp = 13f,
            widthDp = 34,
            heightDp = 34,
            radiusDp = 17,
        ) { dlg.dismiss() }
        hdrRow.addView(hdrCol)
        if (onOpenMyPlaylists != null) {
            hdrRow.addView(
                FileViewUi.pillButton(
                    context = activity,
                    text = "Playlists",
                    bgHex = "#1E293B",
                    textColorHex = "#38BDF8",
                    textSizeSp = 12f,
                    padHDp = 10,
                    padVDp = 6,
                    radiusDp = 14,
                    bold = true,
                ) {
                    dlg.dismiss()
                    onOpenMyPlaylists.invoke()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = d(6) }
                },
            )
        }
        hdrRow.addView(btnClose)
        root.addView(hdrRow)

        val maxListH = (activity.resources.displayMetrics.heightPixels * 0.62f).toInt()
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxListH)
        }
        val listCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        var activeCardView: View? = null

        st.tracks.forEachIndexed { idx, t ->
            val isActive = idx == st.currentIndex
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
                    AudioPlayerManager.playIndex(activity, idx)
                    dlg.dismiss()
                }
            }
            if (isActive) activeCardView = card

            val badge = TextView(activity).apply {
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
            }
            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(activity).apply {
                text = t.title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                if (isActive) setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.parseColor(if (isActive) "#FFFFFF" else "#E2E8F0"))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            val sizeTag = if (t.fileSize > 0L) FilePreviewUi.formatBytes(t.fileSize) else ""
            val metaText = when {
                isActive && st.isPlaying -> if (sizeTag.isNotEmpty()) "Now Playing · $sizeTag" else "Now Playing"
                isActive -> if (sizeTag.isNotEmpty()) "Paused · $sizeTag" else "Paused"
                else -> sizeTag
            }
            if (metaText.isNotEmpty()) {
                textCol.addView(TextView(activity).apply {
                    text = metaText
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTextColor(Color.parseColor(if (isActive) "#38BDF8" else "#64748B"))
                })
            }
            card.addView(badge)
            card.addView(textCol)
            listCol.addView(card)
        }

        scroll.addView(listCol)
        root.addView(scroll)
        dlg.setContentView(root)
        dlg.show()
        activeCardView?.let { target ->
            scroll.post { scroll.scrollTo(0, (target.top - d(24)).coerceAtLeast(0)) }
        }
    }
}
