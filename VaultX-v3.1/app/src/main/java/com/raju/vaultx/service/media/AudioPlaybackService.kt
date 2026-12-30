package com.raju.vaultx.service.media

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.audiofx.Equalizer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.raju.vaultx.MainActivity
import com.raju.vaultx.R
import com.raju.vaultx.VaultXApp
import com.raju.vaultx.data.fs.FileItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class AudioPlayMode(val label: String) {
    PLAY_ONCE("Play Once"),
    LOOP_ALL("Loop All"),
    LOOP_ONE("Loop One"),
    SHUFFLE("Shuffle")
}

data class EqBandUi(
    val index: Int,
    val centerFreqLabel: String,
    val levelMb: Short
)

data class AudioPlayerState(
    val queue: List<FileItem> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playMode: AudioPlayMode = AudioPlayMode.LOOP_ALL,
    val speed: Float = 1.0f,
    val isVaultSession: Boolean = false,
    val doubleTapSeeks: Boolean = false,
    val tripleTapVolumeUp: Boolean = true,
    val errorText: String? = null,
    val restoredPaused: Boolean = false,
    val eqAvailable: Boolean = false,
    val eqEnabled: Boolean = false,
    val eqMinLevelMb: Short = -1500,
    val eqMaxLevelMb: Short = 1500,
    val eqBands: List<EqBandUi> = emptyList(),
    val eqPresets: List<String> = emptyList(),
    val eqSelectedPreset: Int = -1,
    val sleepRemainingSec: Long = 0L,
    val sleepEndOfTrack: Boolean = false
) {
    val currentItem: FileItem? get() = queue.getOrNull(currentIndex)
    val isActive: Boolean get() = currentItem != null
    val hasSleepTimer: Boolean get() = sleepRemainingSec > 0L || sleepEndOfTrack
}

object AudioPlayerController {
    val state = MutableStateFlow(AudioPlayerState())
    internal var serviceRef: AudioPlaybackService? = null

    @Volatile
    var onAudioStartedCallback: (() -> Unit)? = null

    fun pauseBecauseVideoStarted() {
        serviceRef?.pauseOnly()
        state.update { it.copy(isPlaying = false) }
    }

    fun playQueue(context: Context, items: List<FileItem>, startIndex: Int, startPosMs: Long = 0L) {
        if (items.isEmpty()) return
        onAudioStartedCallback?.invoke()
        val idx = startIndex.coerceIn(0, items.lastIndex)
        val isVault = items.any { it.vaultId != null }
        state.update {
            it.copy(
                queue = items,
                currentIndex = idx,
                isVaultSession = isVault,
                positionMs = startPosMs,
                durationMs = 0L,
                errorText = null,
                restoredPaused = false
            )
        }
        val intent = Intent(context, AudioPlaybackService::class.java).apply {
            action = AudioPlaybackService.ACTION_LOAD_QUEUE
            putExtra(AudioPlaybackService.EXTRA_START_POS, startPosMs)
        }
        runCatching { context.startForegroundService(intent) }
            .onFailure { runCatching { context.startService(intent) } }
    }

    suspend fun restoreLastPlayedIfIdle(context: Context) {
        if (state.value.isActive) return
        val app = context.applicationContext as VaultXApp
        val p = app.prefs.prefsFlow.first()
        if (p.lastAudioPath.isBlank()) return
        val songFile = File(p.lastAudioPath)
        if (!songFile.isFile) return
        val folderDir = File(p.lastAudioFolder).takeIf { it.isDirectory } ?: songFile.parentFile ?: return
        val folderSongs = withContext(Dispatchers.IO) {
            folderDir.listFiles().orEmpty()
                .filter { it.isFile }
                .map { app.fsRepo.fileToFileItem(it) }
                .filter { it.isAudio }
                .sortedBy { it.name.lowercase() }
        }
        if (folderSongs.isEmpty()) return
        val idx = folderSongs.indexOfFirst { it.path == songFile.absolutePath }.coerceAtLeast(0)
        val mode = runCatching { AudioPlayMode.valueOf(p.lastAudioMode) }.getOrDefault(AudioPlayMode.LOOP_ALL)
        state.value = state.value.copy(
            queue = folderSongs,
            currentIndex = idx,
            isPlaying = false,
            positionMs = p.lastAudioPositionMs,
            playMode = mode,
            restoredPaused = true
        )
    }

    fun togglePlayPause(context: Context? = null) {
        val st = state.value
        if ((st.restoredPaused || serviceRef == null) && context != null && st.queue.isNotEmpty()) {
            playQueue(context, st.queue, st.currentIndex, st.positionMs)
            return
        }
        serviceRef?.togglePlayPause()
    }

    fun next(context: Context? = null) {
        val st = state.value
        if (serviceRef == null && context != null && st.queue.isNotEmpty()) {
            playQueue(context, st.queue, (st.currentIndex + 1) % st.queue.size, 0L)
            return
        }
        serviceRef?.skipNext()
    }

    fun previous(context: Context? = null) {
        val st = state.value
        if (serviceRef == null && context != null && st.queue.isNotEmpty()) {
            playQueue(context, st.queue, if (st.currentIndex > 0) st.currentIndex - 1 else st.queue.lastIndex, 0L)
            return
        }
        serviceRef?.skipPrevious()
    }

    fun seekTo(ms: Long) {
        state.update { it.copy(positionMs = ms.coerceAtLeast(0L)) }
        serviceRef?.seekTo(ms)
    }

    fun seekBy(deltaMs: Long) { serviceRef?.seekBy(deltaMs) }
    fun playAtIndex(index: Int) { serviceRef?.playAtIndex(index) }

    fun cyclePlayMode(): AudioPlayMode {
        val next = when (state.value.playMode) {
            AudioPlayMode.PLAY_ONCE -> AudioPlayMode.LOOP_ALL
            AudioPlayMode.LOOP_ALL -> AudioPlayMode.LOOP_ONE
            AudioPlayMode.LOOP_ONE -> AudioPlayMode.SHUFFLE
            AudioPlayMode.SHUFFLE -> AudioPlayMode.PLAY_ONCE
        }
        state.update { it.copy(playMode = next) }
        serviceRef?.applyPlayMode(next)
        return next
    }

    fun setSpeed(speed: Float) { serviceRef?.setSpeed(speed) }
    fun setDoubleTapSeeks(seeks: Boolean) { state.update { it.copy(doubleTapSeeks = seeks) } }
    fun setTripleTapVolumeUp(volUp: Boolean) { state.update { it.copy(tripleTapVolumeUp = volUp) } }

    fun setEqEnabled(enabled: Boolean) { serviceRef?.setEqEnabled(enabled) }
    fun setEqBandLevel(bandIndex: Int, levelMb: Short) { serviceRef?.setEqBandLevel(bandIndex, levelMb) }
    fun applyEqPreset(presetIndex: Int) { serviceRef?.applyEqPreset(presetIndex) }

    fun setSleepTimerMinutes(minutes: Int) { serviceRef?.setSleepTimerMinutes(minutes) }
    fun setSleepEndOfTrack() { serviceRef?.setSleepEndOfTrack() }
    fun cancelSleepTimer() { serviceRef?.cancelSleepTimer() }

    fun stopAndClear(context: Context) {
        serviceRef?.stopPlaybackAndSelf()
        state.value = AudioPlayerState()
        runCatching { context.stopService(Intent(context, AudioPlaybackService::class.java)) }
    }
}

class AudioPlaybackService : Service() {

    private var exoPlayer: ExoPlayer? = null
    private var equalizer: Equalizer? = null
    private var mediaSession: MediaSession? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var tickerJob: Job? = null
    private var sleepJob: Job? = null
    private var artJob: Job? = null
    private var currentArtwork: Bitmap? = null
    private var lastPersistMs: Long = 0L

    private var tapCount = 0
    private val tapCommitRunnable = Runnable {
        val taps = tapCount
        tapCount = 0
        handleMultiTapGesture(taps)
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        AudioPlayerController.serviceRef = this
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        createChannel()

        val crypto = (application as VaultXApp).vaultCrypto
        val dsFactory = VaultDataSource.HybridFactory(this, crypto)
        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dsFactory))
            .build()

        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    AudioPlayerController.onAudioStartedCallback?.invoke()
                    if (player.volume < 0.99f && AudioPlayerController.state.value.sleepRemainingSec !in 1L..10L) {
                        player.volume = 1.0f
                    }
                }
                AudioPlayerController.state.update { it.copy(isPlaying = isPlaying, restoredPaused = false) }
                syncMediaSessionState()
                updateNotification()
                persistLastPlayedNow()
            }

            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                if (audioSessionId > 0) attachEqualizer(audioSessionId)
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO &&
                    AudioPlayerController.state.value.sleepEndOfTrack
                ) {
                    player.pause()
                    AudioPlayerController.state.update { it.copy(sleepEndOfTrack = false, sleepRemainingSec = 0L) }
                    return
                }
                val idx = player.currentMediaItemIndex
                AudioPlayerController.state.update {
                    it.copy(currentIndex = idx, durationMs = player.duration.coerceAtLeast(0L), positionMs = 0L)
                }
                loadCurrentTrackArtwork()
                syncMediaSessionState()
                updateNotification()
                persistLastPlayedNow()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && AudioPlayerController.state.value.sleepEndOfTrack) {
                    AudioPlayerController.state.update { it.copy(sleepEndOfTrack = false, sleepRemainingSec = 0L) }
                }
                AudioPlayerController.state.update { it.copy(durationMs = player.duration.coerceAtLeast(0L)) }
                syncMediaSessionState()
                updateNotification()
            }

            override fun onPlayerError(error: PlaybackException) {
                AudioPlayerController.state.update { it.copy(isPlaying = false, errorText = "Playback error: ${error.errorCodeName}") }
                updateNotification()
            }
        })
        exoPlayer = player
        runCatching {
            if (player.audioSessionId > 0) attachEqualizer(player.audioSessionId)
        }

        val session = MediaSession(this, "VaultXAudioSession").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { togglePlayPause(forcePlay = true) }
                override fun onPause() { togglePlayPause(forcePlay = false) }
                override fun onSkipToNext() {
                    if (AudioPlayerController.state.value.doubleTapSeeks) seekBy(10_000L) else skipNext()
                }
                override fun onSkipToPrevious() {
                    if (AudioPlayerController.state.value.doubleTapSeeks) seekBy(-10_000L) else skipPrevious()
                }
                override fun onFastForward() { seekBy(10_000L) }
                override fun onRewind() { seekBy(-10_000L) }
                override fun onSeekTo(pos: Long) { seekTo(pos) }
                override fun onStop() { stopPlaybackAndSelf() }

                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val ke: KeyEvent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }
                    if (ke == null) return super.onMediaButtonEvent(mediaButtonIntent)
                    if (ke.action != KeyEvent.ACTION_DOWN || ke.repeatCount > 0) return true

                    when (ke.keyCode) {
                        KeyEvent.KEYCODE_HEADSETHOOK,
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                            tapCount++
                            mainHandler.removeCallbacks(tapCommitRunnable)
                            mainHandler.postDelayed(tapCommitRunnable, 420L)
                            return true
                        }
                        KeyEvent.KEYCODE_MEDIA_PLAY -> { togglePlayPause(forcePlay = true); return true }
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> { togglePlayPause(forcePlay = false); return true }
                        KeyEvent.KEYCODE_MEDIA_NEXT -> {
                            if (AudioPlayerController.state.value.doubleTapSeeks) seekBy(10_000L) else skipNext()
                            return true
                        }
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                            if (AudioPlayerController.state.value.doubleTapSeeks) seekBy(-10_000L) else skipPrevious()
                            return true
                        }
                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seekBy(10_000L); return true }
                        KeyEvent.KEYCODE_MEDIA_REWIND -> { seekBy(-10_000L); return true }
                    }
                    return super.onMediaButtonEvent(mediaButtonIntent)
                }
            })
            isActive = true
        }
        mediaSession = session

        tickerJob = scope.launch {
            while (isActive) {
                exoPlayer?.let { p ->
                    if (p.mediaItemCount > 0) {
                        val pos = p.currentPosition.coerceAtLeast(0L)
                        AudioPlayerController.state.update {
                            it.copy(positionMs = pos, durationMs = p.duration.coerceAtLeast(0L), isPlaying = p.isPlaying)
                        }
                        val now = System.currentTimeMillis()
                        if (p.isPlaying && now - lastPersistMs >= 4000L) {
                            lastPersistMs = now
                            persistLastPlayedNow()
                        }
                    }
                }
                delay(300L)
            }
        }
    }

    private fun attachEqualizer(audioSessionId: Int) {
        runCatching {
            equalizer?.release()
            val eq = Equalizer(0, audioSessionId)
            equalizer = eq
            publishEqState(eq)
        }.onFailure {
            AudioPlayerController.state.update { it.copy(eqAvailable = false) }
        }
    }

    private fun publishEqState(eq: Equalizer) {
        val range = eq.bandLevelRange
        val minMb = range.getOrNull(0) ?: -1500
        val maxMb = range.getOrNull(1) ?: 1500
        val bands = (0 until eq.numberOfBands.toInt()).map { idx ->
            val hz = eq.getCenterFreq(idx.toShort()) / 1000
            val label = if (hz >= 1000) "${hz / 1000}kHz" else "${hz}Hz"
            EqBandUi(idx, label, eq.getBandLevel(idx.toShort()))
        }
        val presets = (0 until eq.numberOfPresets.toInt()).map { idx -> eq.getPresetName(idx.toShort()) }
        AudioPlayerController.state.update {
            it.copy(
                eqAvailable = true,
                eqEnabled = eq.enabled,
                eqMinLevelMb = minMb,
                eqMaxLevelMb = maxMb,
                eqBands = bands,
                eqPresets = presets,
                eqSelectedPreset = eq.currentPreset.toInt()
            )
        }
    }

    fun setEqEnabled(enabled: Boolean) {
        runCatching { equalizer?.let { eq -> eq.enabled = enabled; publishEqState(eq) } }
    }

    fun setEqBandLevel(bandIndex: Int, levelMb: Short) {
        runCatching {
            equalizer?.let { eq ->
                eq.setBandLevel(bandIndex.toShort(), levelMb)
                publishEqState(eq)
                AudioPlayerController.state.update { it.copy(eqSelectedPreset = -1) }
            }
        }
    }

    fun applyEqPreset(presetIndex: Int) {
        runCatching {
            equalizer?.let { eq ->
                if (!eq.enabled) eq.enabled = true
                eq.usePreset(presetIndex.toShort())
                publishEqState(eq)
            }
        }
    }

    fun setSleepTimerMinutes(minutes: Int) {
        sleepJob?.cancel()
        exoPlayer?.volume = 1.0f
        if (minutes <= 0) {
            AudioPlayerController.state.update { it.copy(sleepRemainingSec = 0L, sleepEndOfTrack = false) }
            return
        }
        var remaining = minutes * 60L
        AudioPlayerController.state.update { it.copy(sleepRemainingSec = remaining, sleepEndOfTrack = false) }
        sleepJob = scope.launch {
            while (isActive && remaining > 0L) {
                delay(1000L)
                remaining--
                if (remaining in 1L..10L) {
                    exoPlayer?.volume = (remaining / 10f).coerceIn(0.08f, 1.0f)
                }
                AudioPlayerController.state.update { it.copy(sleepRemainingSec = remaining) }
            }
            if (remaining <= 0L) {
                exoPlayer?.pause()
                exoPlayer?.volume = 1.0f
                AudioPlayerController.state.update { it.copy(sleepRemainingSec = 0L, sleepEndOfTrack = false) }
                updateNotification()
            }
        }
    }

    fun setSleepEndOfTrack() {
        sleepJob?.cancel()
        exoPlayer?.volume = 1.0f
        AudioPlayerController.state.update { it.copy(sleepRemainingSec = 0L, sleepEndOfTrack = true) }
    }

    fun cancelSleepTimer() {
        sleepJob?.cancel()
        exoPlayer?.volume = 1.0f
        AudioPlayerController.state.update { it.copy(sleepRemainingSec = 0L, sleepEndOfTrack = false) }
    }

    private fun persistLastPlayedNow() {
        val st = AudioPlayerController.state.value
        val cur = st.currentItem ?: return
        if (cur.vaultId != null) return
        val folder = File(cur.path).parentFile?.absolutePath ?: ""
        scope.launch(Dispatchers.IO) {
            runCatching {
                (application as VaultXApp).prefs.saveLastPlayedAudio(cur.path, folder, st.positionMs, st.playMode.name)
            }
        }
    }

    private fun handleMultiTapGesture(taps: Int) {
        val st = AudioPlayerController.state.value
        when (taps) {
            1 -> togglePlayPause()
            2 -> if (st.doubleTapSeeks) seekBy(10_000L) else skipNext()
            3 -> {
                val dir = if (st.tripleTapVolumeUp) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                audioManager?.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
            }
            else -> audioManager?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promoteForeground()
        when (intent?.action) {
            ACTION_LOAD_QUEUE -> loadQueueAndPlay(intent.getLongExtra(EXTRA_START_POS, 0L))
            ACTION_PLAY_PAUSE -> togglePlayPause()
            ACTION_NEXT -> skipNext()
            ACTION_PREV -> skipPrevious()
            ACTION_STOP -> { stopPlaybackAndSelf(); return START_NOT_STICKY }
        }
        return START_STICKY
    }

    private fun promoteForeground() {
        val notif = buildNotification()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else startForeground(NOTIF_ID, notif)
        }
    }

    private fun requestAudioFocus() {
        runCatching {
            val am = audioManager ?: return
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setOnAudioFocusChangeListener { change ->
                    when (change) {
                        AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> exoPlayer?.pause()
                        AudioManager.AUDIOFOCUS_GAIN -> exoPlayer?.volume = 1.0f
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> exoPlayer?.volume = 0.25f
                    }
                }
                .build()
            focusRequest = req
            am.requestAudioFocus(req)
        }
    }

    private fun loadQueueAndPlay(startPosMs: Long) {
        val p = exoPlayer ?: return
        val st = AudioPlayerController.state.value
        if (st.queue.isEmpty()) return

        AudioPlayerController.onAudioStartedCallback?.invoke()
        requestAudioFocus()
        val items = st.queue.map { item ->
            val uri = if (item.vaultBlobPath != null) VaultDataSource.buildVaultUri(item.vaultBlobPath, item.isVaultEncrypted)
            else Uri.fromFile(File(item.path))
            MediaItem.fromUri(uri)
        }
        applyPlayMode(st.playMode)
        p.volume = 1.0f
        p.playbackParameters = PlaybackParameters(st.speed)
        p.setMediaItems(items, st.currentIndex.coerceIn(0, items.lastIndex), startPosMs.coerceAtLeast(0L))
        p.prepare()
        p.play()
        loadCurrentTrackArtwork()
        syncMediaSessionState()
        updateNotification()
        persistLastPlayedNow()
    }

    fun pauseOnly() {
        exoPlayer?.pause()
        syncMediaSessionState()
        updateNotification()
    }

    fun applyPlayMode(mode: AudioPlayMode) {
        val p = exoPlayer ?: return
        when (mode) {
            AudioPlayMode.PLAY_ONCE -> { p.shuffleModeEnabled = false; p.repeatMode = Player.REPEAT_MODE_OFF }
            AudioPlayMode.LOOP_ALL -> { p.shuffleModeEnabled = false; p.repeatMode = Player.REPEAT_MODE_ALL }
            AudioPlayMode.LOOP_ONE -> { p.shuffleModeEnabled = false; p.repeatMode = Player.REPEAT_MODE_ONE }
            AudioPlayMode.SHUFFLE -> { p.shuffleModeEnabled = true; p.repeatMode = Player.REPEAT_MODE_ALL }
        }
        persistLastPlayedNow()
    }

    fun togglePlayPause(forcePlay: Boolean? = null) {
        val p = exoPlayer ?: return
        val shouldPlay = forcePlay ?: !p.isPlaying
        if (shouldPlay) {
            AudioPlayerController.onAudioStartedCallback?.invoke()
            requestAudioFocus()
            p.volume = 1.0f
            if (p.playbackState == Player.STATE_ENDED) p.seekTo(0L)
            p.play()
        } else p.pause()
    }

    fun skipNext() {
        val p = exoPlayer ?: return
        if (p.hasNextMediaItem()) p.seekToNextMediaItem()
        else if (p.mediaItemCount > 0) p.seekTo(0, 0L)
    }

    fun skipPrevious() {
        val p = exoPlayer ?: return
        if (p.currentPosition > 3_500L) p.seekTo(0L)
        else if (p.hasPreviousMediaItem()) p.seekToPreviousMediaItem()
        else p.seekTo(0L)
    }

    fun playAtIndex(index: Int) {
        val p = exoPlayer ?: return
        if (index in 0 until p.mediaItemCount) {
            AudioPlayerController.onAudioStartedCallback?.invoke()
            requestAudioFocus()
            p.volume = 1.0f
            p.seekTo(index, 0L)
            p.play()
        }
    }

    fun seekTo(ms: Long) { exoPlayer?.seekTo(ms.coerceAtLeast(0L)) }

    fun seekBy(deltaMs: Long) {
        val p = exoPlayer ?: return
        val dur = p.duration.coerceAtLeast(0L)
        p.seekTo((p.currentPosition + deltaMs).coerceIn(0L, if (dur > 0L) dur else Long.MAX_VALUE))
    }

    fun setSpeed(speed: Float) {
        exoPlayer?.playbackParameters = PlaybackParameters(speed)
        AudioPlayerController.state.update { it.copy(speed = speed) }
    }

    fun stopPlaybackAndSelf() {
        persistLastPlayedNow()
        sleepJob?.cancel()
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
        focusRequest?.let { runCatching { audioManager?.abandonAudioFocusRequest(it) } }
        AudioPlayerController.state.value = AudioPlayerState()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun loadCurrentTrackArtwork() {
        val item = AudioPlayerController.state.value.currentItem ?: return
        artJob?.cancel()
        artJob = scope.launch {
            val crypto = (application as VaultXApp).vaultCrypto
            val bmp = withContext(Dispatchers.IO) {
                extractAudioArtBitmap(item.path, item.vaultBlobPath, item.isVaultEncrypted, crypto, 320)
            }
            currentArtwork = bmp
            syncMediaSessionMetadata(item, bmp)
            updateNotification()
        }
    }

    private fun syncMediaSessionMetadata(item: FileItem, art: Bitmap?) {
        val dur = exoPlayer?.duration?.coerceAtLeast(0L) ?: 0L
        val builder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, item.name.substringBeforeLast('.'))
            .putString(MediaMetadata.METADATA_KEY_ARTIST, if (item.vaultId != null) "VaultX Private Audio" else File(item.path).parentFile?.name ?: "VaultX")
            .putLong(MediaMetadata.METADATA_KEY_DURATION, dur)
        if (art != null) builder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
        mediaSession?.setMetadata(builder.build())
    }

    private fun syncMediaSessionState() {
        val p = exoPlayer ?: return
        val pbState = if (p.isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND or PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_STOP
        mediaSession?.setPlaybackState(
            PlaybackState.Builder().setActions(actions).setState(pbState, p.currentPosition.coerceAtLeast(0L), p.playbackParameters.speed).build()
        )
    }

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "VaultX Audio Player", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Background audio playback & headphone controls"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val st = AudioPlayerController.state.value
        val title = st.currentItem?.name?.substringBeforeLast('.') ?: "VaultX Audio"
        val subtitle = if (st.isVaultSession) "Private Vault Audio" else (st.currentItem?.let { File(it.path).parentFile?.name } ?: "Background Audio")

        val openPi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val prevPi = PendingIntent.getService(this, 1, Intent(this, AudioPlaybackService::class.java).apply { action = ACTION_PREV }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val togglePi = PendingIntent.getService(this, 2, Intent(this, AudioPlaybackService::class.java).apply { action = ACTION_PLAY_PAUSE }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val nextPi = PendingIntent.getService(this, 3, Intent(this, AudioPlaybackService::class.java).apply { action = ACTION_NEXT }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stopPi = PendingIntent.getService(this, 4, Intent(this, AudioPlaybackService::class.java).apply { action = ACTION_STOP }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val playPauseIcon = if (st.isPlaying) R.drawable.ic_notif_pause else R.drawable.ic_notif_play
        val style = Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2)
        mediaSession?.sessionToken?.let { style.setMediaSession(it) }

        val b = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_media)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(st.isPlaying)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .setStyle(style)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_notif_prev), "Prev", prevPi).build())
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, playPauseIcon), if (st.isPlaying) "Pause" else "Play", togglePi).build())
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_notif_next), "Next", nextPi).build())
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_notif_close), "Close", stopPi).build())

        currentArtwork?.let { b.setLargeIcon(it) }
        return b.build()
    }

    private fun updateNotification() {
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification()) }
    }

    override fun onDestroy() {
        persistLastPlayedNow()
        mainHandler.removeCallbacks(tapCommitRunnable)
        tickerJob?.cancel()
        sleepJob?.cancel()
        artJob?.cancel()
        runCatching { equalizer?.release() }
        equalizer = null
        focusRequest?.let { runCatching { audioManager?.abandonAudioFocusRequest(it) } }
        mediaSession?.isActive = false
        mediaSession?.release()
        mediaSession = null
        exoPlayer?.release()
        exoPlayer = null
        if (AudioPlayerController.serviceRef === this) AudioPlayerController.serviceRef = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_LOAD_QUEUE = "com.raju.vaultx.audio.LOAD"
        const val ACTION_PLAY_PAUSE = "com.raju.vaultx.audio.PLAY_PAUSE"
        const val ACTION_NEXT = "com.raju.vaultx.audio.NEXT"
        const val ACTION_PREV = "com.raju.vaultx.audio.PREV"
        const val ACTION_STOP = "com.raju.vaultx.audio.STOP"
        const val EXTRA_START_POS = "start_pos_ms"
        private const val CHANNEL_ID = "vx_audio_player"
        private const val NOTIF_ID = 7003
    }
}
