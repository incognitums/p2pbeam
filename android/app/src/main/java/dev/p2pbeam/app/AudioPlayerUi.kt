package dev.p2pbeam.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import java.util.Locale
import kotlin.math.abs

class MiniPlayerHolder(
    val root: LinearLayout,
    val progress: ProgressBar,
    val iconTv: TextView,
    val artImg: ImageView,
    val titleTv: TextView,
    val subTv: TextView,
    val btnPlayPause: ImageView,
    var lastTrackId: String? = null,
)

object AudioPlayerUi {

    private var activeFullDialog: Dialog? = null

    private fun dp(context: Context, v: Int): Int = FileViewUi.dp(context, v)

    private fun applyRoundedClip(view: View, radiusPx: Float) {
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, radiusPx)
            }
        }
        view.clipToOutline = true
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun protectSeekBarFromPager(seekBar: SeekBar) {
        seekBar.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
    }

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
        val artWrap = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#111C33"))
                cornerRadius = d(8).toFloat()
            }
            applyRoundedClip(this, d(8).toFloat())
            layoutParams = LinearLayout.LayoutParams(d(36), d(36)).apply {
                marginEnd = d(10)
            }
        }
        val iconTv = TextView(context).apply {
            text = "🎵"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val artImg = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        artWrap.addView(iconTv)
        artWrap.addView(artImg)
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
        infoArea.addView(artWrap)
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
            artImg = artImg,
            titleTv = titleTv,
            subTv = subTv,
            btnPlayPause = btnPlayPause,
        )
    }

    fun bindMiniPlayer(holder: MiniPlayerHolder, state: AudioPlayerState) {
        val track = state.currentTrack
        if (track == null) {
            holder.lastTrackId = null
            holder.root.visibility = View.GONE
            return
        }
        holder.root.visibility = View.VISIBLE
        if (holder.lastTrackId != null && holder.lastTrackId != track.id) {
            val offsetX = dp(holder.root.context, 10).toFloat()
            val interp = DecelerateInterpolator()
            holder.titleTv.animate().cancel()
            holder.subTv.animate().cancel()
            holder.titleTv.alpha = 0.35f
            holder.titleTv.translationX = offsetX
            holder.titleTv.animate().alpha(1f).translationX(0f).setDuration(180L).setInterpolator(interp).start()
            holder.subTv.alpha = 0.35f
            holder.subTv.translationX = offsetX
            holder.subTv.animate().alpha(1f).translationX(0f).setDuration(180L).setInterpolator(interp).start()
        }
        holder.lastTrackId = track.id
        val dur = state.durationMs.coerceAtLeast(1)
        holder.progress.max = dur
        holder.progress.progress = state.positionMs.coerceIn(0, dur)
        val art = AudioPlayerManager.getCurrentArtwork()
        if (!state.isBuffering && art != null) {
            holder.artImg.setImageBitmap(art)
            holder.artImg.visibility = View.VISIBLE
            holder.iconTv.visibility = View.GONE
        } else {
            holder.artImg.setImageDrawable(null)
            holder.artImg.visibility = View.GONE
            holder.iconTv.visibility = View.VISIBLE
            holder.iconTv.text = if (state.isBuffering) "⏳" else "🎵"
        }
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
        startPage: Int = 0,
        onOpenMyPlaylists: (() -> Unit)? = null,
        onBrowseAddToPlaylist: ((playlistId: String, onSynced: () -> Unit) -> Unit)? = null,
        onSaveQueueAsPlaylist: ((tracks: List<AudioTrack>, onSaved: (CustomPlaylist) -> Unit) -> Unit)? = null,
        onSaveRemoteTrack: ((AudioTrack) -> Unit)? = null,
    ) {
        runCatching { activeFullDialog?.dismiss() }
        val d = { v: Int -> dp(activity, v) }
        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar)
        activeFullDialog = dialog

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
            setPadding(d(16), d(10), d(16), d(8))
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

        val tabPlayer = FileViewUi.pillButton(
            context = activity,
            text = "🎵 Player",
            bgHex = "#2563EB",
            textColorHex = "#FFFFFF",
            textSizeSp = 12f,
            padHDp = 11,
            padVDp = 6,
            radiusDp = 9,
            bold = true,
        )
        val tabPlaylist = FileViewUi.pillButton(
            context = activity,
            text = "☰ Playlist",
            bgHex = "#090D16",
            textColorHex = "#94A3B8",
            textSizeSp = 12f,
            padHDp = 11,
            padVDp = 6,
            radiusDp = 9,
            bold = false,
        )
        val tabGroup = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#11192B"))
                setStroke(d(1), Color.parseColor("#1E293B"))
                cornerRadius = d(12).toFloat()
            }
            setPadding(d(3), d(3), d(3), d(3))
            addView(tabPlayer)
            addView(tabPlaylist)
        }
        val centerTabsWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(tabGroup)
        }

        val btnListsTop = roundTextButton(
            context = activity,
            text = "📂",
            bgHex = "#162036",
            textColorHex = "#E2E8F0",
            textSizeSp = 16f,
            widthDp = 40,
            heightDp = 40,
            radiusDp = 12,
        ) { onOpenMyPlaylists?.invoke() }.apply {
            visibility = if (onOpenMyPlaylists != null) View.VISIBLE else View.INVISIBLE
        }

        topBar.addView(btnMinimize)
        topBar.addView(centerTabsWrap)
        topBar.addView(btnListsTop)
        root.addView(topBar)

        lateinit var viewPager: ViewPager2

        // ---------------- Page 0: Player ----------------
        val playerPage = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(d(22), d(6), d(22), d(24))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val trackMetaBadge = TextView(activity).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        playerPage.addView(trackMetaBadge)

        playerPage.addView(View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.5f)
        })

        val artBox = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#111C33"))
                setStroke(d(1), Color.parseColor("#1E3A5F"))
                cornerRadius = d(22).toFloat()
            }
            applyRoundedClip(this, d(22).toFloat())
            layoutParams = LinearLayout.LayoutParams(d(216), d(216)).apply { bottomMargin = d(28) }
        }
        val artEmojiTv = TextView(activity).apply {
            text = "🎵"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 72f)
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val artImg = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        artBox.addView(artEmojiTv)
        artBox.addView(artImg)
        playerPage.addView(artBox)

        playerPage.addView(View(activity).apply {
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
        playerPage.addView(infoRow)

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
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    isSeeking = true
                    viewPager.isUserInputEnabled = false
                }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    isSeeking = false
                    viewPager.isUserInputEnabled = true
                    if (sb != null) AudioPlayerManager.seekTo(sb.progress)
                }
            })
        }
        protectSeekBarFromPager(seekBar)
        playerPage.addView(seekBar)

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
        playerPage.addView(timeRow)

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
        playerPage.addView(transportRow)

        val btnEq = FileViewUi.pillButton(
            context = activity,
            text = "🎛️ EQ",
            bgHex = "#162036",
            textColorHex = "#E2E8F0",
            textSizeSp = 11.5f,
            padHDp = 11,
            padVDp = 6,
            radiusDp = 10,
            bold = true,
        ) { showEqSheet(activity) }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(6) }
        }
        val btnAb = FileViewUi.pillButton(
            context = activity,
            text = "A-B",
            bgHex = "#162036",
            textColorHex = "#E2E8F0",
            textSizeSp = 11.5f,
            padHDp = 11,
            padVDp = 6,
            radiusDp = 10,
            bold = true,
        ) { AudioPlayerManager.cycleAbRepeat() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(6) }
        }
        val btnFade = FileViewUi.pillButton(
            context = activity,
            text = "🔀 Fade",
            bgHex = "#162036",
            textColorHex = "#E2E8F0",
            textSizeSp = 11.5f,
            padHDp = 11,
            padVDp = 6,
            radiusDp = 10,
            bold = true,
        ) {
            showCrossfadePickerSheet(activity) {
                // label updated dynamically on next state change or immediately below
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(6) }
        }
        val btnBookmarks = FileViewUi.pillButton(
            context = activity,
            text = "🔖 Bookmarks",
            bgHex = "#162036",
            textColorHex = "#E2E8F0",
            textSizeSp = 11.5f,
            padHDp = 11,
            padVDp = 6,
            radiusDp = 10,
            bold = true,
        ) { showBookmarksSheet(activity) }

        fun refreshAimpToolLabels(state: AudioPlayerState) {
            val eqOn = AudioPlayerManager.getEqEnabled(activity)
            btnEq.background = FileViewUi.ripplePill(if (eqOn) "#1E3A5F" else "#162036", d(10).toFloat())
            btnEq.setTextColor(Color.parseColor(if (eqOn) "#38BDF8" else "#E2E8F0"))

            val a = state.abStartMs
            val b = state.abEndMs
            when {
                a != null && b != null -> {
                    btnAb.text = "A-B Active"
                    btnAb.background = FileViewUi.ripplePill("#1E3A5F", d(10).toFloat())
                    btnAb.setTextColor(Color.parseColor("#38BDF8"))
                }
                a != null -> {
                    btnAb.text = "A ${AudioPlayerManager.formatTimeMs(a)}"
                    btnAb.background = FileViewUi.ripplePill("#1E3A5F", d(10).toFloat())
                    btnAb.setTextColor(Color.parseColor("#FBBF24"))
                }
                else -> {
                    btnAb.text = "A-B"
                    btnAb.background = FileViewUi.ripplePill("#162036", d(10).toFloat())
                    btnAb.setTextColor(Color.parseColor("#E2E8F0"))
                }
            }

            val cfMs = AudioPlayerManager.getCrossfadeMs(activity)
            btnFade.text = if (cfMs > 0) "🔀 ${cfMs / 1000}s" else "🔀 Fade"
            btnFade.background = FileViewUi.ripplePill(if (cfMs > 0) "#1E3A5F" else "#162036", d(10).toFloat())
            btnFade.setTextColor(Color.parseColor(if (cfMs > 0) "#38BDF8" else "#E2E8F0"))
        }

        val aimpToolsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(btnEq)
            addView(btnAb)
            addView(btnFade)
            addView(btnBookmarks)
        }
        playerPage.addView(
            HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = d(8) }
                addView(aimpToolsRow)
            },
        )

        // ---------------- Page 1: Fullscreen Editable Playlist ----------------
        val playlistPage = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(16), d(6), d(16), d(12))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val playlistTitleTv = TextView(activity).apply {
            text = "Now Playing Queue"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val playlistSubTv = TextView(activity).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(10) }
        }
        playlistPage.addView(playlistTitleTv)
        playlistPage.addView(playlistSubTv)

        val btnQueueAdd = FileViewUi.pillButton(
            context = activity,
            text = "+ Add",
            bgHex = "#166534",
            textColorHex = "#FFFFFF",
            textSizeSp = 12f,
            padHDp = 11,
            padVDp = 6,
            radiusDp = 10,
            bold = true,
        ) {
            val stNow = AudioPlayerManager.getState()
            val plId = stNow.activePlaylistId ?: return@pillButton
            onBrowseAddToPlaylist?.invoke(plId) {}
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(6) }
        }
        val btnQueueSave = FileViewUi.pillButton(
            context = activity,
            text = "💾 Save List",
            bgHex = "#1E3A5F",
            textColorHex = "#E2E8F0",
            textSizeSp = 12f,
            padHDp = 11,
            padVDp = 6,
            radiusDp = 10,
            bold = true,
        ) {
            val stNow = AudioPlayerManager.getState()
            if (stNow.tracks.isEmpty()) return@pillButton
            onSaveQueueAsPlaylist?.invoke(stNow.tracks) {}
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(6) }
        }
        val btnQueueSort = FileViewUi.pillButton(
            context = activity,
            text = "⇅ Sort",
            bgHex = "#1E293B",
            textColorHex = "#E2E8F0",
            textSizeSp = 12f,
            padHDp = 11,
            padVDp = 6,
            radiusDp = 10,
            bold = true,
        ) {
            val stNow = AudioPlayerManager.getState()
            if (stNow.tracks.isEmpty()) return@pillButton
            LibraryUi.showSortPickerSheet(activity) { mode ->
                val cur = AudioPlayerManager.getState()
                if (cur.tracks.isNotEmpty()) {
                    AudioPlayerManager.reorderTracks(activity, LibraryStore.sortAudioTracks(cur.tracks, mode))
                }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = d(6) }
        }
        val btnQueueMyPlaylists = FileViewUi.pillButton(
            context = activity,
            text = "📂 Playlists",
            bgHex = "#1E293B",
            textColorHex = "#38BDF8",
            textSizeSp = 12f,
            padHDp = 11,
            padVDp = 6,
            radiusDp = 10,
            bold = true,
        ) { onOpenMyPlaylists?.invoke() }.apply {
            visibility = if (onOpenMyPlaylists != null) View.VISIBLE else View.GONE
        }

        val queueToolbarRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(btnQueueAdd)
            addView(btnQueueSave)
            addView(btnQueueSort)
            addView(btnQueueMyPlaylists)
        }
        playlistPage.addView(
            HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = d(10) }
                addView(queueToolbarRow)
            },
        )

        val trackList = DraggableTrackList(
            activity = activity,
            onTapIndex = { idx -> AudioPlayerManager.playIndex(activity, idx) },
            onRemoveIndex = { idx -> AudioPlayerManager.removeTrackAt(activity, idx) },
            onCommitOrder = { orderedIds ->
                val curTracks = AudioPlayerManager.getState().tracks
                val byId = curTracks.associateBy { it.id }
                val reordered = orderedIds.mapNotNull { byId[it] }
                if (reordered.isNotEmpty()) {
                    AudioPlayerManager.reorderTracks(activity, reordered)
                }
            },
            onDragStateChanged = { dragging ->
                viewPager.isUserInputEnabled = !dragging
            },
        )
        playlistPage.addView(
            trackList.recyclerView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )

        // ---------------- ViewPager2 Wiring ----------------
        val pages = listOf<View>(playerPage, playlistPage)
        viewPager = ViewPager2(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            offscreenPageLimit = 1
            adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun getItemCount(): Int = pages.size
                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                    val container = FrameLayout(parent.context).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                    }
                    return object : RecyclerView.ViewHolder(container) {}
                }
                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                    val container = holder.itemView as FrameLayout
                    val pageView = pages[position]
                    (pageView.parent as? ViewGroup)?.removeView(pageView)
                    container.removeAllViews()
                    container.addView(
                        pageView,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                }
            }
        }
        root.addView(viewPager)

        fun updateTabPills(page: Int) {
            val onPlayer = page == 0
            tabPlayer.background = FileViewUi.ripplePill(if (onPlayer) "#2563EB" else "#11192B", d(9).toFloat())
            tabPlayer.setTextColor(Color.parseColor(if (onPlayer) "#FFFFFF" else "#94A3B8"))
            tabPlayer.setTypeface(null, if (onPlayer) Typeface.BOLD else Typeface.NORMAL)

            tabPlaylist.background = FileViewUi.ripplePill(if (!onPlayer) "#2563EB" else "#11192B", d(9).toFloat())
            tabPlaylist.setTextColor(Color.parseColor(if (!onPlayer) "#FFFFFF" else "#94A3B8"))
            tabPlaylist.setTypeface(null, if (!onPlayer) Typeface.BOLD else Typeface.NORMAL)
        }
        tabPlayer.setOnClickListener { viewPager.setCurrentItem(0, true) }
        tabPlaylist.setOnClickListener { viewPager.setCurrentItem(1, true) }

        var hasScrolledPlaylistOnce = false
        viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                updateTabPills(position)
                if (position == 1 && !hasScrolledPlaylistOnce) {
                    hasScrolledPlaylistOnce = true
                    trackList.scrollToIndex(AudioPlayerManager.getState().currentIndex)
                }
            }
        })

        var lastQueueKey: List<Any?>? = null

        fun renderPlaylistRows(state: AudioPlayerState, scrollToActiveIfFirst: Boolean) {
            val rows = state.tracks.mapIndexed { idx, t ->
                val isActive = idx == state.currentIndex
                val sizeTag = if (t.fileSize > 0L) FilePreviewUi.formatBytes(t.fileSize) else ""
                val metaText = when {
                    isActive && state.isPlaying -> if (sizeTag.isNotEmpty()) "Now Playing · $sizeTag" else "Now Playing"
                    isActive -> if (sizeTag.isNotEmpty()) "Paused · $sizeTag" else "Paused"
                    else -> sizeTag
                }
                PlaylistRowItem(
                    id = t.id,
                    title = t.title,
                    meta = metaText,
                    isActive = isActive,
                )
            }
            trackList.submit(rows)
            if (scrollToActiveIfFirst && !hasScrolledPlaylistOnce && viewPager.currentItem == 1) {
                hasScrolledPlaylistOnce = true
                trackList.scrollToIndex(state.currentIndex)
            }
        }

        var lastRenderedTrackId: String? = null
        var lastRenderedIndex = -1
        var lastArtTrackId: String? = null
        var lastArtVersion = -1

        val listener = object : AudioPlayerListener {
            override fun onAudioStateChanged(state: AudioPlayerState) {
                val track = state.currentTrack
                if (track == null) {
                    if (dialog.isShowing) dialog.dismiss()
                    return
                }
                if (lastArtTrackId != track.id || lastArtVersion != state.artworkVersion) {
                    lastArtTrackId = track.id
                    lastArtVersion = state.artworkVersion
                    val art = AudioPlayerManager.getCurrentArtwork()
                    if (art != null) {
                        artImg.setImageBitmap(art)
                        artImg.visibility = View.VISIBLE
                        artEmojiTv.visibility = View.GONE
                    } else {
                        artImg.setImageDrawable(null)
                        artImg.visibility = View.GONE
                        artEmojiTv.visibility = View.VISIBLE
                    }
                }
                if (lastRenderedTrackId != null && lastRenderedTrackId != track.id) {
                    val dir = if (state.currentIndex >= lastRenderedIndex) 1f else -1f
                    val interp = DecelerateInterpolator()
                    artBox.animate().cancel()
                    artBox.alpha = 0.35f
                    artBox.scaleX = 0.94f
                    artBox.scaleY = 0.94f
                    artBox.translationX = dir * d(18).toFloat()
                    artBox.animate()
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .translationX(0f)
                        .setDuration(240L)
                        .setInterpolator(interp)
                        .start()

                    infoCol.animate().cancel()
                    infoCol.alpha = 0.25f
                    infoCol.translationX = dir * d(14).toFloat()
                    infoCol.animate()
                        .alpha(1f)
                        .translationX(0f)
                        .setDuration(220L)
                        .setInterpolator(interp)
                        .start()
                }
                lastRenderedTrackId = track.id
                lastRenderedIndex = state.currentIndex
                val kindTag = if (track.isRemote) "Remote" else "Local"
                trackMetaBadge.text = "${state.currentIndex + 1} / ${state.tracks.size} · $kindTag · Swipe ↔ Playlist"
                tabPlaylist.text = "☰ Playlist (${state.tracks.size})"
                titleTv.text = track.title
                subtitleTv.text = track.subtitle

                val metaBadges = mutableListOf<String>()
                if (abs(state.speed - 1.0f) > 0.05f) metaBadges.add(formatSpeed(state.speed))
                val remMs = state.sleepEndsAtMs - System.currentTimeMillis()
                if (state.sleepAtEndOfTrack) {
                    metaBadges.add("🌙 End of track")
                } else if (remMs > 0L) {
                    metaBadges.add("🌙 ${((remMs + 59_999L) / 60_000L)}m")
                }
                if (state.abStartMs != null && state.abEndMs != null) {
                    metaBadges.add("A-B ${AudioPlayerManager.formatTimeMs(state.abStartMs)}-${AudioPlayerManager.formatTimeMs(state.abEndMs)}")
                }
                val badgeTail = if (metaBadges.isNotEmpty()) " · ${metaBadges.joinToString(" · ")}" else ""
                refreshAimpToolLabels(state)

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

                val queueKey = listOf<Any?>(
                    state.tracks.map { it.id },
                    state.currentIndex,
                    state.isPlaying,
                    state.activePlaylistId,
                    state.activePlaylistName,
                )
                if (queueKey != lastQueueKey) {
                    val isFirst = (lastQueueKey == null)
                    lastQueueKey = queueKey
                    val isSaved = state.activePlaylistId != null
                    playlistTitleTv.text = state.activePlaylistName ?: "Now Playing Queue"
                    val dragHint = if (state.tracks.size > 1) " · Hold to drag" else ""
                    playlistSubTv.text = "${state.tracks.size} track(s) · ${if (isSaved) "Saved Playlist" else "Folder Queue"}$dragHint"
                    btnQueueAdd.visibility = if (isSaved && onBrowseAddToPlaylist != null) View.VISIBLE else View.GONE
                    btnQueueSave.visibility = if (!isSaved && onSaveQueueAsPlaylist != null) View.VISIBLE else View.GONE
                    renderPlaylistRows(state, scrollToActiveIfFirst = isFirst)
                }
            }
        }

        val initialPage = startPage.coerceIn(0, 1)
        updateTabPills(initialPage)
        viewPager.setCurrentItem(initialPage, false)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            insets
        }
        dialog.setOnDismissListener {
            if (activeFullDialog === dialog) activeFullDialog = null
            AudioPlayerManager.removeListener(listener)
        }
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
        val st = AudioPlayerManager.getState()
        val remMs = st.sleepEndsAtMs - System.currentTimeMillis()
        val isMinActive = remMs > 0L
        val isEndTrack = st.sleepAtEndOfTrack
        val sub = when {
            isEndTrack -> "Will pause at end of current track"
            isMinActive -> "${((remMs + 59_999L) / 60_000L)} minute(s) remaining"
            else -> "Currently off"
        }
        val actions = mutableListOf(
            SheetAction(
                icon = "✕",
                title = "Off",
                subtitle = "Keep playing until stopped manually",
                isSelected = !isMinActive && !isEndTrack,
                onClick = { AudioPlayerManager.setSleepTimerMinutes(activity, 0) },
            ),
            SheetAction(
                icon = "⏭",
                title = "End of current track",
                subtitle = "Pause automatically when this track finishes",
                isSelected = isEndTrack,
                onClick = { AudioPlayerManager.setSleepAtEndOfTrack(activity, true) },
            ),
        )
        listOf(
            15 to "Pause automatically after 15 min",
            30 to "Pause automatically after 30 min",
            45 to "Pause automatically after 45 min",
            60 to "Pause automatically after 1 hour",
        ).forEach { (mins, desc) ->
            actions.add(
                SheetAction(
                    icon = "🌙",
                    title = "$mins minutes",
                    subtitle = desc,
                    isSelected = false,
                    onClick = { AudioPlayerManager.setSleepTimerMinutes(activity, mins) },
                ),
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

    private fun showCrossfadePickerSheet(activity: Activity, onChanged: () -> Unit = {}) {
        val currentMs = AudioPlayerManager.getCrossfadeMs(activity)
        val actions = AudioPlayerManager.CROSSFADE_OPTIONS_MS.map { ms ->
            val label = if (ms == 0) "Off" else "${ms / 1000}s"
            val desc = if (ms == 0) "Instant micro-fade (default)" else "Smooth ${ms / 1000}-second fade between tracks"
            SheetAction(
                icon = if (ms == currentMs) "✓" else "🔀",
                title = label,
                subtitle = desc,
                isSelected = ms == currentMs,
                onClick = {
                    AudioPlayerManager.setCrossfadeMs(activity, ms)
                    onChanged()
                },
            )
        }
        FileViewUi.showActionBottomSheet(
            context = activity,
            icon = "🔀",
            title = "Crossfade",
            subtitle = if (currentMs == 0) "Current: Off" else "Current: ${currentMs / 1000}s",
            actions = actions,
        )
    }

    private fun formatBandFreq(hz: Int): String {
        return if (hz >= 1000) {
            val khz = hz / 1000.0
            if (abs(khz - khz.toInt()) < 0.05) "${khz.toInt()} kHz" else String.format(Locale.US, "%.1f kHz", khz)
        } else {
            "$hz Hz"
        }
    }

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private fun showEqSheet(activity: Activity) {
        val d = { v: Int -> dp(activity, v) }
        val dialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar)
        val root = FrameLayout(activity).apply {
            setBackgroundColor(Color.parseColor("#B3000000"))
            setOnClickListener { dialog.dismiss() }
        }
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                setStroke(d(1), Color.parseColor("#1E293B"))
                cornerRadius = d(20).toFloat()
            }
            setPadding(d(18), d(16), d(18), d(20))
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ).apply {
                leftMargin = d(10)
                rightMargin = d(10)
                bottomMargin = d(12)
            }
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(12) }
        }
        header.addView(TextView(activity).apply {
            text = "🎛️ Equalizer"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val eqSwitch = Switch(activity).apply {
            isChecked = AudioPlayerManager.getEqEnabled(activity)
            setOnCheckedChangeListener { _, checked ->
                AudioPlayerManager.setEqEnabled(activity, checked)
            }
        }
        header.addView(eqSwitch)
        card.addView(header)

        val bandCount = AudioPlayerManager.getEqBandCount()
        val range = AudioPlayerManager.getEqLevelRange()
        val span = (range.last - range.first).coerceAtLeast(1)
        val bandSeekBars = mutableListOf<SeekBar>()
        val bandValueLabels = mutableListOf<TextView>()
        val presetButtons = mutableMapOf<String, TextView>()

        fun refreshPresetStyles(activePreset: String) {
            for ((name, tv) in presetButtons) {
                val sel = name == activePreset
                tv.background = FileViewUi.ripplePill(if (sel) "#2563EB" else "#1E293B", d(10).toFloat())
                tv.setTextColor(Color.parseColor(if (sel) "#FFFFFF" else "#CBD5E1"))
            }
        }

        fun refreshSliders() {
            val saved = AudioPlayerManager.getEqBandLevels(activity)
            for (i in 0 until bandSeekBars.size) {
                val v = saved.getOrElse(i) { 0 }.coerceIn(range.first, range.last)
                bandSeekBars[i].progress = (v - range.first).coerceIn(0, span)
                val db = v / 100.0
                bandValueLabels[i].text = String.format(Locale.US, "%+.1f dB", db)
            }
        }

        val presetRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for (preset in AudioPlayerManager.EQ_PRESETS) {
            val btn = FileViewUi.pillButton(
                context = activity,
                text = preset,
                bgHex = "#1E293B",
                textColorHex = "#CBD5E1",
                textSizeSp = 11.5f,
                padHDp = 11,
                padVDp = 6,
                radiusDp = 10,
                bold = true,
            ) {
                AudioPlayerManager.applyEqPreset(activity, preset)
                if (!eqSwitch.isChecked) {
                    eqSwitch.isChecked = true
                }
                refreshPresetStyles(preset)
                refreshSliders()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = d(6) }
            }
            presetButtons[preset] = btn
            presetRow.addView(btn)
        }
        card.addView(
            HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = d(12) }
                addView(presetRow)
            },
        )

        val bandsWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        for (i in 0 until bandCount) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = d(8) }
            }
            val freqLabel = TextView(activity).apply {
                text = formatBandFreq(AudioPlayerManager.getEqBandFreqHz(i))
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                layoutParams = LinearLayout.LayoutParams(d(62), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val valLabel = TextView(activity).apply {
                text = "+0.0 dB"
                setTextColor(Color.parseColor("#38BDF8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(d(58), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val sb = SeekBar(activity).apply {
                max = span
                progressTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
                thumbTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
                progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#1E293B"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        val levelMb = range.first + progress
                        valLabel.text = String.format(Locale.US, "%+.1f dB", levelMb / 100.0)
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {
                        val levelMb = range.first + (seekBar?.progress ?: 0)
                        AudioPlayerManager.setEqBandLevel(activity, i, levelMb)
                        if (!eqSwitch.isChecked) eqSwitch.isChecked = true
                        refreshPresetStyles("Custom")
                    }
                })
            }
            bandSeekBars.add(sb)
            bandValueLabels.add(valLabel)
            row.addView(freqLabel)
            row.addView(sb)
            row.addView(valLabel)
            bandsWrap.addView(row)
        }
        card.addView(
            ScrollView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                addView(bandsWrap)
            },
        )

        refreshPresetStyles(AudioPlayerManager.getEqPreset(activity))
        refreshSliders()

        card.addView(
            FileViewUi.pillButton(
                context = activity,
                text = "Done",
                bgHex = "#2563EB",
                textColorHex = "#FFFFFF",
                textSizeSp = 13f,
                padHDp = 16,
                padVDp = 9,
                radiusDp = 12,
                bold = true,
            ) { dialog.dismiss() }.apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = d(12) }
            },
        )

        root.addView(card)
        dialog.setContentView(root)
        dialog.show()
    }

    private fun showBookmarksSheet(activity: Activity) {
        val st = AudioPlayerManager.getState()
        val track = st.currentTrack ?: return
        val d = { v: Int -> dp(activity, v) }
        val dialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar)
        val root = FrameLayout(activity).apply {
            setBackgroundColor(Color.parseColor("#B3000000"))
            setOnClickListener { dialog.dismiss() }
        }
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                setStroke(d(1), Color.parseColor("#1E293B"))
                cornerRadius = d(20).toFloat()
            }
            setPadding(d(18), d(16), d(18), d(20))
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ).apply {
                leftMargin = d(10)
                rightMargin = d(10)
                bottomMargin = d(12)
            }
        }

        card.addView(TextView(activity).apply {
            text = "🔖 Bookmarks"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(2) }
        })
        card.addView(TextView(activity).apply {
            text = track.title
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(12) }
        })

        val listWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun renderBookmarks() {
            listWrap.removeAllViews()
            val items = LibraryStore.listTrackBookmarks(activity, track.id)
            if (items.isEmpty()) {
                listWrap.addView(TextView(activity).apply {
                    text = "No bookmarks yet for this track."
                    setTextColor(Color.parseColor("#64748B"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    gravity = Gravity.CENTER
                    setPadding(0, d(18), 0, d(18))
                })
                return
            }
            for (bm in items) {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = FileViewUi.ripplePill("#162036", d(10).toFloat())
                    setPadding(d(12), d(10), d(8), d(10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = d(6) }
                    setOnClickListener {
                        AudioPlayerManager.seekTo(bm.positionMs)
                        dialog.dismiss()
                    }
                }
                val col = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(TextView(activity).apply {
                    text = bm.note
                    setTextColor(Color.parseColor("#F1F5F9"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTypeface(typeface, Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                col.addView(TextView(activity).apply {
                    text = AudioPlayerManager.formatTimeMs(bm.positionMs)
                    setTextColor(Color.parseColor("#38BDF8"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                })
                val delBtn = roundTextButton(
                    context = activity,
                    text = "✕",
                    bgHex = "#1E293B",
                    textColorHex = "#FCA5A5",
                    textSizeSp = 12f,
                    widthDp = 32,
                    heightDp = 32,
                    radiusDp = 8,
                ) {
                    LibraryStore.removeTrackBookmark(activity, bm.id)
                    renderBookmarks()
                }
                row.addView(col)
                row.addView(delBtn)
                listWrap.addView(row)
            }
        }

        val addPos = AudioPlayerManager.getState().positionMs.coerceAtLeast(0)
        val addTimeStr = AudioPlayerManager.formatTimeMs(addPos)
        card.addView(
            FileViewUi.pillButton(
                context = activity,
                text = "+ Bookmark at $addTimeStr",
                bgHex = "#166534",
                textColorHex = "#FFFFFF",
                textSizeSp = 12.5f,
                padHDp = 14,
                padVDp = 9,
                radiusDp = 12,
                bold = true,
            ) {
                val curPos = AudioPlayerManager.getState().positionMs.coerceAtLeast(0)
                val defaultNote = "Bookmark · ${AudioPlayerManager.formatTimeMs(curPos)}"
                LibraryUi.promptTextDialog(activity, "Add Bookmark", defaultNote, "Note (optional)") { note ->
                    LibraryStore.addTrackBookmark(activity, track.id, curPos, note)
                    renderBookmarks()
                }
            }.apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = d(12) }
            },
        )

        renderBookmarks()
        card.addView(
            ScrollView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                addView(listWrap)
            },
        )

        root.addView(card)
        dialog.setContentView(root)
        dialog.show()
    }
}
