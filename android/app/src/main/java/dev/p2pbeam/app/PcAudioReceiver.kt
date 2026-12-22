package dev.p2pbeam.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class PcAudioBufferPreset(val id: String, val label: String, val multiplier: Int) {
    LOW("low", "Low", 1),
    BALANCED("balanced", "Balanced", 2),
    STABLE("stable", "Stable", 4);

    companion object {
        fun fromId(id: String?): PcAudioBufferPreset =
            values().firstOrNull { it.id.equals(id, ignoreCase = true) } ?: BALANCED
    }
}

enum class PcAudioConnectionState {
    STOPPED,
    CONNECTING,
    LIVE,
    RECONNECTING,
    ERROR,
}

enum class PcAudioChannelMode(val id: String, val badge: String) {
    P2P("p2p", "P2P"),
    DIRECT_LAN("direct_lan", "LAN");

    companion object {
        fun fromId(id: String?): PcAudioChannelMode =
            values().firstOrNull { it.id.equals(id, ignoreCase = true) } ?: DIRECT_LAN
    }
}

data class SavedAudioChannel(
    val id: String,
    val name: String,
    val mode: PcAudioChannelMode,
    val hostName: String = "",
    val url: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
)

data class PcAudioEndpoint(
    val host: String,
    val port: Int,
    val token: String,
    val originalUrl: String,
    val wsPath: String = "/ws?t=${URLEncoder.encode(token, "UTF-8")}",
    val modeLabel: String = "Direct LAN",
    val labelHost: String = "",
) {
    val wsPathWithQuery: String
        get() = wsPath

    val displayHost: String
        get() = labelHost.ifBlank { "$host:$port" }
}

data class PcAudioState(
    val connectionState: PcAudioConnectionState = PcAudioConnectionState.STOPPED,
    val host: String = "",
    val modeLabel: String = "Direct LAN",
    val channelName: String = "",
    val sampleRate: Int = 48000,
    val channels: Int = 2,
    val kbps: Int = 0,
    val volume: Float = 1.0f,
    val bufferPreset: PcAudioBufferPreset = PcAudioBufferPreset.BALANCED,
    val reconnectAttempt: Int = 0,
    val error: String? = null,
) {
    val isActive: Boolean
        get() = connectionState == PcAudioConnectionState.CONNECTING ||
            connectionState == PcAudioConnectionState.LIVE ||
            connectionState == PcAudioConnectionState.RECONNECTING
}

interface PcAudioListener {
    fun onPcAudioStateChanged(state: PcAudioState)
}

object PcAudioReceiver {
    private const val PREFS_NAME = "p2pbeam_pc_audio"
    private const val KEY_LAST_URL = "last_url"
    private const val KEY_BUFFER_PRESET = "buffer_preset"
    private const val KEY_VOLUME = "volume"
    private const val KEY_SAVED_CHANNELS = "saved_channels"
    private const val MAX_SAVED_CHANNELS = 30

    private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val SO_TIMEOUT_MS = 6_000
    private const val MAX_RECONNECT_ATTEMPTS = 5
    private const val RECONNECT_DELAY_MS = 2_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<PcAudioListener>()
    private val rng = SecureRandom()
    private val sessionSeq = AtomicInteger(0)
    private val userStopped = AtomicBoolean(true)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var state = PcAudioState()

    @Volatile
    private var activeSocket: Socket? = null

    @Volatile
    private var activeAudioTrack: AudioTrack? = null

    @Volatile
    private var currentVolume: Float = 1.0f

    @Volatile
    private var currentPreset: PcAudioBufferPreset = PcAudioBufferPreset.BALANCED

    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var workerThread: Thread? = null

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        val track = activeAudioTrack ?: return@OnAudioFocusChangeListener
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                appContext?.let { stop(it) }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                try {
                    track.setVolume(0f)
                } catch (_: Exception) {}
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                try {
                    track.setVolume((currentVolume * 0.25f).coerceIn(0f, 1f))
                } catch (_: Exception) {}
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                try {
                    track.setVolume(currentVolume.coerceIn(0f, 1f))
                } catch (_: Exception) {}
            }
        }
    }

    fun getState(): PcAudioState = state

    fun addListener(listener: PcAudioListener) {
        listeners.add(listener)
        mainHandler.post { listener.onPcAudioStateChanged(state) }
    }

    fun removeListener(listener: PcAudioListener) {
        listeners.remove(listener)
    }

    fun getLastUrl(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_LAST_URL, "").orEmpty()
    }

    fun getBufferPreset(context: Context): PcAudioBufferPreset {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val preset = PcAudioBufferPreset.fromId(prefs.getString(KEY_BUFFER_PRESET, null))
        currentPreset = preset
        return preset
    }

    fun getVolume(context: Context): Float {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val vol = prefs.getFloat(KEY_VOLUME, 1.0f).coerceIn(0f, 1f)
        currentVolume = vol
        return vol
    }

    fun getSavedChannels(context: Context): List<SavedAudioChannel> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_SAVED_CHANNELS, "[]").orEmpty()
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            return emptyList()
        }
        val out = ArrayList<SavedAudioChannel>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim()
            val name = obj.optString("name").trim()
            if (id.isEmpty() || name.isEmpty()) continue
            val mode = PcAudioChannelMode.fromId(obj.optString("mode"))
            val hostName = obj.optString("hostName").trim()
            val url = obj.optString("url").trim()
            val createdAtMs = obj.optLong("createdAtMs", 0L)
            out.add(SavedAudioChannel(id, name, mode, hostName, url, createdAtMs))
        }
        return out
    }

    private fun persistSavedChannels(context: Context, list: List<SavedAudioChannel>) {
        val arr = JSONArray()
        for (ch in list.take(MAX_SAVED_CHANNELS)) {
            val obj = JSONObject()
                .put("id", ch.id)
                .put("name", ch.name)
                .put("mode", ch.mode.id)
                .put("hostName", ch.hostName)
                .put("url", ch.url)
                .put("createdAtMs", ch.createdAtMs)
            arr.put(obj)
        }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SAVED_CHANNELS, arr.toString())
            .apply()
    }

    fun saveChannel(
        context: Context,
        name: String,
        mode: PcAudioChannelMode,
        hostName: String = "",
        url: String = "",
    ): SavedAudioChannel {
        val cleanName = name.trim().ifBlank {
            if (mode == PcAudioChannelMode.P2P) hostName.ifBlank { "My PC" } else "LAN Stream"
        }
        val cleanHost = hostName.trim()
        val cleanUrl = url.trim()
        val current = getSavedChannels(context).toMutableList()
        val existingIdx = current.indexOfFirst { ch ->
            ch.mode == mode && (
                (mode == PcAudioChannelMode.P2P && ch.hostName.equals(cleanHost, ignoreCase = true)) ||
                    (mode == PcAudioChannelMode.DIRECT_LAN && ch.url.equals(cleanUrl, ignoreCase = true))
                )
        }
        val saved = if (existingIdx >= 0) {
            val updated = current.removeAt(existingIdx).copy(
                name = cleanName,
                hostName = cleanHost,
                url = cleanUrl,
            )
            current.add(0, updated)
            updated
        } else {
            val id = "ch_${System.currentTimeMillis()}_${rng.nextInt(10000)}"
            val created = SavedAudioChannel(
                id = id,
                name = cleanName,
                mode = mode,
                hostName = cleanHost,
                url = cleanUrl,
                createdAtMs = System.currentTimeMillis(),
            )
            current.add(0, created)
            created
        }
        persistSavedChannels(context, current)
        return saved
    }

    fun renameChannel(context: Context, id: String, newName: String): Boolean {
        val clean = newName.trim()
        if (clean.isEmpty()) return false
        val current = getSavedChannels(context).toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return false
        current[idx] = current[idx].copy(name = clean)
        persistSavedChannels(context, current)
        return true
    }

    fun deleteChannel(context: Context, id: String): Boolean {
        val current = getSavedChannels(context).toMutableList()
        val removed = current.removeAll { it.id == id }
        if (!removed) return false
        persistSavedChannels(context, current)
        return true
    }

    fun setBufferPreset(context: Context, preset: PcAudioBufferPreset) {
        currentPreset = preset
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_BUFFER_PRESET, preset.id)
            .apply()
        updateState(state.copy(bufferPreset = preset))
    }

    fun setVolume(context: Context, volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        currentVolume = clamped
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_VOLUME, clamped)
            .apply()
        try {
            activeAudioTrack?.setVolume(clamped)
        } catch (_: Exception) {}
        updateState(state.copy(volume = clamped))
    }

    fun parseStreamUrl(raw: String): PcAudioEndpoint? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
        if (scheme != "http" && scheme != "ws") return null

        val host = uri.host?.trim()?.trimStart('[')?.trimEnd(']') ?: return null
        if (!isAllowedLocalHost(host)) return null

        val port = if (uri.port in 1..65535) uri.port else 18896
        val path = uri.rawPath.orEmpty()
        if (path.isNotEmpty() && path != "/" && path != "/ws") return null

        val query = uri.rawQuery.orEmpty()
        if (query.isEmpty()) return null
        var token: String? = null
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val key = pair.substring(0, eq)
            if (key == "t") {
                val rawVal = pair.substring(eq + 1)
                token = try {
                    URLDecoder.decode(rawVal, "UTF-8").trim()
                } catch (_: Exception) {
                    rawVal.trim()
                }
                break
            }
        }
        if (token.isNullOrBlank()) return null

        return PcAudioEndpoint(
            host = host,
            port = port,
            token = token,
            originalUrl = trimmed,
            wsPath = "/ws?t=${URLEncoder.encode(token, "UTF-8")}",
            modeLabel = "Direct LAN",
            labelHost = host,
        )
    }

    fun parseP2pTunnelUrl(fileShareUrl: String, displayHost: String = ""): PcAudioEndpoint? {
        val trimmed = fileShareUrl.trim()
        if (trimmed.isEmpty()) return null
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
        if (scheme != "http" && scheme != "ws") return null

        val host = uri.host?.trim()?.trimStart('[')?.trimEnd(']') ?: return null
        if (!isAllowedLocalHost(host)) return null

        val port = if (uri.port in 1..65535) uri.port else 18894
        return PcAudioEndpoint(
            host = host,
            port = port,
            token = "",
            originalUrl = trimmed,
            wsPath = "/api/pc-audio/ws",
            modeLabel = "P2P Tunnel",
            labelHost = displayHost.ifBlank { "PC" },
        )
    }

    private fun isAllowedLocalHost(host: String): Boolean {
        val h = host.lowercase(Locale.US)
        if (h == "localhost") return true
        val parts = h.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val a = octets[0]
        val b = octets[1]
        return a == 127 ||
            a == 10 ||
            (a == 192 && b == 168) ||
            (a == 172 && b in 16..31) ||
            (a == 169 && b == 254) ||
            (a == 100 && b in 64..127)
    }

    fun start(context: Context, rawUrl: String, channelName: String = ""): Boolean {
        val endpoint = parseStreamUrl(rawUrl) ?: return false
        return startEndpoint(context, endpoint, saveLastUrl = true, channelName = channelName)
    }

    fun startP2pTunnel(
        context: Context,
        fileShareUrl: String,
        displayHost: String = "",
        channelName: String = "",
    ): Boolean {
        val endpoint = parseP2pTunnelUrl(fileShareUrl, displayHost) ?: return false
        return startEndpoint(context, endpoint, saveLastUrl = false, channelName = channelName)
    }

    private fun startEndpoint(
        context: Context,
        endpoint: PcAudioEndpoint,
        saveLastUrl: Boolean,
        channelName: String = "",
    ): Boolean {
        val app = context.applicationContext
        appContext = app

        val preset = getBufferPreset(app)
        val vol = getVolume(app)
        val cleanChannelName = channelName.trim()
        if (saveLastUrl) {
            app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_URL, endpoint.originalUrl)
                .apply()
        }

        // Pause MP3 player if currently playing
        if (AudioPlayerManager.getState().isPlaying) {
            AudioPlayerManager.pause(app)
        }

        // Stop any previous receiver session cleanly without clobbering BeamService audio state
        val mySeq = sessionSeq.incrementAndGet()
        userStopped.set(false)
        closeActiveSocket()
        releaseAudioTrack()

        requestAudioFocus(app)
        updateState(
            PcAudioState(
                connectionState = PcAudioConnectionState.CONNECTING,
                host = endpoint.displayHost,
                modeLabel = endpoint.modeLabel,
                channelName = cleanChannelName,
                sampleRate = 48000,
                channels = 2,
                kbps = 0,
                volume = vol,
                bufferPreset = preset,
                reconnectAttempt = 0,
                error = null,
            ),
        )
        BeamService.setAudioState(
            context = app,
            active = true,
            title = "PC Audio · ${cleanChannelName.ifBlank { endpoint.modeLabel }}",
            subtitle = "Connecting...",
            isPlaying = true,
        )

        val t = Thread({ runSessionLoop(app, endpoint, mySeq) }, "p2pbeam-pc-audio-$mySeq").apply {
            isDaemon = true
        }
        workerThread = t
        t.start()
        return true
    }

    fun stop(context: Context) {
        val app = context.applicationContext
        appContext = app
        userStopped.set(true)
        sessionSeq.incrementAndGet()
        closeActiveSocket()
        releaseAudioTrack()
        abandonAudioFocus()

        updateState(
            state.copy(
                connectionState = PcAudioConnectionState.STOPPED,
                kbps = 0,
                reconnectAttempt = 0,
                error = null,
            ),
        )

        // Only release BeamService audio lock if local AudioPlayerManager is not active/playing
        val playerState = AudioPlayerManager.getState()
        if (!playerState.isPlaying) {
            BeamService.setAudioState(
                context = app,
                active = false,
                title = null,
                subtitle = null,
                isPlaying = false,
            )
        }
    }

    private fun runSessionLoop(app: Context, endpoint: PcAudioEndpoint, mySeq: Int) {
        var attempt = 0
        while (!userStopped.get() && sessionSeq.get() == mySeq) {
            try {
                if (attempt > 0) {
                    updateState(
                        state.copy(
                            connectionState = PcAudioConnectionState.RECONNECTING,
                            kbps = 0,
                            reconnectAttempt = attempt,
                            error = null,
                        ),
                    )
                    BeamService.setAudioState(
                        context = app,
                        active = true,
                        title = "PC Audio · ${endpoint.host}",
                        subtitle = "Reconnecting ($attempt/$MAX_RECONNECT_ATTEMPTS)...",
                        isPlaying = true,
                    )
                    Thread.sleep(RECONNECT_DELAY_MS)
                    if (userStopped.get() || sessionSeq.get() != mySeq) break
                }

                streamOnce(app, endpoint, mySeq)
                if (userStopped.get() || sessionSeq.get() != mySeq) break
                attempt += 1
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                if (userStopped.get() || sessionSeq.get() != mySeq) break
                attempt += 1
                if (attempt > MAX_RECONNECT_ATTEMPTS) {
                    val msg = e.message?.takeIf { it.isNotBlank() } ?: "Connection lost"
                    updateState(
                        state.copy(
                            connectionState = PcAudioConnectionState.ERROR,
                            kbps = 0,
                            reconnectAttempt = 0,
                            error = msg,
                        ),
                    )
                    break
                }
            } finally {
                closeActiveSocket()
                releaseAudioTrack()
            }
        }

        if (!userStopped.get() && sessionSeq.get() == mySeq && state.connectionState != PcAudioConnectionState.ERROR) {
            updateState(
                state.copy(
                    connectionState = PcAudioConnectionState.STOPPED,
                    kbps = 0,
                    reconnectAttempt = 0,
                ),
            )
        }
        if (sessionSeq.get() == mySeq) {
            abandonAudioFocus()
            if (!AudioPlayerManager.getState().isPlaying) {
                BeamService.setAudioState(
                    context = app,
                    active = false,
                    title = null,
                    subtitle = null,
                    isPlaying = false,
                )
            }
        }
    }

    private fun streamOnce(app: Context, endpoint: PcAudioEndpoint, mySeq: Int) {
        val socket = Socket()
        activeSocket = socket
        socket.tcpNoDelay = true
        socket.soTimeout = SO_TIMEOUT_MS
        socket.connect(InetSocketAddress(endpoint.host, endpoint.port), CONNECT_TIMEOUT_MS)

        val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
        val output = socket.getOutputStream()

        val wsKeyBytes = ByteArray(16)
        rng.nextBytes(wsKeyBytes)
        val wsKey = Base64.encodeToString(wsKeyBytes, Base64.NO_WRAP)
        val expectedAccept = computeWsAccept(wsKey)

        val req = buildString {
            append("GET ").append(endpoint.wsPathWithQuery).append(" HTTP/1.1\r\n")
            append("Host: ").append(endpoint.host).append(':').append(endpoint.port).append("\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            append("\r\n")
        }
        output.write(req.toByteArray(Charsets.US_ASCII))
        output.flush()

        // Parse HTTP 101 response headers
        val statusLine = readAsciiLine(input)
        if (!statusLine.contains(" 101 ")) {
            val friendlyMsg = when {
                statusLine.contains(" 503 ") -> "PC Audio Stream is not started on PC. Open PC Audio tab on desktop and click Start."
                statusLine.contains(" 403 ") -> "Access denied by PC (403). Please reconnect to your PC."
                else -> "Server rejected WebSocket: $statusLine"
            }
            throw IOException(friendlyMsg)
        }
        var acceptHeader = ""
        while (true) {
            val line = readAsciiLine(input)
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim()
                val value = line.substring(colon + 1).trim()
                if (key.equals("Sec-WebSocket-Accept", ignoreCase = true)) {
                    acceptHeader = value
                }
            }
        }
        if (acceptHeader != expectedAccept) {
            throw IOException("Invalid Sec-WebSocket-Accept header")
        }

        var sampleRate = 48000
        var channels = 2
        var track: AudioTrack? = null
        var activePreset = currentPreset
        var bytesThisSec = 0L
        var lastRateTickNs = System.nanoTime()

        updateState(
            state.copy(
                connectionState = PcAudioConnectionState.LIVE,
                host = endpoint.displayHost,
                modeLabel = endpoint.modeLabel,
                sampleRate = sampleRate,
                channels = channels,
                kbps = 0,
                reconnectAttempt = 0,
                error = null,
            ),
        )
        BeamService.setAudioState(
            context = app,
            active = true,
            title = "PC Audio · ${endpoint.modeLabel}",
            subtitle = "Live · ${sampleRate / 1000} kHz",
            isPlaying = true,
        )

        val wsWriteLock = Any()

        while (!userStopped.get() && sessionSeq.get() == mySeq) {
            val frame = readWsFrame(input)
            when (frame.opcode) {
                0x01 -> {
                    val text = String(frame.payload, Charsets.UTF_8)
                    try {
                        val json = JSONObject(text)
                        val sr = json.optInt("sampleRate", sampleRate)
                        val ch = json.optInt("channels", channels)
                        if (sr in 8000..192000 && (ch == 1 || ch == 2)) {
                            sampleRate = sr
                            channels = ch
                            activePreset = currentPreset
                            releaseAudioTrack()
                            track = buildAudioTrack(sampleRate, channels, activePreset)
                            activeAudioTrack = track
                            track.play()
                            updateState(
                                state.copy(
                                    connectionState = PcAudioConnectionState.LIVE,
                                    sampleRate = sampleRate,
                                    channels = channels,
                                ),
                            )
                        }
                    } catch (_: Exception) {}
                }
                0x02 -> {
                    if (activePreset != currentPreset || track == null) {
                        activePreset = currentPreset
                        releaseAudioTrack()
                        track = buildAudioTrack(sampleRate, channels, activePreset)
                        activeAudioTrack = track
                        track.play()
                    }
                    val pcm = frame.payload
                    if (pcm.isNotEmpty()) {
                        track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                        bytesThisSec += pcm.size
                    }
                }
                0x09 -> {
                    // Ping -> respond with masked Pong (RFC 6455)
                    synchronized(wsWriteLock) {
                        sendMaskedClientFrame(output, 0x0A, frame.payload)
                    }
                }
                0x08 -> {
                    // Close
                    synchronized(wsWriteLock) {
                        try {
                            sendMaskedClientFrame(output, 0x08, ByteArray(0))
                        } catch (_: Exception) {}
                    }
                    return
                }
                else -> {
                    // Ignore other opcodes
                }
            }

            val nowNs = System.nanoTime()
            if (nowNs - lastRateTickNs >= 1_000_000_000L) {
                val elapsedSec = ((nowNs - lastRateTickNs) / 1_000_000_000.0).coerceAtLeast(0.1)
                val kbps = ((bytesThisSec * 8.0) / 1000.0 / elapsedSec).toInt()
                bytesThisSec = 0L
                lastRateTickNs = nowNs
                updateState(
                    state.copy(
                        connectionState = PcAudioConnectionState.LIVE,
                        host = endpoint.displayHost,
                        modeLabel = endpoint.modeLabel,
                        sampleRate = sampleRate,
                        channels = channels,
                        kbps = kbps,
                        reconnectAttempt = 0,
                        error = null,
                    ),
                )
                BeamService.setAudioState(
                    context = app,
                    active = true,
                    title = "PC Audio · ${endpoint.modeLabel}",
                    subtitle = "Live · ${sampleRate / 1000} kHz · $kbps kbps",
                    isPlaying = true,
                )
            }
        }
    }

    private fun buildAudioTrack(
        sampleRate: Int,
        channels: Int,
        preset: PcAudioBufferPreset,
    ): AudioTrack {
        val channelMask = if (channels == 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4096)
        val bufferSize = (minBuf * preset.multiplier).coerceAtLeast(minBuf)

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val fmt = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(channelMask)
            .build()

        val builder = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(fmt)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bufferSize)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }
        return builder.build().apply {
            setVolume(currentVolume.coerceIn(0f, 1f))
        }
    }

    private fun computeWsAccept(secWebSocketKey: String): String {
        val sha1 = MessageDigest.getInstance("SHA-1")
        sha1.update((secWebSocketKey.trim() + WS_GUID).toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(sha1.digest(), Base64.NO_WRAP)
    }

    private fun readAsciiLine(input: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) throw EOFException("Unexpected EOF during HTTP handshake")
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 8192) throw IOException("HTTP header line too long")
        }
        return sb.toString()
    }

    private class WsFrame(val opcode: Int, val payload: ByteArray)

    private fun readWsFrame(input: InputStream): WsFrame {
        val b0 = input.read()
        val b1 = input.read()
        if (b0 == -1 || b1 == -1) throw EOFException("WebSocket closed")

        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var length = (b1 and 0x7F).toLong()

        when (length) {
            126L -> {
                val hi = input.read()
                val lo = input.read()
                if (hi == -1 || lo == -1) throw EOFException("Unexpected EOF reading length")
                length = ((hi shl 8) or lo).toLong()
            }
            127L -> {
                var v = 0L
                for (i in 0 until 8) {
                    val b = input.read()
                    if (b == -1) throw EOFException("Unexpected EOF reading extended length")
                    v = (v shl 8) or (b.toLong() and 0xFFL)
                }
                length = v
            }
        }
        if (length < 0 || length > 4 * 1024 * 1024) {
            throw IOException("Invalid WebSocket frame size: $length")
        }

        val maskKey = if (masked) readFully(input, 4) else null
        val payload = readFully(input, length.toInt())
        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }
        return WsFrame(opcode, payload)
    }

    private fun readFully(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = input.read(buf, off, count - off)
            if (n < 0) throw EOFException("Unexpected EOF")
            off += n
        }
        return buf
    }

    private fun sendMaskedClientFrame(output: OutputStream, opcode: Int, payload: ByteArray) {
        val mask = ByteArray(4)
        rng.nextBytes(mask)
        val len = payload.size
        output.write(0x80 or (opcode and 0x0F))
        when {
            len < 126 -> output.write(0x80 or len)
            len <= 65535 -> {
                output.write(0x80 or 126)
                output.write((len ushr 8) and 0xFF)
                output.write(len and 0xFF)
            }
            else -> {
                output.write(0x80 or 127)
                val l = len.toLong()
                for (i in 7 downTo 0) {
                    output.write(((l ushr (i * 8)) and 0xFFL).toInt())
                }
            }
        }
        output.write(mask)
        val masked = ByteArray(len)
        for (i in 0 until len) {
            masked[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        }
        output.write(masked)
        output.flush()
    }

    private fun requestAudioFocus(context: Context) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager = am
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setOnAudioFocusChangeListener(focusChangeListener, mainHandler)
                    .build()
                focusRequest = req
                hasAudioFocus = am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else {
                @Suppress("DEPRECATION")
                hasAudioFocus = am.requestAudioFocus(
                    focusChangeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN,
                ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        } catch (_: Exception) {}
    }

    private fun abandonAudioFocus() {
        try {
            val am = audioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(focusChangeListener)
            }
        } catch (_: Exception) {}
        hasAudioFocus = false
    }

    private fun closeActiveSocket() {
        val s = activeSocket
        activeSocket = null
        if (s != null) {
            try {
                s.close()
            } catch (_: Exception) {}
        }
    }

    private fun releaseAudioTrack() {
        val t = activeAudioTrack
        activeAudioTrack = null
        if (t != null) {
            try {
                t.pause()
                t.flush()
                t.release()
            } catch (_: Exception) {}
        }
    }

    private fun updateState(next: PcAudioState) {
        state = next
        mainHandler.post {
            for (l in listeners) {
                l.onPcAudioStateChanged(next)
            }
        }
    }
}
