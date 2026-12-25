package dev.p2pbeam.app

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.R as MaterialR
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.io.InputStream
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

enum class FileViewMode(
    val key: String,
    val shortLabel: String,
    val icon: String,
    val title: String,
    val desc: String,
) {
    LIST("list", "List", "☰", "List View", "Balanced 2-line cards with quick action button"),
    COMPACT("compact", "Compact", "≡", "Compact View", "Dense single-line rows to fit more items"),
    DETAILS("details", "Details", "📋", "Details View", "Exact size, full timestamp & labeled action buttons"),
    GRID("grid", "Icons", "⊞", "Icon Grid", "Multi-column visual tiles with image thumbnails");

    companion object {
        fun fromKey(key: String?): FileViewMode =
            values().firstOrNull { it.key == key } ?: LIST
    }
}

data class SheetAction(
    val icon: String,
    val title: String,
    val subtitle: String? = null,
    val accentHex: String = "#162036",
    val strokeHex: String = "#2B3B5C",
    val titleColorHex: String = "#E8EEFC",
    val isSelected: Boolean = false,
    val iconResId: Int? = null,
    val iconBgHex: String? = null,
    val onClick: () -> Unit,
)

data class DisplayFileItem(
    val name: String,
    val isDir: Boolean,
    val sizeBytes: Long,
    val mtimeMs: Long,
    val isApk: Boolean,
    val icon: String,
    val typeLabel: String,
    val detailSubline: String,
    val primaryLabel: String?,
    val primaryBgHex: String,
    val showMoreButton: Boolean,
    val thumbKey: String? = null,
    val thumbLoader: (() -> Bitmap?)? = null,
    val onTap: () -> Unit,
    val onPrimaryClick: (() -> Unit)?,
    val onMoreClick: () -> Unit,
    val detailButtons: List<Pair<String, () -> Unit>> = emptyList(),
    val primaryIconResId: Int? = null,
    val primaryShowTextWithIcon: Boolean = false,
    val selectable: Boolean = false,
    val selected: Boolean = false,
    val onToggleSelect: (() -> Unit)? = null,
    val onLongPressSelect: (() -> Unit)? = null,
)

/**
 * Shared tactile UI primitives:
 * - Selectable multi-mode file browser renderer (List / Compact / Details / Icon Grid)
 * - Rounded dark BottomSheetDialog action & picker sheets
 */
object FileViewUi {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val thumbExecutor = Executors.newFixedThreadPool(2)
    private val thumbCache = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun configureDarkFullscreenDialog(dialog: Dialog, bgColor: Int) {
        val win = dialog.window ?: return
        win.setBackgroundDrawable(ColorDrawable(bgColor))
        win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        @Suppress("DEPRECATION")
        win.clearFlags(
            WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or
                WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION or
                WindowManager.LayoutParams.FLAG_FULLSCREEN,
        )
        win.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        win.statusBarColor = bgColor
        win.navigationBarColor = bgColor
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lp = win.attributes
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            win.attributes = lp
        }
        WindowCompat.setDecorFitsSystemWindows(win, false)
    }

    fun finalizeDarkFullscreenDialog(dialog: Dialog) {
        try {
            val win = dialog.window ?: return
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            val decor = win.peekDecorView() ?: return
            val ctrl = WindowCompat.getInsetsController(win, decor)
            ctrl.isAppearanceLightStatusBars = false
            ctrl.isAppearanceLightNavigationBars = false
        } catch (_: Exception) {}
    }

    fun rippleCard(
        fillHex: String,
        strokeHex: String,
        radiusPx: Float = 26f,
        strokeWidthPx: Int = 2,
    ): Drawable {
        val content = GradientDrawable().apply {
            cornerRadius = radiusPx
            setColor(Color.parseColor(fillHex))
            setStroke(strokeWidthPx, Color.parseColor(strokeHex))
        }
        val mask = GradientDrawable().apply {
            cornerRadius = radiusPx
            setColor(Color.WHITE)
        }
        return RippleDrawable(
            ColorStateList.valueOf(Color.parseColor("#33FFFFFF")),
            content,
            mask,
        )
    }

    fun ripplePill(fillHex: String, radiusPx: Float = 22f): Drawable {
        val content = GradientDrawable().apply {
            cornerRadius = radiusPx
            setColor(Color.parseColor(fillHex))
        }
        val mask = GradientDrawable().apply {
            cornerRadius = radiusPx
            setColor(Color.WHITE)
        }
        return RippleDrawable(
            ColorStateList.valueOf(Color.parseColor("#44FFFFFF")),
            content,
            mask,
        )
    }

    /**
     * Compact clickable pill without MaterialButton's implicit 48dp minHeight or vertical insets.
     */
    fun pillButton(
        context: Context,
        text: String,
        bgHex: String,
        textColorHex: String = "#E8EEFC",
        textSizeSp: Float = 12f,
        padHDp: Int = 10,
        padVDp: Int = 6,
        radiusDp: Int = 10,
        bold: Boolean = false,
        minWidthDp: Int = 0,
        minHeightDp: Int = 0,
        onClick: (() -> Unit)? = null,
    ): TextView {
        return TextView(context).apply {
            this.text = text
            textSize = textSizeSp
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            if (bold) setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(textColorHex))
            background = ripplePill(bgHex, dp(context, radiusDp).toFloat())
            isClickable = true
            isFocusable = true
            if (minWidthDp > 0) {
                val mw = dp(context, minWidthDp)
                minWidth = mw
                minimumWidth = mw
            }
            if (minHeightDp > 0) {
                val mh = dp(context, minHeightDp)
                minHeight = mh
                minimumHeight = mh
            }
            setPadding(dp(context, padHDp), dp(context, padVDp), dp(context, padHDp), dp(context, padVDp))
            if (onClick != null) setOnClickListener { onClick() }
        }
    }

    fun circleIconBadge(
        context: Context,
        iconResId: Int,
        bgHex: String,
        sizeDp: Int = 28,
        padDp: Int = 5,
    ): ImageView {
        val sizePx = dp(context, sizeDp)
        val padPx = dp(context, padDp)
        return ImageView(context).apply {
            setImageResource(iconResId)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(padPx, padPx, padPx, padPx)
            background = GradientDrawable().apply {
                cornerRadius = sizePx / 2f
                setColor(Color.parseColor(bgHex))
            }
        }
    }

    fun circleIconButton(
        context: Context,
        iconResId: Int,
        bgHex: String,
        sizeDp: Int = 38,
        contentDesc: String = "",
        onClick: () -> Unit,
    ): ImageView {
        val sizePx = dp(context, sizeDp)
        val padPx = dp(context, if (sizeDp <= 34) 7 else 8)
        return ImageView(context).apply {
            setImageResource(iconResId)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(padPx, padPx, padPx, padPx)
            contentDescription = contentDesc
            background = ripplePill(bgHex, sizePx / 2f)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            setOnClickListener { onClick() }
        }
    }

    fun iconPillButton(
        context: Context,
        iconResId: Int,
        text: String,
        bgHex: String,
        textColorHex: String = "#FFFFFF",
        textSizeSp: Float = 13f,
        padHDp: Int = 12,
        padVDp: Int = 8,
        radiusDp: Int = 12,
        iconSizeDp: Int = 16,
        bold: Boolean = true,
        minHeightDp: Int = 0,
        onClick: (() -> Unit)? = null,
    ): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = ripplePill(bgHex, dp(context, radiusDp).toFloat())
            isClickable = true
            isFocusable = true
            if (minHeightDp > 0) {
                minimumHeight = dp(context, minHeightDp)
            }
            setPadding(dp(context, padHDp), dp(context, padVDp), dp(context, padHDp), dp(context, padVDp))
            addView(ImageView(context).apply {
                setImageResource(iconResId)
                scaleType = ImageView.ScaleType.FIT_CENTER
                val icPx = dp(context, iconSizeDp)
                layoutParams = LinearLayout.LayoutParams(icPx, icPx).apply {
                    marginEnd = dp(context, 6)
                }
            })
            addView(TextView(context).apply {
                this.text = text
                textSize = textSizeSp
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                if (bold) setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(textColorHex))
            })
            if (onClick != null) setOnClickListener { onClick() }
        }
    }

    fun topRoundedBg(fillHex: String, strokeHex: String, radiusPx: Float = 44f): GradientDrawable {
        return GradientDrawable().apply {
            cornerRadii = floatArrayOf(radiusPx, radiusPx, radiusPx, radiusPx, 0f, 0f, 0f, 0f)
            setColor(Color.parseColor(fillHex))
            setStroke(2, Color.parseColor(strokeHex))
        }
    }

    fun showActionBottomSheet(
        context: Context,
        icon: String,
        title: String,
        subtitle: String?,
        actions: List<SheetAction>,
    ) {
        val dlg = BottomSheetDialog(context)
        val sheetRadius = dp(context, 22).toFloat()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = topRoundedBg("#0F172A", "#24324D", sheetRadius)
            setPadding(dp(context, 18), dp(context, 10), dp(context, 18), dp(context, 20))
        }

        // Drag handle pill
        val handle = View(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(context, 3).toFloat()
                setColor(Color.parseColor("#334155"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(context, 42), dp(context, 4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(context, 14)
            }
        }
        root.addView(handle)

        // Distinct non-clickable header block
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 4), 0, dp(context, 4), dp(context, 12))
        }
        val iconBadge = TextView(context).apply {
            text = icon
            textSize = 20f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(context, 12).toFloat()
                setColor(Color.parseColor("#1E293B"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(context, 42), dp(context, 42)).apply {
                marginEnd = dp(context, 12)
            }
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(context).apply {
            text = title
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F1F5F9"))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
        })
        if (!subtitle.isNullOrBlank()) {
            titleCol.addView(TextView(context).apply {
                text = subtitle
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setPadding(0, dp(context, 2), 0, 0)
            })
        }
        headerRow.addView(iconBadge)
        headerRow.addView(titleCol)
        root.addView(headerRow)

        root.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(context, 1),
            ).apply { bottomMargin = dp(context, 12) }
        })

        // Scrollable action cards
        val scroll = NestedScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val listCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val cardRadius = dp(context, 14).toFloat()
        for (act in actions) {
            val fill = if (act.isSelected) "#172554" else act.accentHex
            val stroke = if (act.isSelected) "#3B82F6" else act.strokeHex

            val card = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                background = rippleCard(fill, stroke, cardRadius, if (act.isSelected) 3 else 2)
                setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(context, 8) }
                setOnClickListener {
                    dlg.dismiss()
                    act.onClick()
                }
            }

            val badgeBgHex = act.iconBgHex ?: if (act.isSelected) "#1D4ED8" else "#0B1120"
            val actIcon: View = if (act.iconResId != null) {
                ImageView(context).apply {
                    setImageResource(act.iconResId)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    val p = dp(context, 7)
                    setPadding(p, p, p, p)
                    background = GradientDrawable().apply {
                        cornerRadius = dp(context, 18).toFloat()
                        setColor(Color.parseColor(badgeBgHex))
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(context, 36), dp(context, 36)).apply {
                        marginEnd = dp(context, 12)
                    }
                }
            } else {
                TextView(context).apply {
                    text = act.icon
                    textSize = 16f
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        cornerRadius = dp(context, 10).toFloat()
                        setColor(Color.parseColor(badgeBgHex))
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(context, 36), dp(context, 36)).apply {
                        marginEnd = dp(context, 12)
                    }
                }
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(context, 8)
                }
            }
            textCol.addView(TextView(context).apply {
                text = act.title
                textSize = 14.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(act.titleColorHex))
            })
            if (!act.subtitle.isNullOrBlank()) {
                textCol.addView(TextView(context).apply {
                    text = act.subtitle
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#94A3B8"))
                    setPadding(0, dp(context, 2), 0, 0)
                })
            }
            val trailTv = TextView(context).apply {
                text = if (act.isSelected) "✓" else "›"
                textSize = if (act.isSelected) 16f else 20f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(if (act.isSelected) "#60A5FA" else "#64748B"))
            }

            card.addView(actIcon)
            card.addView(textCol)
            card.addView(trailTv)
            listCol.addView(card)
        }

        scroll.addView(listCol)
        root.addView(scroll)

        val cancelBtn = pillButton(
            context = context,
            text = "Close",
            bgHex = "#1E293B",
            textColorHex = "#CBD5E1",
            textSizeSp = 14f,
            padHDp = 16,
            padVDp = 12,
            radiusDp = 14,
            bold = true,
        ) { dlg.dismiss() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context, 6) }
        }
        root.addView(cancelBtn)

        dlg.setContentView(root)
        dlg.setOnShowListener { dialogInterface ->
            val bsDialog = dialogInterface as? BottomSheetDialog ?: return@setOnShowListener
            val bottomSheet = bsDialog.findViewById<FrameLayout>(MaterialR.id.design_bottom_sheet)
            bottomSheet?.setBackgroundColor(Color.TRANSPARENT)
            bottomSheet?.let {
                BottomSheetBehavior.from(it).apply {
                    state = BottomSheetBehavior.STATE_EXPANDED
                    skipCollapsed = true
                }
            }
        }
        dlg.show()
    }

    fun renderFileItems(
        context: Context,
        container: LinearLayout,
        items: List<DisplayFileItem>,
        viewMode: FileViewMode,
        emptyMessage: String,
    ) {
        container.removeAllViews()
        if (items.isEmpty()) {
            container.addView(TextView(context).apply {
                text = emptyMessage
                textSize = 14f
                setTextColor(Color.parseColor("#8B9DC3"))
                setPadding(dp(context, 8), dp(context, 16), dp(context, 8), dp(context, 16))
            })
            return
        }

        when (viewMode) {
            FileViewMode.LIST -> renderListMode(context, container, items)
            FileViewMode.COMPACT -> renderCompactMode(context, container, items)
            FileViewMode.DETAILS -> renderDetailsMode(context, container, items)
            FileViewMode.GRID -> renderGridMode(context, container, items)
        }
    }

    private fun renderListMode(
        context: Context,
        container: LinearLayout,
        items: List<DisplayFileItem>,
    ) {
        val radius = dp(context, 14).toFloat()
        for (item in items) {
            val rowCard = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rippleCard(
                    if (item.selected) "#172554" else "#11192B",
                    if (item.selected) "#38BDF8" else "#1F2B45",
                    radius,
                )
                setPadding(dp(context, 12), dp(context, 11), dp(context, 10), dp(context, 11))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(context, 8) }
            }

            if (item.selectable) {
                rowCard.addView(
                    CheckBox(context).apply {
                        isChecked = item.selected
                        buttonTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
                        setPadding(0, 0, dp(context, 6), 0)
                        setOnClickListener { item.onToggleSelect?.invoke() ?: item.onTap() }
                    },
                )
            }

            val tapArea = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(context, 6)
                }
                setOnClickListener { item.onTap() }
                setOnLongClickListener {
                    if (item.onLongPressSelect != null) {
                        item.onLongPressSelect.invoke()
                        true
                    } else {
                        item.onMoreClick()
                        true
                    }
                }
            }

            val iconTv = TextView(context).apply {
                text = item.icon
                textSize = 20f
                setPadding(0, 0, dp(context, 10), 0)
            }
            val thumbKey = item.thumbKey
            val thumbLoader = item.thumbLoader
            if (thumbKey != null && thumbLoader != null) {
                val thumbSize = dp(context, 40)
                val thumbFrame = FrameLayout(context).apply {
                    layoutParams = LinearLayout.LayoutParams(thumbSize, thumbSize).apply {
                        marginEnd = dp(context, 10)
                    }
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#162036"))
                        cornerRadius = dp(context, 8).toFloat()
                    }
                    clipToOutline = true
                }
                iconTv.setPadding(0, 0, 0, 0)
                iconTv.gravity = Gravity.CENTER
                iconTv.layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                val thumbIv = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    tag = thumbKey
                    visibility = View.GONE
                }
                val cached = thumbCache.get(thumbKey)
                if (cached != null) {
                    thumbIv.setImageBitmap(cached)
                    thumbIv.visibility = View.VISIBLE
                    iconTv.visibility = View.GONE
                } else {
                    thumbExecutor.execute {
                        val bmp = runCatching { thumbLoader() }.getOrNull()
                        if (bmp != null) {
                            thumbCache.put(thumbKey, bmp)
                            mainHandler.post {
                                if (thumbIv.tag == thumbKey) {
                                    thumbIv.setImageBitmap(bmp)
                                    thumbIv.visibility = View.VISIBLE
                                    iconTv.visibility = View.GONE
                                }
                            }
                        }
                    }
                }
                thumbFrame.addView(iconTv)
                thumbFrame.addView(thumbIv)
                tapArea.addView(thumbFrame)
            } else {
                tapArea.addView(iconTv)
            }
            val infoCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            infoCol.addView(TextView(context).apply {
                text = item.name
                textSize = 14.5f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setTextColor(Color.parseColor("#E8EEFC"))
            })
            val meta = formatShortMeta(item)
            infoCol.addView(TextView(context).apply {
                text = meta
                textSize = 11.5f
                setTextColor(Color.parseColor(if (item.isApk) "#FBBF24" else "#8B9DC3"))
                setPadding(0, dp(context, 2), 0, 0)
            })
            tapArea.addView(infoCol)
            rowCard.addView(tapArea)

            addQuickAndMoreButtons(context, rowCard, item, compact = false)
            container.addView(rowCard)
        }
    }

    private fun renderCompactMode(
        context: Context,
        container: LinearLayout,
        items: List<DisplayFileItem>,
    ) {
        val radius = dp(context, 10).toFloat()
        for (item in items) {
            val rowCard = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rippleCard(
                    if (item.selected) "#172554" else "#0F172A",
                    if (item.selected) "#38BDF8" else "#1C2742",
                    radius,
                )
                setPadding(dp(context, 10), dp(context, 6), dp(context, 8), dp(context, 6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(context, 5) }
            }

            if (item.selectable) {
                rowCard.addView(
                    CheckBox(context).apply {
                        isChecked = item.selected
                        buttonTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
                        setPadding(0, 0, dp(context, 4), 0)
                        setOnClickListener { item.onToggleSelect?.invoke() ?: item.onTap() }
                    },
                )
            }

            val tapArea = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(context, 6)
                }
                setOnClickListener { item.onTap() }
                setOnLongClickListener {
                    if (item.onLongPressSelect != null) {
                        item.onLongPressSelect.invoke()
                        true
                    } else {
                        item.onMoreClick()
                        true
                    }
                }
            }

            tapArea.addView(TextView(context).apply {
                text = item.icon
                textSize = 15f
                setPadding(0, 0, dp(context, 8), 0)
            })
            tapArea.addView(TextView(context).apply {
                text = item.name
                textSize = 13.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setTextColor(Color.parseColor(if (item.isApk) "#FDE68A" else "#E8EEFC"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(context, 6)
                }
            })
            tapArea.addView(TextView(context).apply {
                text = if (item.isDir) "DIR" else TransferManager.fmtBytes(item.sizeBytes)
                textSize = 11f
                setTextColor(Color.parseColor("#8B9DC3"))
            })

            rowCard.addView(tapArea)
            addQuickAndMoreButtons(context, rowCard, item, compact = true)
            container.addView(rowCard)
        }
    }

    private fun renderDetailsMode(
        context: Context,
        container: LinearLayout,
        items: List<DisplayFileItem>,
    ) {
        val radius = dp(context, 14).toFloat()
        val intFmt = NumberFormat.getIntegerInstance(Locale.US)

        for (item in items) {
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = rippleCard(
                    if (item.selected) "#172554" else "#11192B",
                    if (item.selected) "#38BDF8" else "#24324D",
                    radius,
                )
                setPadding(dp(context, 13), dp(context, 12), dp(context, 13), dp(context, 11))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(context, 10) }
                setOnClickListener { item.onTap() }
                setOnLongClickListener {
                    if (item.onLongPressSelect != null) {
                        item.onLongPressSelect.invoke()
                        true
                    } else {
                        item.onMoreClick()
                        true
                    }
                }
            }

            // Title row with type pill badge
            val topRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(TextView(context).apply {
                text = item.icon
                textSize = 20f
                setPadding(0, 0, dp(context, 8), 0)
            })
            topRow.addView(TextView(context).apply {
                text = item.name
                textSize = 14.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#F1F5F9"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(context, 8)
                }
            })
            val badgeBg = when {
                item.isDir -> "#312E81"
                item.isApk -> "#78350F"
                else -> "#1E293B"
            }
            val badgeFg = when {
                item.isDir -> "#C7D2FE"
                item.isApk -> "#FDE68A"
                else -> "#CBD5E1"
            }
            topRow.addView(TextView(context).apply {
                text = item.typeLabel
                textSize = 10.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(badgeFg))
                background = GradientDrawable().apply {
                    cornerRadius = dp(context, 8).toFloat()
                    setColor(Color.parseColor(badgeBg))
                }
                setPadding(dp(context, 8), dp(context, 3), dp(context, 8), dp(context, 3))
            })
            card.addView(topRow)

            // Exact metadata lines
            val sizeStr = if (item.isDir) {
                "Type: Directory"
            } else {
                "Size: ${TransferManager.fmtBytes(item.sizeBytes)} (${intFmt.format(item.sizeBytes)} B)"
            }
            val fullDate = formatFullDate(item.mtimeMs)
            val line2 = if (fullDate.isNotEmpty()) "$sizeStr • Modified: $fullDate" else sizeStr
            card.addView(TextView(context).apply {
                text = line2
                textSize = 11.5f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, dp(context, 6), 0, 0)
            })

            if (item.detailSubline.isNotBlank()) {
                card.addView(TextView(context).apply {
                    text = item.detailSubline
                    textSize = 11f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setTextColor(Color.parseColor("#64748B"))
                    setPadding(0, dp(context, 2), 0, 0)
                })
            }

            // Explicit labeled tactile buttons row
            if (item.detailButtons.isNotEmpty()) {
                val btnScroll = HorizontalScrollView(context).apply {
                    isHorizontalScrollBarEnabled = false
                    isFillViewport = true
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(context, 9) }
                }
                val btnRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                for ((idx, pair) in item.detailButtons.withIndex()) {
                    val (label, action) = pair
                    val useIcon = if (item.isDir) {
                        (idx == 1 && item.primaryIconResId != null)
                    } else {
                        (idx == 0 && item.primaryIconResId != null)
                    }
                    val btnBg = when {
                        useIcon -> item.primaryBgHex
                        !item.isDir && idx == 0 -> item.primaryBgHex
                        else -> "#24324D"
                    }
                    val btn: View = if (useIcon) {
                        iconPillButton(
                            context = context,
                            iconResId = item.primaryIconResId!!,
                            text = label,
                            bgHex = btnBg,
                            textColorHex = "#FFFFFF",
                            textSizeSp = 11.5f,
                            padHDp = 11,
                            padVDp = 6,
                            radiusDp = 10,
                            iconSizeDp = 14,
                            bold = true,
                        ) { action() }
                    } else {
                        pillButton(
                            context = context,
                            text = label,
                            bgHex = btnBg,
                            textColorHex = "#FFFFFF",
                            textSizeSp = 11.5f,
                            padHDp = 11,
                            padVDp = 6,
                            radiusDp = 10,
                            bold = (idx == 0),
                        ) { action() }
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            if (idx < item.detailButtons.size - 1) marginEnd = dp(context, 6)
                        }
                    }
                    btnRow.addView(btn)
                }
                btnScroll.addView(btnRow)
                card.addView(btnScroll)
            }

            container.addView(card)
        }
    }

    private fun renderGridMode(
        context: Context,
        container: LinearLayout,
        items: List<DisplayFileItem>,
    ) {
        val widthDp = context.resources.configuration.screenWidthDp
        val cols = when {
            widthDp >= 600 -> 4
            widthDp < 360 -> 2
            else -> 3
        }
        val tileRadius = dp(context, 14).toFloat()
        val gap = dp(context, 8)
        val rows = items.chunked(cols)

        for (rowItems in rows) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = gap }
            }

            for (cIdx in 0 until cols) {
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (cIdx < cols - 1) marginEnd = gap
                }
                if (cIdx >= rowItems.size) {
                    row.addView(View(context).apply {
                        visibility = View.INVISIBLE
                        layoutParams = lp
                    })
                    continue
                }

                val item = rowItems[cIdx]
                val tile = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    isClickable = true
                    isFocusable = true
                    background = rippleCard(
                        if (item.selected) "#172554" else "#11192B",
                        if (item.selected) "#38BDF8" else "#1F2B45",
                        tileRadius,
                    )
                    setPadding(dp(context, 8), dp(context, 8), dp(context, 8), dp(context, 8))
                    layoutParams = lp
                    setOnClickListener { item.onTap() }
                    setOnLongClickListener {
                        if (item.onLongPressSelect != null) {
                            item.onLongPressSelect.invoke()
                            true
                        } else {
                            item.onMoreClick()
                            true
                        }
                    }
                }

                val thumbFrame = FrameLayout(context).apply {
                    background = GradientDrawable().apply {
                        cornerRadius = dp(context, 10).toFloat()
                        setColor(Color.parseColor("#0B1120"))
                    }
                    clipToOutline = true
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(context, 68),
                    ).apply { bottomMargin = dp(context, 6) }
                }

                val bigIcon = TextView(context).apply {
                    text = item.icon
                    textSize = 28f
                    gravity = Gravity.CENTER
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                }
                val thumbIv = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    visibility = View.GONE
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                }
                val cornerBadge = TextView(context).apply {
                    text = item.typeLabel
                    textSize = 9f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(if (item.isApk) "#FDE68A" else "#E2E8F0"))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(context, 6).toFloat()
                        setColor(Color.parseColor(if (item.isApk) "#92400E" else "#CC1E293B"))
                    }
                    setPadding(dp(context, 5), dp(context, 2), dp(context, 5), dp(context, 2))
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP or Gravity.END,
                    ).apply {
                        topMargin = dp(context, 4)
                        marginEnd = dp(context, 4)
                    }
                }
                thumbFrame.addView(bigIcon)
                thumbFrame.addView(thumbIv)
                thumbFrame.addView(cornerBadge)

                val key = item.thumbKey
                val loader = item.thumbLoader
                if (key != null && loader != null) {
                    val cached = thumbCache.get(key)
                    if (cached != null) {
                        thumbIv.setImageBitmap(cached)
                        thumbIv.visibility = View.VISIBLE
                        bigIcon.visibility = View.GONE
                    } else {
                        thumbIv.tag = key
                        thumbExecutor.execute {
                            val bmp = try {
                                loader()
                            } catch (_: Throwable) {
                                null
                            }
                            if (bmp != null) {
                                thumbCache.put(key, bmp)
                                mainHandler.post {
                                    if (thumbIv.tag == key) {
                                        thumbIv.setImageBitmap(bmp)
                                        thumbIv.visibility = View.VISIBLE
                                        bigIcon.visibility = View.GONE
                                    }
                                }
                            }
                        }
                    }
                }

                val nameTv = TextView(context).apply {
                    text = item.name
                    textSize = 12f
                    gravity = Gravity.CENTER_HORIZONTAL
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setTextColor(Color.parseColor("#E8EEFC"))
                    minLines = 2
                }
                val sizeTv = TextView(context).apply {
                    text = if (item.isDir) "Folder" else TransferManager.fmtBytes(item.sizeBytes)
                    textSize = 10f
                    gravity = Gravity.CENTER_HORIZONTAL
                    setTextColor(Color.parseColor(if (item.isApk) "#FBBF24" else "#8B9DC3"))
                    setPadding(0, dp(context, 3), 0, 0)
                }

                tile.addView(thumbFrame)
                tile.addView(nameTv)
                tile.addView(sizeTv)
                row.addView(tile)
            }
            container.addView(row)
        }
    }

    private fun addQuickAndMoreButtons(
        context: Context,
        rowCard: LinearLayout,
        item: DisplayFileItem,
        compact: Boolean,
    ) {
        val rad = if (compact) 9 else 11
        val minW = if (compact) 34 else 40
        val minH = if (compact) 32 else 38
        val moreMinW = if (compact) 32 else 36

        if (item.primaryIconResId != null && item.onPrimaryClick != null) {
            if (item.primaryShowTextWithIcon && !item.primaryLabel.isNullOrBlank()) {
                rowCard.addView(
                    iconPillButton(
                        context = context,
                        iconResId = item.primaryIconResId,
                        text = item.primaryLabel,
                        bgHex = item.primaryBgHex,
                        textColorHex = "#FFFFFF",
                        textSizeSp = if (compact) 11.5f else 12.5f,
                        padHDp = if (compact) 8 else 10,
                        padVDp = if (compact) 5 else 7,
                        radiusDp = rad,
                        iconSizeDp = if (compact) 14 else 16,
                        bold = true,
                        minHeightDp = minH,
                    ) { item.onPrimaryClick.invoke() },
                )
            } else {
                rowCard.addView(
                    circleIconButton(
                        context = context,
                        iconResId = item.primaryIconResId,
                        bgHex = item.primaryBgHex,
                        sizeDp = if (compact) 32 else 38,
                        contentDesc = item.primaryLabel ?: "",
                    ) { item.onPrimaryClick.invoke() },
                )
            }
        } else if (item.primaryLabel != null && item.onPrimaryClick != null) {
            rowCard.addView(
                pillButton(
                    context = context,
                    text = item.primaryLabel,
                    bgHex = item.primaryBgHex,
                    textColorHex = "#FFFFFF",
                    textSizeSp = if (compact) 13f else 15f,
                    padHDp = if (compact) 10 else 12,
                    padVDp = if (compact) 5 else 7,
                    radiusDp = rad,
                    bold = true,
                    minWidthDp = minW,
                    minHeightDp = minH,
                ) { item.onPrimaryClick.invoke() },
            )
        }

        if (item.showMoreButton) {
            rowCard.addView(
                pillButton(
                    context = context,
                    text = "⋮",
                    bgHex = "#1E293B",
                    textColorHex = "#E8EEFC",
                    textSizeSp = if (compact) 15f else 17f,
                    padHDp = if (compact) 8 else 10,
                    padVDp = if (compact) 5 else 7,
                    radiusDp = rad,
                    bold = true,
                    minWidthDp = moreMinW,
                    minHeightDp = minH,
                ) { item.onMoreClick() }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginStart = dp(context, if (compact) 6 else 7) }
                },
            )
        }
    }

    fun decodeScaledBitmap(streamOpener: () -> InputStream?, maxDimPx: Int = 180): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            streamOpener()?.use { BitmapFactory.decodeStream(it, null, opts) }
            val w = opts.outWidth
            val h = opts.outHeight
            if (w <= 0 || h <= 0) return null

            var sample = 1
            while (w / sample > maxDimPx * 2 || h / sample > maxDimPx * 2) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            streamOpener()?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
        } catch (_: Throwable) {
            null
        }
    }

    private fun formatShortMeta(item: DisplayFileItem): String {
        val dateStr = formatShortDate(item.mtimeMs)
        return if (item.isDir) {
            if (dateStr.isNotEmpty()) "Folder • $dateStr" else "Folder"
        } else {
            val base = if (dateStr.isNotEmpty()) {
                "${TransferManager.fmtBytes(item.sizeBytes)} • $dateStr"
            } else {
                TransferManager.fmtBytes(item.sizeBytes)
            }
            if (item.isApk) "$base • APK" else base
        }
    }

    private fun formatShortDate(ms: Long): String {
        if (ms <= 0L) return ""
        return try {
            SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()).format(Date(ms))
        } catch (_: Exception) {
            ""
        }
    }

    private fun formatFullDate(ms: Long): String {
        if (ms <= 0L) return ""
        return try {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
        } catch (_: Exception) {
            ""
        }
    }

    fun createDarkCardDialog(
        context: Context,
        content: View,
        cancelable: Boolean = true,
    ): Dialog {
        val outer = FrameLayout(context).apply {
            setPadding(dp(context, 16), dp(context, 24), dp(context, 16), dp(context, 24))
            val card = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(context, 20).toFloat()
                    setColor(Color.parseColor("#0F172A"))
                    setStroke(dp(context, 1), Color.parseColor("#24324D"))
                }
                addView(
                    content,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            addView(
                card,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        return Dialog(context).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCancelable(cancelable)
            setCanceledOnTouchOutside(cancelable)
            setContentView(outer)
            window?.let { win ->
                win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                win.setDimAmount(0.72f)
                win.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            }
        }
    }

    fun boundedScrollView(context: Context, maxHeightPx: Int): ScrollView {
        return object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cappedSpec = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, cappedSpec)
            }
        }.apply {
            isVerticalScrollBarEnabled = true
        }
    }

    fun styledDarkEditText(
        context: Context,
        initial: String = "",
        hint: String = "",
        multiline: Boolean = false,
    ): EditText {
        val rad = dp(context, 12).toFloat()
        val focusedBg = GradientDrawable().apply {
            cornerRadius = rad
            setColor(Color.parseColor("#090E1A"))
            setStroke((dp(context, 3) + 1) / 2, Color.parseColor("#38BDF8"))
        }
        val unfocusedBg = GradientDrawable().apply {
            cornerRadius = rad
            setColor(Color.parseColor("#090E1A"))
            setStroke(dp(context, 1), Color.parseColor("#2B3B5C"))
        }
        val states = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focusedBg)
            addState(intArrayOf(), unfocusedBg)
        }
        return EditText(context).apply {
            this.hint = hint
            if (initial.isNotEmpty()) setText(initial)
            setTextColor(Color.parseColor("#F1F5F9"))
            setHintTextColor(Color.parseColor("#64748B"))
            textSize = 15f
            background = states
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
            if (multiline) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minLines = 2
                maxLines = 4
            } else {
                setSingleLine(true)
                imeOptions = EditorInfo.IME_ACTION_DONE
            }
        }
    }

    fun showTextInputDialog(
        context: Context,
        title: String,
        subtitle: String? = null,
        initial: String = "",
        hint: String = "",
        positiveLabel: String = "Save",
        negativeLabel: String = "Cancel",
        selectAll: Boolean = false,
        multiline: Boolean = false,
        onConfirm: (String) -> Unit,
    ): Dialog {
        val d = { v: Int -> dp(context, v) }
        val input = styledDarkEditText(context, initial = initial, hint = hint, multiline = multiline)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(20), d(20), d(20), d(18))
        }
        root.addView(TextView(context).apply {
            text = title
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
        })
        if (!subtitle.isNullOrBlank()) {
            root.addView(TextView(context).apply {
                text = subtitle
                textSize = 13f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, d(6), 0, 0)
            })
        }
        root.addView(
            input,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = d(14)
                bottomMargin = d(18)
            },
        )
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val dlg = createDarkCardDialog(context, root)
        val submit = {
            val value = input.text.toString().trim()
            dlg.dismiss()
            onConfirm(value)
        }
        btnRow.addView(
            pillButton(
                context = context,
                text = negativeLabel,
                bgHex = "#1E293B",
                textColorHex = "#CBD5E1",
                textSizeSp = 13f,
                padHDp = 16,
                padVDp = 10,
                radiusDp = 11,
                bold = true,
            ) { dlg.dismiss() }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = d(10) }
            },
        )
        btnRow.addView(
            pillButton(
                context = context,
                text = positiveLabel,
                bgHex = "#2563EB",
                textColorHex = "#FFFFFF",
                textSizeSp = 13f,
                padHDp = 18,
                padVDp = 10,
                radiusDp = 11,
                bold = true,
            ) { submit() },
        )
        root.addView(btnRow)

        if (!multiline) {
            input.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    submit()
                    true
                } else {
                    false
                }
            }
        }
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dlg.setOnShowListener {
            input.requestFocus()
            if (initial.isNotEmpty()) {
                if (selectAll) {
                    input.setSelection(0, initial.length)
                } else {
                    input.setSelection(initial.length)
                }
            }
        }
        dlg.show()
        return dlg
    }
}
