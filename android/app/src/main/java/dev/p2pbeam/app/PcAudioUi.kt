package dev.p2pbeam.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlin.math.roundToInt

data class PcAudioMiniBarHolder(
    val root: LinearLayout,
    val dotView: View,
    val titleTv: TextView,
    val subTv: TextView,
    val stopBtn: TextView,
)

object PcAudioUi {

    private fun dp(context: Context, v: Int): Int = FileViewUi.dp(context, v)

    fun createMiniBar(
        context: Context,
        onOpen: () -> Unit,
        onStop: () -> Unit,
    ): PcAudioMiniBarHolder {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#0B192C"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { onOpen() }
        }
        // Top border accent
        root.addView(
            View(context).apply {
                setBackgroundColor(Color.parseColor("#1E3A5F"))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 1))
            },
        )
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 14), dp(context, 10), dp(context, 12), dp(context, 10))
        }
        val dotView = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#FBBF24"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(context, 9), dp(context, 9)).apply {
                marginEnd = dp(context, 10)
            }
        }
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(context, 10)
            }
        }
        val titleTv = TextView(context).apply {
            text = "🔊 PC Audio"
            setTextColor(Color.parseColor("#F1F5F9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(typeface, Typeface.BOLD)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        val subTv = TextView(context).apply {
            text = "Connecting..."
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(titleTv)
        textCol.addView(subTv)

        val stopBtn = TextView(context).apply {
            text = "⏹ Stop"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(context, 12), dp(context, 7), dp(context, 12), dp(context, 7))
            background = FileViewUi.ripplePill("#DC2626", dp(context, 8).toFloat())
            isClickable = true
            isFocusable = true
            setOnClickListener { onStop() }
        }
        row.addView(dotView)
        row.addView(textCol)
        row.addView(stopBtn)
        root.addView(row)
        return PcAudioMiniBarHolder(root, dotView, titleTv, subTv, stopBtn)
    }

    fun bindMiniBar(holder: PcAudioMiniBarHolder, state: PcAudioState) {
        if (!state.isActive) {
            holder.root.visibility = View.GONE
            return
        }
        holder.root.visibility = View.VISIBLE
        val titleLabel = state.channelName.ifBlank { state.host.ifBlank { "PC Audio" } }
        holder.titleTv.text = "🔊 $titleLabel"
        val dotColor = when (state.connectionState) {
            PcAudioConnectionState.LIVE -> "#12E088"
            else -> "#FBBF24"
        }
        holder.dotView.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(dotColor))
        }
        holder.subTv.text = when (state.connectionState) {
            PcAudioConnectionState.LIVE -> {
                val khz = state.sampleRate / 1000
                "● Live · ${state.modeLabel} · $khz kHz · ${state.kbps} kbps"
            }
            PcAudioConnectionState.CONNECTING -> "Connecting · ${state.modeLabel}..."
            PcAudioConnectionState.RECONNECTING -> "Reconnecting (${state.reconnectAttempt}/5)..."
            else -> ""
        }
    }

    fun showPcAudioSheet(
        activity: Activity,
        connectedHost: String = "",
        isConnected: Boolean = false,
        fileShareUrl: String = "",
        initialUrl: String? = null,
        autoStart: Boolean = false,
        onAutoConnectP2p: ((hostName: String, channelName: String) -> Boolean)? = null,
        onOpenUsbTethering: (() -> Unit)? = null,
        onScanQr: () -> Unit,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        val dialog = BottomSheetDialog(activity)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadii = floatArrayOf(
                    dp(activity, 20).toFloat(), dp(activity, 20).toFloat(),
                    dp(activity, 20).toFloat(), dp(activity, 20).toFloat(),
                    0f, 0f, 0f, 0f,
                )
            }
            setPadding(dp(activity, 20), dp(activity, 14), dp(activity, 20), dp(activity, 24))
        }

        // Handle bar
        root.addView(
            android.view.View(activity).apply {
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#334155"))
                    cornerRadius = dp(activity, 2).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(dp(activity, 40), dp(activity, 4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(activity, 14)
                }
            },
        )

        // Header row
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(activity, 6) }
        }
        headerRow.addView(
            TextView(activity).apply {
                text = "🔊 PC Audio Stream"
                setTextColor(Color.parseColor("#F8FAFC"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        val badgeTv = TextView(activity).apply {
            text = "Stopped"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(activity, 10), dp(activity, 4), dp(activity, 10), dp(activity, 4))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = dp(activity, 999).toFloat()
            }
            setTextColor(Color.parseColor("#94A3B8"))
        }
        headerRow.addView(badgeTv)
        root.addView(headerRow)

        val statusDetailTv = TextView(activity).apply {
            text = "Listen live PC audio over P2P Tunnel or Direct LAN"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(activity, 12) }
        }
        root.addView(statusDetailTv)

        val p2pAvailable = isConnected && fileShareUrl.isNotBlank()
        var useP2pMode = if (!initialUrl.isNullOrBlank()) false else p2pAvailable

        // Mode switcher (P2P Tunnel / Direct LAN)
        val modeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(activity, 12) }
        }
        val p2pTabBtn = TextView(activity).apply {
            text = "🔗 P2P Tunnel"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(activity, 10), dp(activity, 9), dp(activity, 10), dp(activity, 9))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(activity, 8)
            }
        }
        val lanTabBtn = TextView(activity).apply {
            text = "🌐 Direct LAN (TCP)"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(activity, 10), dp(activity, 9), dp(activity, 10), dp(activity, 9))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        modeRow.addView(p2pTabBtn)
        modeRow.addView(lanTabBtn)
        root.addView(modeRow)

        if (onOpenUsbTethering != null) {
            val usbBtn = TextView(activity).apply {
                text = "🔌 USB Tethering"
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#38BDF8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#0C2538"))
                    setStroke(dp(activity, 1), Color.parseColor("#0EA5E9"))
                    cornerRadius = dp(activity, 8).toFloat()
                }
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(activity, 10) }
                setOnClickListener { onOpenUsbTethering() }
            }
            root.addView(usbBtn)
        }

        // P2P Tunnel info card
        val p2pCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                setStroke(dp(activity, 1), Color.parseColor("#334155"))
                cornerRadius = dp(activity, 10).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(activity, 14) }
        }
        val p2pTitleTv = TextView(activity).apply {
            val hostName = connectedHost.ifBlank { "Connected PC" }
            text = if (p2pAvailable) {
                "Connected to $hostName"
            } else {
                "Connect to a PC first to use P2P Tunnel"
            }
            setTextColor(Color.parseColor(if (p2pAvailable) "#E2E8F0" else "#FBBF24"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, Typeface.BOLD)
        }
        val p2pSubTv = TextView(activity).apply {
            text = "Uses existing p2pbeam tunnel (works on 4G/5G, Wi-Fi, or USB — no QR needed)"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 2) }
        }
        p2pCard.addView(p2pTitleTv)
        p2pCard.addView(p2pSubTv)
        root.addView(p2pCard)

        // URL input + Scan QR row (Direct LAN)
        val urlRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(activity, 14) }
        }
        val urlInput = EditText(activity).apply {
            hint = "http://192.168.x.x:18896/?t=..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#F1F5F9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                setStroke(dp(activity, 1), Color.parseColor("#334155"))
                cornerRadius = dp(activity, 10).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(activity, 8)
            }
            val seed = initialUrl?.takeIf { it.isNotBlank() } ?: PcAudioReceiver.getLastUrl(activity)
            if (seed.isNotBlank()) setText(seed)
        }
        urlRow.addView(urlInput)

        val scanBtn = TextView(activity).apply {
            text = "📷 Scan QR"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(activity, 12), dp(activity, 11), dp(activity, 12), dp(activity, 11))
            background = FileViewUi.ripplePill("#1E293B", dp(activity, 10).toFloat())
            isClickable = true
            isFocusable = true
            setOnClickListener {
                dialog.dismiss()
                onScanQr()
            }
        }
        urlRow.addView(scanBtn)
        root.addView(urlRow)

        // Primary action button (Listen Live / Stop)
        val actionBtn = TextView(activity).apply {
            text = "▶ Listen Live"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#042117"))
            setPadding(dp(activity, 16), dp(activity, 14), dp(activity, 16), dp(activity, 14))
            background = FileViewUi.ripplePill("#12E088", dp(activity, 12).toFloat())
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(activity, 18) }
        }
        actionBtn.setOnClickListener {
            val st = PcAudioReceiver.getState()
            if (st.isActive) {
                PcAudioReceiver.stop(activity)
            } else if (useP2pMode) {
                if (!p2pAvailable || !PcAudioReceiver.startP2pTunnel(activity, fileShareUrl, connectedHost)) {
                    Toast.makeText(
                        activity,
                        "P2P Tunnel not connected. Connect to your PC or switch to Direct LAN.",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            } else {
                val raw = urlInput.text?.toString().orEmpty().trim()
                if (!PcAudioReceiver.start(activity, raw)) {
                    Toast.makeText(
                        activity,
                        "Invalid PC Audio URL. Use LAN/USB http://host:port/?t=token",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
        root.addView(actionBtn)

        fun applyModeUi() {
            val styleTab = { tv: TextView, active: Boolean ->
                tv.setTextColor(if (active) Color.parseColor("#042117") else Color.parseColor("#CBD5E1"))
                tv.background = GradientDrawable().apply {
                    setColor(if (active) Color.parseColor("#12E088") else Color.parseColor("#1E293B"))
                    setStroke(dp(activity, 1), Color.parseColor(if (active) "#12E088" else "#334155"))
                    cornerRadius = dp(activity, 10).toFloat()
                }
            }
            styleTab(p2pTabBtn, useP2pMode)
            styleTab(lanTabBtn, !useP2pMode)
            p2pCard.visibility = if (useP2pMode) android.view.View.VISIBLE else android.view.View.GONE
            urlRow.visibility = if (useP2pMode) android.view.View.GONE else android.view.View.VISIBLE
            if (!PcAudioReceiver.getState().isActive) {
                actionBtn.text = if (useP2pMode) "▶ Listen via P2P" else "▶ Listen Direct"
                actionBtn.alpha = if (useP2pMode && !p2pAvailable) 0.55f else 1.0f
            } else {
                actionBtn.alpha = 1.0f
            }
        }
        p2pTabBtn.setOnClickListener {
            useP2pMode = true
            applyModeUi()
        }
        lanTabBtn.setOnClickListener {
            useP2pMode = false
            applyModeUi()
        }
        applyModeUi()

        // Buffer preset selector
        root.addView(
            TextView(activity).apply {
                text = "Buffer Preset"
                setTextColor(Color.parseColor("#CBD5E1"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(activity, 8) }
            },
        )
        val presetRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(activity, 16) }
        }
        val presetChips = LinkedHashMap<PcAudioBufferPreset, TextView>()
        fun stylePresetChips(selected: PcAudioBufferPreset) {
            for ((preset, tv) in presetChips) {
                val active = preset == selected
                tv.setTextColor(if (active) Color.parseColor("#042117") else Color.parseColor("#CBD5E1"))
                tv.background = GradientDrawable().apply {
                    setColor(if (active) Color.parseColor("#12E088") else Color.parseColor("#1E293B"))
                    setStroke(dp(activity, 1), Color.parseColor(if (active) "#12E088" else "#334155"))
                    cornerRadius = dp(activity, 999).toFloat()
                }
            }
        }
        for ((idx, preset) in PcAudioBufferPreset.values().withIndex()) {
            val chip = TextView(activity).apply {
                text = preset.label
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < PcAudioBufferPreset.values().lastIndex) marginEnd = dp(activity, 8)
                }
                setOnClickListener {
                    PcAudioReceiver.setBufferPreset(activity, preset)
                    stylePresetChips(preset)
                }
            }
            presetChips[preset] = chip
            presetRow.addView(chip)
        }
        stylePresetChips(PcAudioReceiver.getBufferPreset(activity))
        root.addView(presetRow)

        // Volume slider
        val volHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(activity, 4) }
        }
        volHeader.addView(
            TextView(activity).apply {
                text = "Volume"
                setTextColor(Color.parseColor("#CBD5E1"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        val initialVolPct = (PcAudioReceiver.getVolume(activity) * 100f).roundToInt().coerceIn(0, 100)
        val volValueTv = TextView(activity).apply {
            text = "$initialVolPct%"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        volHeader.addView(volValueTv)
        root.addView(volHeader)

        val volSeek = SeekBar(activity).apply {
            max = 100
            progress = initialVolPct
            progressTintList = ColorStateList.valueOf(Color.parseColor("#12E088"))
            thumbTintList = ColorStateList.valueOf(Color.parseColor("#12E088"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(activity, 14) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    volValueTv.text = "$progress%"
                    if (fromUser) {
                        PcAudioReceiver.setVolume(activity, progress / 100f)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        root.addView(volSeek)

        // Saved Audio Channels section
        val savedHeaderRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(activity, 8) }
        }
        savedHeaderRow.addView(
            TextView(activity).apply {
                text = "📻 Saved Channels"
                setTextColor(Color.parseColor("#CBD5E1"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        val saveCurrentBtn = TextView(activity).apply {
            text = "+ Save Current"
            setTextColor(Color.parseColor("#12E088"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(activity, 10), dp(activity, 6), dp(activity, 10), dp(activity, 6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1A12E088"))
                setStroke(dp(activity, 1), Color.parseColor("#4412E088"))
                cornerRadius = dp(activity, 8).toFloat()
            }
            isClickable = true
            isFocusable = true
        }
        savedHeaderRow.addView(saveCurrentBtn)
        root.addView(savedHeaderRow)

        val savedListContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(activity, 14) }
        }
        root.addView(savedListContainer)

        fun renderSavedChannels() {
            savedListContainer.removeAllViews()
            val channels = PcAudioReceiver.getSavedChannels(activity)
            if (channels.isEmpty()) {
                savedListContainer.addView(
                    TextView(activity).apply {
                        text = "No saved channels yet. Tap + Save Current to bookmark this stream."
                        setTextColor(Color.parseColor("#64748B"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setPadding(dp(activity, 4), dp(activity, 4), dp(activity, 4), dp(activity, 6))
                    },
                )
                return
            }
            for (ch in channels) {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(activity, 12), dp(activity, 9), dp(activity, 8), dp(activity, 9))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#1E293B"))
                        setStroke(dp(activity, 1), Color.parseColor("#334155"))
                        cornerRadius = dp(activity, 10).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(activity, 6) }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        if (ch.mode == PcAudioChannelMode.P2P) {
                            useP2pMode = true
                            applyModeUi()
                            val targetHost = ch.hostName.ifBlank { ch.name }
                            val needSwitchHost = p2pAvailable &&
                                ch.hostName.isNotBlank() &&
                                connectedHost.isNotBlank() &&
                                !ch.hostName.equals(connectedHost, ignoreCase = true)
                            if (!p2pAvailable || needSwitchHost) {
                                if (onAutoConnectP2p?.invoke(targetHost, ch.name) == true) {
                                    dialog.dismiss()
                                    return@setOnClickListener
                                }
                                Toast.makeText(
                                    activity,
                                    "Saved PC '$targetHost' not found. Connect to your PC first.",
                                    Toast.LENGTH_LONG,
                                ).show()
                                return@setOnClickListener
                            }
                            PcAudioReceiver.startP2pTunnel(
                                context = activity,
                                fileShareUrl = fileShareUrl,
                                displayHost = ch.hostName.ifBlank { connectedHost },
                                channelName = ch.name,
                            )
                        } else {
                            useP2pMode = false
                            urlInput.setText(ch.url)
                            applyModeUi()
                            if (!PcAudioReceiver.start(activity, ch.url, channelName = ch.name)) {
                                Toast.makeText(
                                    activity,
                                    "Saved LAN URL is invalid: ${ch.url}",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                        }
                    }
                }
                val infoCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(activity, 8)
                    }
                }
                val nameRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                nameRow.addView(
                    TextView(activity).apply {
                        text = ch.name
                        setTextColor(Color.parseColor("#F1F5F9"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        setTypeface(typeface, Typeface.BOLD)
                        isSingleLine = true
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { marginEnd = dp(activity, 6) }
                    },
                )
                val badgeBg = if (ch.mode == PcAudioChannelMode.P2P) "#1A12E088" else "#1A38BDF8"
                val badgeFg = if (ch.mode == PcAudioChannelMode.P2P) "#12E088" else "#38BDF8"
                nameRow.addView(
                    TextView(activity).apply {
                        text = ch.mode.badge
                        setTextColor(Color.parseColor(badgeFg))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                        setTypeface(typeface, Typeface.BOLD)
                        setPadding(dp(activity, 6), dp(activity, 1), dp(activity, 6), dp(activity, 1))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor(badgeBg))
                            cornerRadius = dp(activity, 6).toFloat()
                        }
                    },
                )
                infoCol.addView(nameRow)
                val subtitleText = if (ch.mode == PcAudioChannelMode.P2P) {
                    ch.hostName.ifBlank { "Connected PC via P2P" }
                } else {
                    PcAudioReceiver.parseStreamUrl(ch.url)?.displayHost ?: ch.url
                }
                infoCol.addView(
                    TextView(activity).apply {
                        text = subtitleText
                        setTextColor(Color.parseColor("#94A3B8"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        isSingleLine = true
                        ellipsize = TextUtils.TruncateAt.END
                    },
                )
                row.addView(infoCol)

                val renameBtn = TextView(activity).apply {
                    text = "✏️"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setPadding(dp(activity, 8), dp(activity, 6), dp(activity, 8), dp(activity, 6))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        val input = EditText(activity).apply {
                            setText(ch.name)
                            setSelection(ch.name.length)
                            isSingleLine = true
                        }
                        AlertDialog.Builder(activity)
                            .setTitle("Rename Channel")
                            .setView(input)
                            .setPositiveButton("Save") { _, _ ->
                                val newName = input.text?.toString().orEmpty().trim()
                                if (newName.isNotEmpty() && PcAudioReceiver.renameChannel(activity, ch.id, newName)) {
                                    renderSavedChannels()
                                }
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                }
                val delBtn = TextView(activity).apply {
                    text = "🗑️"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setPadding(dp(activity, 8), dp(activity, 6), dp(activity, 8), dp(activity, 6))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        if (PcAudioReceiver.deleteChannel(activity, ch.id)) {
                            renderSavedChannels()
                        }
                    }
                }
                row.addView(renameBtn)
                row.addView(delBtn)
                savedListContainer.addView(row)
            }
        }

        saveCurrentBtn.setOnClickListener {
            if (useP2pMode) {
                if (!p2pAvailable) {
                    Toast.makeText(activity, "Connect to a PC first to save a P2P channel.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val defaultName = connectedHost.ifBlank { "My PC" }
                val input = EditText(activity).apply {
                    setText(defaultName)
                    setSelection(defaultName.length)
                    hint = "Channel name"
                    isSingleLine = true
                }
                AlertDialog.Builder(activity)
                    .setTitle("Save P2P Audio Channel")
                    .setView(input)
                    .setPositiveButton("Save") { _, _ ->
                        val name = input.text?.toString().orEmpty().trim().ifBlank { defaultName }
                        PcAudioReceiver.saveChannel(
                            context = activity,
                            name = name,
                            mode = PcAudioChannelMode.P2P,
                            hostName = defaultName,
                            url = "",
                        )
                        renderSavedChannels()
                        Toast.makeText(activity, "Saved '$name'", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            } else {
                val rawUrl = urlInput.text?.toString().orEmpty().trim()
                val ep = PcAudioReceiver.parseStreamUrl(rawUrl)
                if (ep == null) {
                    Toast.makeText(activity, "Enter a valid Direct LAN URL before saving.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val defaultName = ep.displayHost
                val input = EditText(activity).apply {
                    setText(defaultName)
                    setSelection(defaultName.length)
                    hint = "Channel name"
                    isSingleLine = true
                }
                AlertDialog.Builder(activity)
                    .setTitle("Save Direct LAN Channel")
                    .setView(input)
                    .setPositiveButton("Save") { _, _ ->
                        val name = input.text?.toString().orEmpty().trim().ifBlank { defaultName }
                        PcAudioReceiver.saveChannel(
                            context = activity,
                            name = name,
                            mode = PcAudioChannelMode.DIRECT_LAN,
                            hostName = ep.host,
                            url = ep.originalUrl,
                        )
                        renderSavedChannels()
                        Toast.makeText(activity, "Saved '$name'", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        renderSavedChannels()

        // Note
        root.addView(
            TextView(activity).apply {
                text = "Supports screen-off background playback over Wi-Fi or USB Tethering."
                setTextColor(Color.parseColor("#64748B"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            },
        )

        val listener = object : PcAudioListener {
            override fun onPcAudioStateChanged(state: PcAudioState) {
                stylePresetChips(state.bufferPreset)
                val hostLabel = state.host.ifBlank { "PC" }
                when (state.connectionState) {
                    PcAudioConnectionState.LIVE -> {
                        val khz = state.sampleRate / 1000
                        badgeTv.text = "● Live"
                        badgeTv.setTextColor(Color.parseColor("#12E088"))
                        badgeTv.background = GradientDrawable().apply {
                            setColor(Color.parseColor("#1A12E088"))
                            setStroke(dp(activity, 1), Color.parseColor("#5512E088"))
                            cornerRadius = dp(activity, 999).toFloat()
                        }
                        statusDetailTv.text = "● Live · ${state.modeLabel} · $khz kHz · ${state.kbps} kbps"
                        actionBtn.text = "⏹ Stop"
                        actionBtn.alpha = 1.0f
                        actionBtn.setTextColor(Color.WHITE)
                        actionBtn.background = FileViewUi.ripplePill("#DC2626", dp(activity, 12).toFloat())
                    }
                    PcAudioConnectionState.CONNECTING -> {
                        badgeTv.text = "Connecting"
                        badgeTv.setTextColor(Color.parseColor("#FBBF24"))
                        badgeTv.background = GradientDrawable().apply {
                            setColor(Color.parseColor("#26F59E0B"))
                            cornerRadius = dp(activity, 999).toFloat()
                        }
                        statusDetailTv.text = "Connecting to $hostLabel..."
                        actionBtn.text = "⏹ Stop"
                        actionBtn.alpha = 1.0f
                        actionBtn.setTextColor(Color.WHITE)
                        actionBtn.background = FileViewUi.ripplePill("#DC2626", dp(activity, 12).toFloat())
                    }
                    PcAudioConnectionState.RECONNECTING -> {
                        badgeTv.text = "Reconnecting"
                        badgeTv.setTextColor(Color.parseColor("#FBBF24"))
                        badgeTv.background = GradientDrawable().apply {
                            setColor(Color.parseColor("#26F59E0B"))
                            cornerRadius = dp(activity, 999).toFloat()
                        }
                        statusDetailTv.text = "Reconnecting... (${state.reconnectAttempt}/5)"
                        actionBtn.text = "⏹ Stop"
                        actionBtn.alpha = 1.0f
                        actionBtn.setTextColor(Color.WHITE)
                        actionBtn.background = FileViewUi.ripplePill("#DC2626", dp(activity, 12).toFloat())
                    }
                    PcAudioConnectionState.ERROR -> {
                        badgeTv.text = "Error"
                        badgeTv.setTextColor(Color.parseColor("#F87171"))
                        badgeTv.background = GradientDrawable().apply {
                            setColor(Color.parseColor("#26EF4444"))
                            cornerRadius = dp(activity, 999).toFloat()
                        }
                        statusDetailTv.text = state.error ?: "Connection failed"
                        actionBtn.text = if (useP2pMode) "▶ Listen via P2P" else "▶ Listen Direct"
                        actionBtn.alpha = if (useP2pMode && !p2pAvailable) 0.55f else 1.0f
                        actionBtn.setTextColor(Color.parseColor("#042117"))
                        actionBtn.background = FileViewUi.ripplePill("#12E088", dp(activity, 12).toFloat())
                    }
                    PcAudioConnectionState.STOPPED -> {
                        badgeTv.text = "Stopped"
                        badgeTv.setTextColor(Color.parseColor("#94A3B8"))
                        badgeTv.background = GradientDrawable().apply {
                            setColor(Color.parseColor("#1E293B"))
                            cornerRadius = dp(activity, 999).toFloat()
                        }
                        statusDetailTv.text = "Listen live PC audio over P2P Tunnel or Direct LAN"
                        actionBtn.text = if (useP2pMode) "▶ Listen via P2P" else "▶ Listen Direct"
                        actionBtn.alpha = if (useP2pMode && !p2pAvailable) 0.55f else 1.0f
                        actionBtn.setTextColor(Color.parseColor("#042117"))
                        actionBtn.background = FileViewUi.ripplePill("#12E088", dp(activity, 12).toFloat())
                    }
                }
            }
        }

        PcAudioReceiver.addListener(listener)
        dialog.setOnDismissListener {
            PcAudioReceiver.removeListener(listener)
        }
        val scrollView = ScrollView(activity).apply {
            isFillViewport = false
            addView(
                root,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        dialog.setContentView(scrollView)
        dialog.show()

        if (autoStart && !initialUrl.isNullOrBlank()) {
            PcAudioReceiver.start(activity, initialUrl)
        }
    }
}
