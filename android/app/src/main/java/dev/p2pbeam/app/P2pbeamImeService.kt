package dev.p2pbeam.app

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

class P2pbeamImeService : InputMethodService() {
    companion object {
        const val PREFS_NAME = "p2pbeam"
        const val PREF_REMOTE_KB_ENABLED = "remote_keyboard_enabled"
        const val PREF_DEVICE_KEY_HEX = "device_public_key_hex"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val polling = AtomicBoolean(false)
    @Volatile
    private var activeConn: HttpURLConnection? = null
    private var pollThread: Thread? = null
    private var statusTv: TextView? = null
    private var onBtn: TextView? = null
    private var lastSeq: Long = -1L

    private val fileShareBase = "http://127.0.0.1:18894"

    private val resetReadyRunnable = Runnable {
        if (polling.get() && isRemoteKeyboardEnabled()) {
            setStatus("⌨ p2pbeam · Ready (type on PC)", "#12E088")
        }
    }

    private fun isRemoteKeyboardEnabled(): Boolean =
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(PREF_REMOTE_KB_ENABLED, false)

    private fun getDeviceKeyHex(): String =
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(PREF_DEVICE_KEY_HEX, "")
            .orEmpty()

    private fun setRemoteKeyboardEnabled(enabled: Boolean) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_REMOTE_KB_ENABLED, enabled)
            .apply()
    }

    override fun onCreateInputView(): View {
        val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(dp(12), dp(10), dp(10), dp(10))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(54),
            )
        }
        val tv = TextView(this).apply {
            text = "⌨ p2pbeam · Connecting..."
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusTv = tv
        bar.addView(tv)

        val enableBtn = TextView(this).apply {
            text = "ON"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#FFFFFF"))
            background = FileViewUi.ripplePill("#16A34A", dp(8).toFloat())
            setPadding(dp(12), dp(6), dp(12), dp(6))
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(6) }
            setOnClickListener {
                setRemoteKeyboardEnabled(true)
                visibility = View.GONE
                notifyPresenceAsync(true)
                startPolling()
            }
        }
        onBtn = enableBtn
        bar.addView(enableBtn)

        bar.addView(makeKeyBtn("⌫", dp) { handleKey("backspace") })
        bar.addView(makeKeyBtn("↵", dp) { handleKey("enter") })
        bar.addView(makeKeyBtn("➤", dp, bgHex = "#16A34A") { handleKey("send") })
        bar.addView(makeKeyBtn("🌐", dp) {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showInputMethodPicker()
        })
        return bar
    }

    private fun makeKeyBtn(
        label: String,
        dp: (Int) -> Int,
        bgHex: String = "#1E293B",
        onClick: () -> Unit,
    ): TextView =
        TextView(this).apply {
            text = label
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#E2E8F0"))
            background = FileViewUi.ripplePill(bgHex, dp(8).toFloat())
            setPadding(dp(12), dp(6), dp(12), dp(6))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(6) }
            setOnClickListener { onClick() }
        }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (!isRemoteKeyboardEnabled()) {
            stopPolling()
            mainHandler.post { onBtn?.visibility = View.VISIBLE }
            setStatus("⌨ p2pbeam · Paused (Turn ON in p2pbeam)", "#F59E0B")
            return
        }
        mainHandler.post { onBtn?.visibility = View.GONE }
        notifyPresenceAsync(true)
        startPolling()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        stopPolling()
        super.onFinishInputView(finishingInput)
    }

    override fun onDestroy() {
        stopPolling()
        super.onDestroy()
    }

    private fun setStatus(text: String, colorHex: String) {
        mainHandler.post {
            statusTv?.text = text
            statusTv?.setTextColor(Color.parseColor(colorHex))
        }
    }

    private fun flashReceived() {
        mainHandler.removeCallbacks(resetReadyRunnable)
        setStatus("⌨ Received from PC ✓", "#38BDF8")
        mainHandler.postDelayed(resetReadyRunnable, 1800L)
    }

    private fun notifyPresenceAsync(enabled: Boolean) {
        Thread {
            try {
                val url = URL("$fileShareBase/api/keyboard/presence")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 3000
                    readTimeout = 3000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Connection", "close")
                }
                val payload = JSONObject()
                    .put("device", Build.MODEL ?: "Android")
                    .put("deviceKey", getDeviceKeyHex())
                    .put("enabled", enabled)
                    .toString()
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                conn.responseCode
                conn.disconnect()
            } catch (_: Exception) {
            }
        }.apply {
            isDaemon = true
            name = "p2pbeam-ime-presence"
            start()
        }
    }

    private fun startPolling() {
        if (!isRemoteKeyboardEnabled()) return
        if (!polling.compareAndSet(false, true)) return
        lastSeq = -1L
        setStatus("⌨ p2pbeam · Listening for PC...", "#12E088")
        pollThread = Thread {
            while (polling.get()) {
                if (!isRemoteKeyboardEnabled()) {
                    mainHandler.post { onBtn?.visibility = View.VISIBLE }
                    setStatus("⌨ p2pbeam · Paused (Turn ON in p2pbeam)", "#F59E0B")
                    break
                }
                try {
                    val devName = java.net.URLEncoder.encode(Build.MODEL ?: "Android", "UTF-8")
                    val devKey = java.net.URLEncoder.encode(getDeviceKeyHex(), "UTF-8")
                    val waitMs = if (lastSeq < 0) 0 else 12000
                    val url = URL("$fileShareBase/api/keyboard/poll?since=$lastSeq&waitMs=$waitMs&device=$devName&deviceKey=$devKey")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 4000
                        readTimeout = if (waitMs > 0) 16000 else 5000
                        setRequestProperty("Connection", "close")
                    }
                    activeConn = conn
                    val code = conn.responseCode
                    val body = if (code in 200..299) {
                        conn.inputStream.bufferedReader().use { it.readText() }
                    } else {
                        ""
                    }
                    conn.disconnect()
                    activeConn = null
                    if (!polling.get()) break
                    if (code !in 200..299) {
                        setStatus("⌨ p2pbeam · Offline (connect PC)", "#F87171")
                        Thread.sleep(1500)
                        continue
                    }
                    val json = JSONObject(body)
                    val latest = json.optLong("latestSeq", lastSeq)
                    if (lastSeq < 0) {
                        lastSeq = latest
                        setStatus("⌨ p2pbeam · Ready (type on PC)", "#12E088")
                        continue
                    }
                    var receivedText = false
                    val events = json.optJSONArray("events")
                    if (events != null && events.length() > 0) {
                        for (i in 0 until events.length()) {
                            val ev = events.optJSONObject(i) ?: continue
                            val seq = ev.optLong("seq", lastSeq)
                            if (seq > lastSeq) lastSeq = seq
                            val type = ev.optString("type")
                            if (type == "text") {
                                val text = ev.optString("text")
                                if (text.isNotEmpty()) {
                                    receivedText = true
                                    mainHandler.post { currentInputConnection?.commitText(text, 1) }
                                }
                            } else if (type == "key") {
                                val key = ev.optString("key")
                                mainHandler.post { handleKey(key) }
                            }
                        }
                    } else if (latest > lastSeq) {
                        lastSeq = latest
                    }
                    if (receivedText) {
                        flashReceived()
                    } else {
                        setStatus("⌨ p2pbeam · Ready (type on PC)", "#12E088")
                    }
                } catch (_: Exception) {
                    if (!polling.get()) break
                    setStatus("⌨ p2pbeam · Offline (connect PC)", "#F87171")
                    try { Thread.sleep(1500) } catch (_: InterruptedException) { break }
                }
            }
            polling.set(false)
        }.apply {
            isDaemon = true
            name = "p2pbeam-ime-poll"
            start()
        }
    }

    private fun stopPolling() {
        mainHandler.removeCallbacks(resetReadyRunnable)
        polling.set(false)
        try { activeConn?.disconnect() } catch (_: Exception) {}
        activeConn = null
        pollThread?.interrupt()
        pollThread = null
    }

    private fun handleKey(key: String) {
        val ic = currentInputConnection ?: return
        when (key) {
            "enter" -> {
                val info = currentInputEditorInfo
                val imeAction = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
                val noEnterAction = ((info?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
                val isAction = !noEnterAction && (
                    imeAction == EditorInfo.IME_ACTION_SEND ||
                        imeAction == EditorInfo.IME_ACTION_SEARCH ||
                        imeAction == EditorInfo.IME_ACTION_GO ||
                        imeAction == EditorInfo.IME_ACTION_NEXT ||
                        imeAction == EditorInfo.IME_ACTION_DONE
                    )
                if (isAction) {
                    ic.performEditorAction(imeAction)
                } else {
                    sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
                }
            }
            "send" -> {
                val info = currentInputEditorInfo
                val imeAction = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
                val noEnterAction = ((info?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
                val isSendAction = !noEnterAction && (
                    imeAction == EditorInfo.IME_ACTION_SEND ||
                        imeAction == EditorInfo.IME_ACTION_SEARCH ||
                        imeAction == EditorInfo.IME_ACTION_GO ||
                        imeAction == EditorInfo.IME_ACTION_DONE
                    )
                if (isSendAction) {
                    ic.performEditorAction(imeAction)
                } else {
                    val beforeText = runCatching {
                        ic.getExtractedText(ExtractedTextRequest(), 0)?.text?.toString()
                    }.getOrNull()
                    ic.performEditorAction(EditorInfo.IME_ACTION_SEND)
                    if (!beforeText.isNullOrEmpty()) {
                        mainHandler.postDelayed({
                            val activeIc = currentInputConnection ?: return@postDelayed
                            val afterText = runCatching {
                                activeIc.getExtractedText(ExtractedTextRequest(), 0)?.text?.toString()
                            }.getOrNull()
                            if (afterText == beforeText) {
                                val now = SystemClock.uptimeMillis()
                                val meta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
                                activeIc.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0, meta))
                                activeIc.sendKeyEvent(KeyEvent(now, now + 10, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0, meta))
                                mainHandler.postDelayed({
                                    val ic2 = currentInputConnection ?: return@postDelayed
                                    val after2 = runCatching {
                                        ic2.getExtractedText(ExtractedTextRequest(), 0)?.text?.toString()
                                    }.getOrNull()
                                    if (after2 == beforeText && polling.get()) {
                                        mainHandler.removeCallbacks(resetReadyRunnable)
                                        setStatus("💡 เปิด 'ส่งด้วยปุ่ม Enter' ในตั้งค่าแชท (เช่น LINE)", "#F59E0B")
                                        mainHandler.postDelayed(resetReadyRunnable, 3500L)
                                    }
                                }, 120L)
                            }
                        }, 100L)
                    }
                }
            }
            "newline" -> ic.commitText("\n", 1)
            "backspace" -> {
                val sel = ic.getSelectedText(0)
                if (!sel.isNullOrEmpty()) {
                    ic.commitText("", 1)
                } else {
                    ic.deleteSurroundingText(1, 0)
                }
            }
            "clear" -> {
                ic.performContextMenuAction(android.R.id.selectAll)
                ic.commitText("", 1)
            }
            "tab" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_TAB)
        }
    }
}
