package dev.p2pbeam.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.R as MaterialR
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.io.File
import java.util.Locale

data class AirDriveSheetConfig(
    val isSharingActive: Boolean,
    val isConnectedSession: Boolean,
    val connectedHost: String,
    val initialDir: String,
    val initialMode: String,
    val initialAutoStopMins: Int,
    val initialAllowPcAirDrive: Boolean,
    val activeShareDir: String,
    val activeShareMode: String,
    val activeShareExpiresAtMs: Long,
    val currentLocalDir: String?,
    val hasAllFilesPermission: Boolean,
    val volumes: List<StorageVolumeInfo>,
    val downloadsDir: String,
    val cameraDir: String,
    val formatDirLabel: (String) -> String,
    val onGrantAllFiles: () -> Unit,
    val onPickMoreFolder: (currentDraftDir: String, onPicked: (String) -> Unit) -> Unit,
    val onStartShare: (dir: String, mode: String, ttlMins: Int, allowPc: Boolean) -> Unit,
    val onApplyChanges: (dir: String, mode: String, ttlMins: Int, allowPc: Boolean) -> Unit,
    val onStopShare: () -> Unit,
    val onShowQr: () -> Unit,
    val onOpenSecurity: () -> Unit,
)

object AirDriveSheetUi {

    private fun styleChip(context: Context, tv: TextView, selected: Boolean, activeBg: String = "#2563EB") {
        val r = FileViewUi.dp(context, 10).toFloat()
        tv.background = FileViewUi.ripplePill(if (selected) activeBg else "#1E293B", r)
        tv.setTextColor(if (selected) Color.WHITE else Color.parseColor("#CBD5E1"))
    }

    private fun sectionLabel(context: Context, text: String): TextView = TextView(context).apply {
        this.text = text
        textSize = 11f
        setTypeface(null, Typeface.BOLD)
        setTextColor(Color.parseColor("#64748B"))
        setPadding(FileViewUi.dp(context, 2), FileViewUi.dp(context, 6), 0, FileViewUi.dp(context, 6))
    }

    fun show(context: Context, config: AirDriveSheetConfig) {
        val d = { v: Int -> FileViewUi.dp(context, v) }
        val dlg = BottomSheetDialog(context)

        var draftDir = config.initialDir.trim().ifBlank { config.downloadsDir }
        var draftMode = config.initialMode.ifBlank { "readonly" }
        var draftTtlMins = config.initialAutoStopMins
        var draftAllowPc = config.initialAllowPcAirDrive

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = FileViewUi.topRoundedBg("#0F172A", "#24324D", d(22).toFloat())
            setPadding(d(18), d(10), d(18), d(18))
        }

        // Handle pill
        root.addView(View(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = d(3).toFloat()
                setColor(Color.parseColor("#334155"))
            }
            layoutParams = LinearLayout.LayoutParams(d(42), d(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = d(12)
            }
        })

        // Header
        val remText = if (config.isSharingActive) AuthGuardUi.formatRemainingTime(config.activeShareExpiresAtMs) else ""
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(2), 0, d(2), d(10))
        }
        headerRow.addView(TextView(context).apply {
            text = "📡"
            textSize = 20f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = d(12).toFloat()
                setColor(Color.parseColor("#1E293B"))
            }
            layoutParams = LinearLayout.LayoutParams(d(40), d(40)).apply { marginEnd = d(12) }
        })
        val headerCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = d(8) }
        }
        headerCol.addView(TextView(context).apply {
            text = "Phone Air-Drive"
            textSize = 16.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F1F5F9"))
        })
        headerCol.addView(TextView(context).apply {
            text = if (config.isSharingActive) {
                "Active: ${config.formatDirLabel(config.activeShareDir)} (${config.activeShareMode.uppercase(Locale.US)})"
            } else if (config.isConnectedSession) {
                "Pick drive/folder, access & timer for ${config.connectedHost}"
            } else {
                "Pick drive/folder, access mode & auto-stop timer"
            }
            textSize = 12f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setTextColor(Color.parseColor("#94A3B8"))
        })
        val statusPill = TextView(context).apply {
            text = if (config.isSharingActive) {
                if (remText.isNotBlank()) "LIVE • $remText" else "LIVE"
            } else {
                "OFF"
            }
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(if (config.isSharingActive) "#86EFAC" else "#94A3B8"))
            background = GradientDrawable().apply {
                cornerRadius = d(10).toFloat()
                setColor(Color.parseColor(if (config.isSharingActive) "#166534" else "#1E293B"))
            }
            setPadding(d(9), d(4), d(9), d(4))
        }
        headerRow.addView(headerCol)
        headerRow.addView(statusPill)
        root.addView(headerRow)

        root.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, d(1)).apply {
                bottomMargin = d(8)
            }
        })

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val bodyCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        if (!config.hasAllFilesPermission) {
            bodyCol.addView(FileViewUi.pillButton(
                context = context,
                text = "🔓 Grant Full Storage Access (Internal & SD Card)",
                bgHex = "#3A260C",
                textColorHex = "#FDE68A",
                textSizeSp = 12f,
                padHDp = 12,
                padVDp = 9,
                radiusDp = 11,
                bold = true,
            ) {
                dlg.dismiss()
                config.onGrantAllFiles()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = d(8) }
            })
        }

        // Section 1: Folder / Drive quick chips
        bodyCol.addView(sectionLabel(context, "1. FOLDER TO SHARE"))

        val folderChipScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(8) }
        }
        val folderChipRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val folderChipRefs = mutableListOf<Pair<String, TextView>>()

        val previewLabelTv = TextView(context).apply {
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E8EEFC"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        val previewPathTv = TextView(context).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#94A3B8"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            setPadding(0, d(2), 0, 0)
        }
        val btnApply = FileViewUi.pillButton(
            context = context,
            text = "↻ Apply Changes (Keep Same QR)",
            bgHex = "#2563EB",
            textColorHex = "#FFFFFF",
            textSizeSp = 13.5f,
            padHDp = 14,
            padVDp = 11,
            radiusDp = 12,
            bold = true,
        ) {
            dlg.dismiss()
            config.onApplyChanges(draftDir, draftMode, draftTtlMins, draftAllowPc)
        }

        val modeChips = mutableListOf<Pair<String, TextView>>()
        val ttlChips = mutableListOf<Pair<Int, TextView>>()
        val modeDescTv = TextView(context).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#93C5FD"))
            setPadding(d(2), d(4), 0, d(4))
        }

        lateinit var refreshUi: () -> Unit

        fun addFolderChip(label: String, targetPath: String) {
            val clean = File(targetPath).absolutePath
            val tv = FileViewUi.pillButton(
                context = context,
                text = label,
                bgHex = "#1E293B",
                textSizeSp = 12f,
                padHDp = 11,
                padVDp = 8,
                radiusDp = 10,
                bold = true,
            ) {
                draftDir = clean
                refreshUi()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = d(6) }
            }
            folderChipRefs.add(clean to tv)
            folderChipRow.addView(tv)
        }

        val curLocal = config.currentLocalDir?.trim().orEmpty()
        if (curLocal.isNotBlank() && File(curLocal).isDirectory) {
            addFolderChip("📁 This Folder", curLocal)
        }
        config.volumes.forEach { vol ->
            val icon = if (vol.isPrimary) "📱 Internal" else "💾 ${vol.label}"
            addFolderChip(icon, vol.rootDir.absolutePath)
        }
        if (config.downloadsDir.isNotBlank()) {
            addFolderChip("📥 Downloads", config.downloadsDir)
        }
        if (config.cameraDir.isNotBlank() && File(config.cameraDir).isDirectory) {
            addFolderChip("📷 Camera", config.cameraDir)
        }
        val btnMoreFolders = FileViewUi.pillButton(
            context = context,
            text = "📂 More…",
            bgHex = "#24324D",
            textColorHex = "#E2E8F0",
            textSizeSp = 12f,
            padHDp = 11,
            padVDp = 8,
            radiusDp = 10,
            bold = true,
        ) {
            config.onPickMoreFolder(draftDir) { picked ->
                draftDir = picked
                refreshUi()
            }
        }
        folderChipRow.addView(btnMoreFolders)
        folderChipScroll.addView(folderChipRow)
        bodyCol.addView(folderChipScroll)

        val folderPreviewCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = d(12).toFloat()
                setColor(Color.parseColor("#0B1120"))
                setStroke(2, Color.parseColor("#1F2B45"))
            }
            setPadding(d(12), d(9), d(12), d(9))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(8) }
            addView(previewLabelTv)
            addView(previewPathTv)
        }
        bodyCol.addView(folderPreviewCard)

        // Section 2: Access Mode
        bodyCol.addView(sectionLabel(context, "2. ACCESS MODE"))
        val modeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val modesSpec = listOf(
            "readonly" to "👁 Read-Only",
            "upload" to "⬆ + Upload",
            "full" to "🛠 Full",
        )
        modesSpec.forEachIndexed { idx, (key, title) ->
            val tv = FileViewUi.pillButton(
                context = context,
                text = title,
                bgHex = "#1E293B",
                textSizeSp = 12.5f,
                padHDp = 8,
                padVDp = 9,
                radiusDp = 10,
                bold = true,
            ) {
                draftMode = key
                refreshUi()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < modesSpec.lastIndex) marginEnd = d(6)
                }
            }
            modeChips.add(key to tv)
            modeRow.addView(tv)
        }
        bodyCol.addView(modeRow)
        bodyCol.addView(modeDescTv)

        // Section 3: Auto-Stop Timer
        bodyCol.addView(sectionLabel(context, "3. AUTO-STOP TIMER"))
        val ttlRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(8) }
        }
        val ttlSpec = listOf(15 to "15m", 30 to "30m", 60 to "1h", 0 to "Manual")
        ttlSpec.forEachIndexed { idx, (mins, label) ->
            val tv = FileViewUi.pillButton(
                context = context,
                text = label,
                bgHex = "#1E293B",
                textSizeSp = 12f,
                padHDp = 6,
                padVDp = 8,
                radiusDp = 10,
                bold = true,
            ) {
                draftTtlMins = mins
                refreshUi()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < ttlSpec.lastIndex) marginEnd = d(6)
                }
            }
            ttlChips.add(mins to tv)
            ttlRow.addView(tv)
        }
        bodyCol.addView(ttlRow)

        if (config.isConnectedSession) {
            bodyCol.addView(CheckBox(context).apply {
                text = "Allow ${config.connectedHost} to Web View / Map Drive"
                isChecked = draftAllowPc
                textSize = 12.5f
                setTextColor(Color.parseColor("#CBD5E1"))
                buttonTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
                setPadding(d(4), d(2), 0, d(6))
                setOnCheckedChangeListener { _, checked ->
                    draftAllowPc = checked
                    refreshUi()
                }
            })
        }

        scroll.addView(bodyCol)
        root.addView(scroll)

        // Bottom Actions
        val footerCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, d(10), 0, 0)
        }
        if (!config.isSharingActive) {
            val startLabel = if (config.isConnectedSession) {
                "📡 Start Sharing to PC (Map Drive)"
            } else {
                "📡 Start Sharing (Show QR)"
            }
            footerCol.addView(FileViewUi.pillButton(
                context = context,
                text = startLabel,
                bgHex = "#10B981",
                textColorHex = "#042F2E",
                textSizeSp = 14.5f,
                padHDp = 14,
                padVDp = 12,
                radiusDp = 12,
                bold = true,
            ) {
                dlg.dismiss()
                config.onStartShare(draftDir, draftMode, draftTtlMins, draftAllowPc)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = d(8) }
            })
            val secRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            secRow.addView(FileViewUi.pillButton(
                context = context,
                text = "🔐 Share Security",
                bgHex = "#1E293B",
                textColorHex = "#CBD5E1",
                textSizeSp = 13f,
                padHDp = 10,
                padVDp = 10,
                radiusDp = 11,
                bold = true,
            ) {
                dlg.dismiss()
                config.onOpenSecurity()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply { marginEnd = d(8) }
            })
            secRow.addView(FileViewUi.pillButton(
                context = context,
                text = "Close",
                bgHex = "#1E293B",
                textColorHex = "#CBD5E1",
                textSizeSp = 13f,
                padHDp = 10,
                padVDp = 10,
                radiusDp = 11,
                bold = true,
            ) { dlg.dismiss() }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            footerCol.addView(secRow)
        } else {
            btnApply.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(8) }
            footerCol.addView(btnApply)

            val liveRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = d(8) }
            }
            liveRow.addView(FileViewUi.pillButton(
                context = context,
                text = "🔍 QR",
                bgHex = "#24324D",
                textColorHex = "#E2E8F0",
                textSizeSp = 12.5f,
                padHDp = 8,
                padVDp = 10,
                radiusDp = 11,
                bold = true,
            ) {
                dlg.dismiss()
                config.onShowQr()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f).apply { marginEnd = d(6) }
            })
            liveRow.addView(FileViewUi.pillButton(
                context = context,
                text = "🔐 Security",
                bgHex = "#24324D",
                textColorHex = "#E2E8F0",
                textSizeSp = 12.5f,
                padHDp = 8,
                padVDp = 10,
                radiusDp = 11,
                bold = true,
            ) {
                dlg.dismiss()
                config.onOpenSecurity()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = d(6) }
            })
            liveRow.addView(FileViewUi.pillButton(
                context = context,
                text = "⏹ Stop Share",
                bgHex = "#991B1B",
                textColorHex = "#FFFFFF",
                textSizeSp = 12.5f,
                padHDp = 8,
                padVDp = 10,
                radiusDp = 11,
                bold = true,
            ) {
                dlg.dismiss()
                config.onStopShare()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f)
            })
            footerCol.addView(liveRow)

            footerCol.addView(FileViewUi.pillButton(
                context = context,
                text = "Close",
                bgHex = "#1E293B",
                textColorHex = "#CBD5E1",
                textSizeSp = 13f,
                padHDp = 12,
                padVDp = 9,
                radiusDp = 11,
                bold = true,
            ) { dlg.dismiss() }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            })
        }
        root.addView(footerCol)

        refreshUi = {
            folderChipRefs.forEach { (pathKey, tv) ->
                val same = File(draftDir).absolutePath.trimEnd('/') == pathKey.trimEnd('/')
                styleChip(context, tv, same, "#0F766E")
            }
            previewLabelTv.text = config.formatDirLabel(draftDir)
            previewPathTv.text = draftDir
            modeChips.forEach { (k, tv) -> styleChip(context, tv, draftMode == k) }
            modeDescTv.text = when (draftMode) {
                "upload" -> "Read + Upload: PC/peer can browse, download & upload new files"
                "full" -> "Full Access: PC/peer can download, upload, rename, mkdir & delete"
                else -> "Read-Only: Safest mode — PC/peer can browse & download only"
            }
            ttlChips.forEach { (m, tv) -> styleChip(context, tv, draftTtlMins == m) }
            if (config.isSharingActive) {
                val dirty = draftDir.trimEnd('/') != config.activeShareDir.trimEnd('/') ||
                    draftMode != config.activeShareMode ||
                    draftTtlMins != config.initialAutoStopMins ||
                    draftAllowPc != config.initialAllowPcAirDrive
                btnApply.visibility = if (dirty) View.VISIBLE else View.GONE
            }
        }
        refreshUi()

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
}
