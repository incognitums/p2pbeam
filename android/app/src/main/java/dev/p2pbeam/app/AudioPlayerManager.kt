package dev.p2pbeam.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.io.File
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

data class AudioTrack(
    val id: String,
    val title: String,
    val subtitle: String,
    val uri: Uri,
    val fallbackUri: Uri? = null,
    val isRemote: Boolean,
    val fileSize: Long = 0L,
    val downloadUrl: String? = null,
    val hostName: String = "",
    val remoteRelPath: String = "",
    val localFilePath: String = "",
)

data class AudioPlayerState(
    val tracks: List<AudioTrack> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Int = 0,
    val durationMs: Int = 0,
    val speed: Float = 1.0f,
    val repeatOne: Boolean = false,
    val shuffle: Boolean = false,
    val sleepEndsAtMs: Long = 0L,
    val error: String? = null,
    val activePlaylistId: String? = null,
    val activePlaylistName: String? = null,
    val artworkVersion: Int = 0,
) {
    val currentTrack: AudioTrack?
        get() = tracks.getOrNull(currentIndex)
}

interface AudioPlayerListener {
    fun onAudioStateChanged(state: AudioPlayerState)
}

object AudioPlayerManager {
    private const val PREFS_POS = "p2pbeam_audio_pos"
    private const val MAX_SAVED_POS = 150
    private const val TICK_MS = 500L
    private const val SAVE_INTERVAL_TICKS = 10
    private const val PREV_RESTART_THRESHOLD_MS = 4_000
    private const val SEEK_STEP_MS = 15_000
    private const val FADE_OUT_MS = 260L
    private const val FADE_IN_MS = 360L
    private const val RESUME_FADE_IN_MS = 180L
    private const val FADE_STEP_MS = 20L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<AudioPlayerListener>()
    private val artExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "p2pbeam-audio-art").apply { isDaemon = true }
    }
    private val artworkCache = LruCache<String, Bitmap>(12)
    private val noArtworkIds = HashSet<String>()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var state = AudioPlayerState()

    private var mediaPlayer: MediaPlayer? = null
    private var mediaPrepared = false
    private var triedFallback = false
    private var playWhenPrepared = false
    private var saveTickCounter = 0

    private var mediaSession: MediaSession? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var resumeOnFocusGain = false
    @Volatile
    private var isDucked = false
    private var currentVolume = 1.0f
    private var fadeInRunnable: Runnable? = null
    private var fadingOutPlayer: MediaPlayer? = null
    private var fadeOutRunnable: Runnable? = null

    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        val ctx = appContext ?: return@OnAudioFocusChangeListener
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                resumeOnFocusGain = false
                pauseInternal(ctx)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                resumeOnFocusGain = state.isPlaying
                pauseInternal(ctx)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                isDucked = true
                cancelFadeIn()
                currentVolume = 0.25f
                try {
                    mediaPlayer?.setVolume(0.25f, 0.25f)
                } catch (_: Exception) {}
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                isDucked = false
                if (fadeInRunnable == null) {
                    currentVolume = 1.0f
                    try {
                        mediaPlayer?.setVolume(1.0f, 1.0f)
                    } catch (_: Exception) {}
                }
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false
                    resumeInternal(ctx)
                }
            }
        }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            val mp = mediaPlayer
            if (mp != null && mediaPrepared && state.isPlaying) {
                val pos = try {
                    mp.currentPosition.coerceAtLeast(0)
                } catch (_: Exception) {
                    state.positionMs
                }
                val dur = try {
                    mp.duration.coerceAtLeast(0)
                } catch (_: Exception) {
                    state.durationMs
                }
                state = state.copy(positionMs = pos, durationMs = dur)
                saveTickCounter++
                if (saveTickCounter >= SAVE_INTERVAL_TICKS) {
                    saveTickCounter = 0
                    persistCurrentPosition(pos, dur)
                }
                syncMediaSessionPlayback()
                notifyListeners()
                mainHandler.postDelayed(this, TICK_MS)
            }
        }
    }

    private val sleepRunnable = Runnable {
        val ctx = appContext
        state = state.copy(sleepEndsAtMs = 0L)
        if (ctx != null) {
            pauseInternal(ctx)
        } else {
            notifyListeners()
        }
    }

    fun getState(): AudioPlayerState = state

    fun getMediaSessionToken(): MediaSession.Token? = mediaSession?.sessionToken

    fun addListener(listener: AudioPlayerListener) {
        listeners.add(listener)
        listener.onAudioStateChanged(state)
    }

    fun removeListener(listener: AudioPlayerListener) {
        listeners.remove(listener)
    }

    fun playPlaylist(
        context: Context,
        tracks: List<AudioTrack>,
        startIndex: Int,
        playlistId: String? = null,
        playlistName: String? = null,
    ) {
        if (tracks.isEmpty()) return
        val app = context.applicationContext
        appContext = app
        val safeIdx = startIndex.coerceIn(0, tracks.lastIndex)
        persistCurrentPosition(state.positionMs, state.durationMs)
        state = state.copy(
            tracks = tracks,
            currentIndex = safeIdx,
            error = null,
            activePlaylistId = playlistId,
            activePlaylistName = playlistName,
        )
        mainHandler.post { loadAndPlayTrack(app, tracks[safeIdx], autoPlay = true, useFallback = false) }
    }

    fun attachPlaylist(playlistId: String, playlistName: String) {
        mainHandler.post {
            state = state.copy(activePlaylistId = playlistId, activePlaylistName = playlistName)
            notifyListeners()
        }
    }

    fun moveTrack(context: Context, fromIndex: Int, toIndex: Int) {
        val app = context.applicationContext
        appContext = app
        mainHandler.post {
            val cur = state.tracks
            if (fromIndex !in cur.indices || toIndex !in cur.indices || fromIndex == toIndex) return@post
            val playingId = state.currentTrack?.id
            val next = cur.toMutableList()
            val item = next.removeAt(fromIndex)
            next.add(toIndex, item)
            val newIdx = if (playingId != null) {
                next.indexOfFirst { it.id == playingId }.coerceAtLeast(0)
            } else {
                state.currentIndex.coerceIn(0, next.lastIndex)
            }
            state = state.copy(tracks = next, currentIndex = newIdx)
            state.activePlaylistId?.let { plId -> syncOrderToSavedPlaylist(app, plId, next) }
            notifyListeners()
        }
    }

    fun reorderTracks(context: Context, newTracks: List<AudioTrack>) {
        val app = context.applicationContext
        appContext = app
        mainHandler.post {
            if (newTracks.isEmpty()) return@post
            val playingId = state.currentTrack?.id
            val newIdx = if (playingId != null) {
                newTracks.indexOfFirst { it.id == playingId }.coerceAtLeast(0)
            } else {
                0
            }
            state = state.copy(tracks = newTracks, currentIndex = newIdx)
            state.activePlaylistId?.let { plId -> syncOrderToSavedPlaylist(app, plId, newTracks) }
            notifyListeners()
        }
    }

    fun syncTracksFromPlaylist(resolvedTracks: List<AudioTrack>) {
        mainHandler.post {
            val app = appContext
            val curTrack = state.currentTrack
            if (resolvedTracks.isEmpty()) {
                if (app != null) stopInternal(app)
                return@post
            }
            val foundIdx = curTrack?.let { ct -> resolvedTracks.indexOfFirst { it.id == ct.id } } ?: -1
            if (foundIdx >= 0) {
                state = state.copy(tracks = resolvedTracks, currentIndex = foundIdx)
                notifyListeners()
            } else {
                val wasPlaying = state.isPlaying
                state = state.copy(tracks = resolvedTracks, currentIndex = 0, error = null)
                if (app != null) {
                    loadAndPlayTrack(app, resolvedTracks[0], autoPlay = wasPlaying, useFallback = false)
                } else {
                    notifyListeners()
                }
            }
        }
    }

    fun removeTrackAt(context: Context, index: Int) {
        val app = context.applicationContext
        appContext = app
        mainHandler.post {
            val cur = state.tracks
            if (index !in cur.indices) return@post
            val removed = cur[index]
            val next = cur.toMutableList().apply { removeAt(index) }
            state.activePlaylistId?.let { plId ->
                LibraryStore.removeTrackFromPlaylist(app, plId, removed.id)
            }
            if (next.isEmpty()) {
                stopInternal(app)
                return@post
            }
            val oldIdx = state.currentIndex
            when {
                index < oldIdx -> {
                    state = state.copy(tracks = next, currentIndex = oldIdx - 1)
                    notifyListeners()
                }
                index > oldIdx -> {
                    state = state.copy(tracks = next)
                    notifyListeners()
                }
                else -> {
                    val wasPlaying = state.isPlaying
                    val nextIdx = index.coerceAtMost(next.lastIndex)
                    state = state.copy(tracks = next, currentIndex = nextIdx, error = null)
                    loadAndPlayTrack(app, next[nextIdx], autoPlay = wasPlaying, useFallback = false)
                }
            }
        }
    }

    private fun syncOrderToSavedPlaylist(
        context: Context,
        playlistId: String,
        orderedAudio: List<AudioTrack>,
    ) {
        val pl = LibraryStore.findPlaylist(context, playlistId) ?: return
        val byId = pl.tracks.associateBy { it.id }
        val reordered = ArrayList<SavedTrackItem>(pl.tracks.size)
        val seen = HashSet<String>()
        for (t in orderedAudio) {
            val item = byId[t.id] ?: LibraryStore.fromAudioTrack(t)
            if (seen.add(item.id)) reordered.add(item)
        }
        for (item in pl.tracks) {
            if (seen.add(item.id)) reordered.add(item)
        }
        LibraryStore.replacePlaylistTracks(context, playlistId, reordered)
    }

    fun playIndex(context: Context, index: Int) {
        val tracks = state.tracks
        if (index !in tracks.indices) return
        val app = context.applicationContext
        appContext = app
        persistCurrentPosition(state.positionMs, state.durationMs)
        state = state.copy(currentIndex = index, error = null)
        mainHandler.post { loadAndPlayTrack(app, tracks[index], autoPlay = true, useFallback = false) }
    }

    fun togglePlayPause(context: Context) {
        val app = context.applicationContext
        appContext = app
        mainHandler.post {
            if (state.isPlaying) {
                pauseInternal(app)
            } else {
                resumeInternal(app)
            }
        }
    }

    fun pause(context: Context) {
        val app = context.applicationContext
        appContext = app
        mainHandler.post { pauseInternal(app) }
    }

    fun resume(context: Context) {
        val app = context.applicationContext
        appContext = app
        mainHandler.post { resumeInternal(app) }
    }

    fun next(context: Context) {
        val tracks = state.tracks
        if (tracks.isEmpty()) return
        playIndex(context, pickNextIndex())
    }

    fun previous(context: Context) {
        val tracks = state.tracks
        if (tracks.isEmpty()) return
        if (state.positionMs > PREV_RESTART_THRESHOLD_MS) {
            seekTo(0)
            return
        }
        val prevIdx = if (state.currentIndex > 0) state.currentIndex - 1 else tracks.lastIndex
        playIndex(context, prevIdx)
    }

    fun seekTo(positionMs: Int) {
        mainHandler.post {
            val mp = mediaPlayer ?: return@post
            if (!mediaPrepared) return@post
            val dur = state.durationMs
            val clamped = if (dur > 0) positionMs.coerceIn(0, dur) else positionMs.coerceAtLeast(0)
            try {
                mp.seekTo(clamped)
                state = state.copy(positionMs = clamped)
                persistCurrentPosition(clamped, dur)
                syncMediaSessionPlayback()
                notifyListeners()
            } catch (_: Exception) {}
        }
    }

    fun seekBy(deltaMs: Int = SEEK_STEP_MS) {
        seekTo(state.positionMs + deltaMs)
    }

    fun setSpeed(speed: Float) {
        mainHandler.post {
            val clamped = speed.coerceIn(0.5f, 2.5f)
            state = state.copy(speed = clamped)
            if (mediaPrepared && state.isPlaying) {
                applyPlaybackSpeed(mediaPlayer, clamped)
            }
            syncMediaSessionPlayback()
            notifyListeners()
        }
    }

    fun toggleRepeatOne() {
        mainHandler.post {
            state = state.copy(repeatOne = !state.repeatOne)
            notifyListeners()
        }
    }

    fun toggleShuffle() {
        mainHandler.post {
            state = state.copy(shuffle = !state.shuffle)
            notifyListeners()
        }
    }

    private fun pickNextIndex(): Int {
        val size = state.tracks.size
        if (size <= 1) return 0
        if (state.shuffle) {
            var candidate = kotlin.random.Random.nextInt(size)
            if (candidate == state.currentIndex) {
                candidate = (candidate + 1) % size
            }
            return candidate
        }
        return if (state.currentIndex + 1 < size) state.currentIndex + 1 else 0
    }

    fun setSleepTimerMinutes(context: Context, minutes: Int) {
        val app = context.applicationContext
        appContext = app
        mainHandler.post {
            mainHandler.removeCallbacks(sleepRunnable)
            if (minutes <= 0) {
                state = state.copy(sleepEndsAtMs = 0L)
            } else {
                val delayMs = minutes * 60_000L
                state = state.copy(sleepEndsAtMs = System.currentTimeMillis() + delayMs)
                mainHandler.postDelayed(sleepRunnable, delayMs)
            }
            notifyListeners()
        }
    }

    fun stop(context: Context) {
        val app = context.applicationContext
        appContext = app
        mainHandler.post { stopInternal(app) }
    }

    fun stopIfRemote(context: Context) {
        if (state.currentTrack?.isRemote == true) {
            stop(context)
        }
    }

    fun formatTimeMs(ms: Int): String {
        val totalSec = (ms.coerceAtLeast(0)) / 1000
        val hrs = totalSec / 3600
        val mins = (totalSec % 3600) / 60
        val secs = totalSec % 60
        return if (hrs > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    fun getCurrentArtwork(): Bitmap? =
        state.currentTrack?.id?.let { synchronized(artworkCache) { artworkCache.get(it) } }

    private fun decodeDownsampledBitmap(bytes: ByteArray, maxDim: Int = 512): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while (w / sample > maxDim || h / sample > maxDim) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }.getOrNull()
    }

    private fun loadArtworkAsync(context: Context, track: AudioTrack, targetUri: Uri) {
        val alreadyChecked = synchronized(artworkCache) {
            artworkCache.get(track.id) != null || noArtworkIds.contains(track.id)
        }
        if (alreadyChecked) return
        val appCtx = context.applicationContext
        artExecutor.execute {
            val bmp = runCatching {
                val mmr = MediaMetadataRetriever()
                try {
                    if (!track.isRemote && track.localFilePath.isNotBlank() && File(track.localFilePath).isFile) {
                        mmr.setDataSource(track.localFilePath)
                    } else if (!track.isRemote) {
                        mmr.setDataSource(appCtx, targetUri)
                    } else {
                        mmr.setDataSource(targetUri.toString(), emptyMap())
                    }
                    val raw = mmr.embeddedPicture
                    if (raw != null && raw.isNotEmpty()) decodeDownsampledBitmap(raw, 512) else null
                } finally {
                    runCatching { mmr.release() }
                }
            }.getOrNull()

            synchronized(artworkCache) {
                if (bmp != null) {
                    noArtworkIds.remove(track.id)
                    artworkCache.put(track.id, bmp)
                } else {
                    if (noArtworkIds.size > 200) noArtworkIds.clear()
                    noArtworkIds.add(track.id)
                }
            }
            if (bmp != null) {
                mainHandler.post {
                    if (state.currentTrack?.id == track.id) {
                        state = state.copy(artworkVersion = state.artworkVersion + 1)
                        updateMediaSessionMetadata(track, state.durationMs.toLong())
                        syncBeamService(appCtx, active = true, isPlaying = state.isPlaying)
                        notifyListeners()
                    }
                }
            }
        }
    }

    private fun loadAndPlayTrack(context: Context, track: AudioTrack, autoPlay: Boolean, useFallback: Boolean) {
        val outgoingMp = mediaPlayer
        if (outgoingMp != null && mediaPrepared && state.isPlaying) {
            cancelFadeIn()
            mediaPlayer = null
            mediaPrepared = false
            fadeOutAndRelease(outgoingMp, currentVolume, FADE_OUT_MS)
        } else {
            releasePlayer()
        }
        triedFallback = useFallback
        playWhenPrepared = autoPlay
        saveTickCounter = 0

        state = state.copy(
            isPlaying = false,
            isBuffering = true,
            positionMs = 0,
            durationMs = 0,
            error = null,
        )
        notifyListeners()
        ensureMediaSession(context)
        updateMediaSessionMetadata(track, 0L)
        syncMediaSessionPlayback()
        syncBeamService(context, active = true, isPlaying = false)

        if (autoPlay && !requestFocus(context)) {
            state = state.copy(isBuffering = false, error = "Audio focus denied by system")
            notifyListeners()
            return
        }

        val targetUri = if (useFallback && track.fallbackUri != null) track.fallbackUri else track.uri
        loadArtworkAsync(context, track, targetUri)
        DebugLogManager.log(
            context,
            "audio",
            "loadAndPlay title=${track.title} remote=${track.isRemote} fallback=$useFallback",
        )
        val mp = MediaPlayer()
        mediaPlayer = mp
        try {
            mp.setAudioAttributes(audioAttributes)
            mp.setDataSource(context, targetUri)
            mp.setOnPreparedListener { preparedMp ->
                if (mediaPlayer !== preparedMp) return@setOnPreparedListener
                mediaPrepared = true
                val dur = try { preparedMp.duration.coerceAtLeast(0) } catch (_: Exception) { 0 }
                val savedPos = readSavedPosition(track.id)
                if (savedPos in 5_000 until (dur - 10_000).coerceAtLeast(5_001)) {
                    try { preparedMp.seekTo(savedPos) } catch (_: Exception) {}
                }
                val startPos = try { preparedMp.currentPosition.coerceAtLeast(0) } catch (_: Exception) { 0 }
                state = state.copy(isBuffering = false, durationMs = dur, positionMs = startPos, error = null)
                state.activePlaylistId?.let { plId ->
                    LibraryStore.recordPlaylistPlayback(
                        context = context,
                        playlistId = plId,
                        trackId = track.id,
                        title = track.title,
                        positionMs = startPos.coerceAtLeast(0),
                        durationMs = dur.coerceAtLeast(0),
                    )
                }
                updateMediaSessionMetadata(track, dur.toLong())
                if (playWhenPrepared) {
                    startPreparedPlayer(context, preparedMp, FADE_IN_MS)
                } else {
                    syncMediaSessionPlayback()
                    notifyListeners()
                }
            }
            mp.setOnCompletionListener { completedMp ->
                if (mediaPlayer !== completedMp) return@setOnCompletionListener
                clearSavedPosition(track.id)
                mainHandler.removeCallbacks(tickRunnable)
                if (state.repeatOne) {
                    loadAndPlayTrack(context, track, autoPlay = true, useFallback = triedFallback)
                } else if (state.tracks.size > 1 && (state.shuffle || state.currentIndex + 1 < state.tracks.size)) {
                    val nextIdx = pickNextIndex()
                    state = state.copy(currentIndex = nextIdx, error = null)
                    loadAndPlayTrack(context, state.tracks[nextIdx], autoPlay = true, useFallback = false)
                } else {
                    state = state.copy(isPlaying = false, positionMs = state.durationMs)
                    syncMediaSessionPlayback()
                    syncBeamService(context, active = true, isPlaying = false)
                    notifyListeners()
                }
            }
            mp.setOnErrorListener { errorMp, what, extra ->
                if (mediaPlayer !== errorMp) return@setOnErrorListener true
                DebugLogManager.log(
                    context,
                    "audio",
                    "error title=${track.title} what=$what extra=$extra fallback=$triedFallback",
                )
                if (!triedFallback && track.fallbackUri != null && track.fallbackUri != track.uri) {
                    loadAndPlayTrack(context, track, autoPlay = playWhenPrepared, useFallback = true)
                    return@setOnErrorListener true
                }
                mainHandler.removeCallbacks(tickRunnable)
                mediaPrepared = false
                state = state.copy(
                    isPlaying = false,
                    isBuffering = false,
                    error = "Cannot play audio (code $what/$extra)",
                )
                syncMediaSessionPlayback()
                syncBeamService(context, active = false, isPlaying = false)
                notifyListeners()
                true
            }
            mp.prepareAsync()
        } catch (e: Exception) {
            releasePlayer()
            if (!triedFallback && track.fallbackUri != null && track.fallbackUri != track.uri) {
                loadAndPlayTrack(context, track, autoPlay = autoPlay, useFallback = true)
                return
            }
            state = state.copy(
                isPlaying = false,
                isBuffering = false,
                error = e.message ?: "Unable to load audio",
            )
            syncBeamService(context, active = false, isPlaying = false)
            notifyListeners()
        }
    }

    private fun startPreparedPlayer(context: Context, mp: MediaPlayer, fadeInMs: Long = FADE_IN_MS) {
        try {
            val targetVol = if (isDucked) 0.25f else 1.0f
            val initVol = if (fadeInMs > 0L) 0f else targetVol
            currentVolume = initVol
            try { mp.setVolume(initVol, initVol) } catch (_: Exception) {}
            mp.start()
            if (kotlin.math.abs(state.speed - 1.0f) > 0.05f) {
                applyPlaybackSpeed(mp, state.speed)
            }
            state = state.copy(isPlaying = true, isBuffering = false, error = null)
            mainHandler.removeCallbacks(tickRunnable)
            mainHandler.postDelayed(tickRunnable, TICK_MS)
            syncMediaSessionPlayback()
            syncBeamService(context, active = true, isPlaying = true)
            notifyListeners()
            startFadeIn(mp, fadeInMs)
        } catch (e: Exception) {
            state = state.copy(isPlaying = false, error = e.message ?: "Playback error")
            notifyListeners()
        }
    }

    private fun pauseInternal(context: Context) {
        val mp = mediaPlayer
        mainHandler.removeCallbacks(tickRunnable)
        cancelFadeIn()
        playWhenPrepared = false
        if (mp != null && mediaPrepared) {
            try {
                if (mp.isPlaying) mp.pause()
                val pos = mp.currentPosition.coerceAtLeast(0)
                state = state.copy(isPlaying = false, positionMs = pos)
                persistCurrentPosition(pos, state.durationMs)
            } catch (_: Exception) {
                state = state.copy(isPlaying = false)
            }
        } else {
            state = state.copy(isPlaying = false)
        }
        syncMediaSessionPlayback()
        syncBeamService(context, active = state.currentTrack != null, isPlaying = false)
        notifyListeners()
    }

    private fun resumeInternal(context: Context) {
        val track = state.currentTrack ?: return
        val mp = mediaPlayer
        if (mp != null && mediaPrepared) {
            if (!requestFocus(context)) return
            startPreparedPlayer(context, mp, RESUME_FADE_IN_MS)
        } else if (!state.isBuffering) {
            loadAndPlayTrack(context, track, autoPlay = true, useFallback = triedFallback)
        } else {
            playWhenPrepared = true
        }
    }

    private fun stopInternal(context: Context) {
        persistCurrentPosition(state.positionMs, state.durationMs)
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.removeCallbacks(sleepRunnable)
        releasePlayer()
        abandonFocus()
        releaseMediaSession()
        state = AudioPlayerState(speed = state.speed, repeatOne = state.repeatOne, shuffle = state.shuffle)
        syncBeamService(context, active = false, isPlaying = false)
        notifyListeners()
    }

    private fun cancelFadeIn() {
        fadeInRunnable?.let { mainHandler.removeCallbacks(it) }
        fadeInRunnable = null
    }

    private fun cancelFadeOut() {
        fadeOutRunnable?.let { mainHandler.removeCallbacks(it) }
        fadeOutRunnable = null
        val old = fadingOutPlayer
        fadingOutPlayer = null
        if (old != null) {
            try { old.reset() } catch (_: Exception) {}
            try { old.release() } catch (_: Exception) {}
        }
    }

    private fun fadeOutAndRelease(mp: MediaPlayer, startVol: Float, durationMs: Long) {
        cancelFadeOut()
        fadingOutPlayer = mp
        val steps = (durationMs / FADE_STEP_MS).toInt().coerceAtLeast(1)
        val initial = startVol.coerceIn(0f, 1f)
        var step = 0
        val runnable = object : Runnable {
            override fun run() {
                if (fadingOutPlayer !== mp) return
                step += 1
                if (step >= steps || initial <= 0.01f) {
                    try { mp.setVolume(0f, 0f) } catch (_: Exception) {}
                    cancelFadeOut()
                    return
                }
                val t = 1f - (step.toFloat() / steps.toFloat())
                val vol = (initial * t * t).coerceIn(0f, 1f)
                try { mp.setVolume(vol, vol) } catch (_: Exception) {}
                mainHandler.postDelayed(this, FADE_STEP_MS)
            }
        }
        fadeOutRunnable = runnable
        mainHandler.postDelayed(runnable, FADE_STEP_MS)
    }

    private fun startFadeIn(mp: MediaPlayer, durationMs: Long) {
        cancelFadeIn()
        val targetVol = if (isDucked) 0.25f else 1.0f
        if (durationMs <= 0L) {
            currentVolume = targetVol
            try { mp.setVolume(targetVol, targetVol) } catch (_: Exception) {}
            return
        }
        val steps = (durationMs / FADE_STEP_MS).toInt().coerceAtLeast(1)
        var step = 0
        val runnable = object : Runnable {
            override fun run() {
                if (mediaPlayer !== mp || !state.isPlaying) {
                    fadeInRunnable = null
                    return
                }
                step += 1
                val progress = (step.toFloat() / steps.toFloat()).coerceIn(0f, 1f)
                val eased = 1f - (1f - progress) * (1f - progress)
                val vol = ((if (isDucked) 0.25f else 1.0f) * eased).coerceIn(0f, 1f)
                currentVolume = vol
                try { mp.setVolume(vol, vol) } catch (_: Exception) {}
                if (step < steps) {
                    mainHandler.postDelayed(this, FADE_STEP_MS)
                } else {
                    fadeInRunnable = null
                }
            }
        }
        fadeInRunnable = runnable
        mainHandler.postDelayed(runnable, FADE_STEP_MS)
    }

    private fun releasePlayer() {
        cancelFadeIn()
        cancelFadeOut()
        mediaPrepared = false
        currentVolume = if (isDucked) 0.25f else 1.0f
        val mp = mediaPlayer
        mediaPlayer = null
        if (mp != null) {
            try { mp.reset() } catch (_: Exception) {}
            try { mp.release() } catch (_: Exception) {}
        }
    }

    private fun applyPlaybackSpeed(mp: MediaPlayer?, speed: Float) {
        if (mp == null || !mediaPrepared) return
        try {
            mp.playbackParams = mp.playbackParams.setSpeed(speed)
        } catch (_: Exception) {}
    }

    private fun requestFocus(context: Context): Boolean {
        if (hasAudioFocus) return true
        val am = audioManager ?: (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).also {
            audioManager = it
        }
        val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(audioAttributes)
            .setOnAudioFocusChangeListener(focusChangeListener, mainHandler)
            .build()
            .also { focusRequest = it }
        val res = am.requestAudioFocus(req)
        hasAudioFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        return hasAudioFocus
    }

    private fun abandonFocus() {
        val am = audioManager ?: return
        val req = focusRequest ?: return
        try { am.abandonAudioFocusRequest(req) } catch (_: Exception) {}
        hasAudioFocus = false
        resumeOnFocusGain = false
    }

    private fun ensureMediaSession(context: Context) {
        if (mediaSession != null) return
        val session = MediaSession(context, "p2pbeam:audio")
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() { resume(context) }
            override fun onPause() { pause(context) }
            override fun onSkipToNext() { next(context) }
            override fun onSkipToPrevious() { previous(context) }
            override fun onSeekTo(pos: Long) { seekTo(pos.toInt()) }
            override fun onStop() { stop(context) }
        })
        session.isActive = true
        mediaSession = session
    }

    private fun updateMediaSessionMetadata(track: AudioTrack, durationMs: Long) {
        val session = mediaSession ?: return
        val builder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, track.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, track.subtitle)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
        val art = synchronized(artworkCache) { artworkCache.get(track.id) }
        if (art != null) {
            builder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
        }
        session.setMetadata(builder.build())
    }

    private fun syncMediaSessionPlayback() {
        val session = mediaSession ?: return
        val playbackState = when {
            state.isBuffering -> PlaybackState.STATE_BUFFERING
            state.isPlaying -> PlaybackState.STATE_PLAYING
            state.currentTrack != null -> PlaybackState.STATE_PAUSED
            else -> PlaybackState.STATE_STOPPED
        }
        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SEEK_TO or
            PlaybackState.ACTION_STOP
        val pb = PlaybackState.Builder()
            .setActions(actions)
            .setState(playbackState, state.positionMs.toLong(), if (state.isPlaying) state.speed else 0f)
            .build()
        session.setPlaybackState(pb)
    }

    private fun releaseMediaSession() {
        val session = mediaSession ?: return
        mediaSession = null
        try {
            session.isActive = false
            session.release()
        } catch (_: Exception) {}
    }

    private fun syncBeamService(context: Context, active: Boolean, isPlaying: Boolean) {
        val track = state.currentTrack
        val sub = if (active && track != null) {
            val sourceTag = if (track.isRemote) "Remote Stream" else "Local"
            val stateTag = if (state.isBuffering) "Buffering" else if (isPlaying) "Playing" else "Paused"
            "$stateTag · $sourceTag"
        } else {
            null
        }
        BeamService.setAudioState(
            context = context,
            active = active && track != null,
            title = track?.title,
            subtitle = sub,
            isPlaying = isPlaying,
        )
    }

    private fun persistCurrentPosition(posMs: Int, durMs: Int) {
        val ctx = appContext ?: return
        val track = state.currentTrack ?: return
        state.activePlaylistId?.let { plId ->
            LibraryStore.recordPlaylistPlayback(
                context = ctx,
                playlistId = plId,
                trackId = track.id,
                title = track.title,
                positionMs = posMs.coerceAtLeast(0),
                durationMs = durMs.coerceAtLeast(0),
            )
        }
        if (durMs <= 0) return
        val prefs = ctx.getSharedPreferences(PREFS_POS, Context.MODE_PRIVATE)
        if (posMs < 5_000 || posMs >= durMs - 5_000) {
            if (prefs.contains(track.id)) {
                prefs.edit().remove(track.id).apply()
            }
            return
        }
        val editor = prefs.edit().putInt(track.id, posMs)
        val keys = prefs.all.keys
        if (keys.size > MAX_SAVED_POS) {
            val dropCount = keys.size - (MAX_SAVED_POS - 30)
            keys.filter { it != track.id }.take(dropCount).forEach { editor.remove(it) }
        }
        editor.apply()
    }

    private fun readSavedPosition(trackId: String): Int {
        val ctx = appContext ?: return 0
        return ctx.getSharedPreferences(PREFS_POS, Context.MODE_PRIVATE).getInt(trackId, 0)
    }

    private fun clearSavedPosition(trackId: String) {
        val ctx = appContext ?: return
        ctx.getSharedPreferences(PREFS_POS, Context.MODE_PRIVATE).edit().remove(trackId).apply()
    }

    private fun notifyListeners() {
        val snapshot = state
        for (l in listeners) {
            l.onAudioStateChanged(snapshot)
        }
    }
}
