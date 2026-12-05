package com.audiobox.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat as MediaNotifCompat
import java.util.concurrent.Executors
import kotlin.random.Random

class AudioPlaybackService : Service() {

    companion object {
        const val ACTION_PLAY_PAUSE = "com.audiobox.app.PLAY_PAUSE"
        const val ACTION_NEXT = "com.audiobox.app.NEXT"
        const val ACTION_PREV = "com.audiobox.app.PREV"
        const val ACTION_STOP = "com.audiobox.app.STOP"
        const val ACTION_UI_SYNC = "com.audiobox.app.UI_SYNC"

        private const val CHANNEL_ID = "audiobox_playback_channel"
        private const val NOTIF_ID = 2001
    }

    inner class LocalBinder : Binder() {
        fun getService(): AudioPlaybackService = this@AudioPlaybackService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor()

    private lateinit var audioManager: AudioManager
    private lateinit var mediaSession: MediaSessionCompat
    private lateinit var dsp: AudioBoxDsp
    private lateinit var fmRadio: FmRadio
    private val musicAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()
    private var focusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var mediaPlayer: MediaPlayer? = null
    private var webServer: AudioWebServer? = null

    private var allTracks: List<AudioTrack> = emptyList()
    private var queue: List<AudioTrack> = emptyList()
    private var selectedFolder: String = "Tất cả"
    private var currentIndex: Int = -1
    private var isPrepared: Boolean = false
    private var musicStartRequest = 0
    private var playbackSpeed: Float = 1.0f
    private var sleepEndTimeMs: Long = 0L

    @Volatile
    private var currentDetail: TrackDetail? = null

    private val sleepCheckRunnable = object : Runnable {
        override fun run() {
            if (sleepEndTimeMs > 0L) {
                if (System.currentTimeMillis() >= sleepEndTimeMs) {
                    sleepEndTimeMs = 0L
                    pausePlayback()
                    Toast.makeText(this@AudioPlaybackService, "Đã hết giờ hẹn tắt nhạc", Toast.LENGTH_SHORT).show()
                    emitUiSync()
                } else {
                    mainHandler.postDelayed(this, 1000L)
                }
            }
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                pausePlayback()
                fmRadio.stop()
            }
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            mainHandler.postDelayed({ refreshDsp() }, 250L)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            mainHandler.postDelayed({ refreshDsp() }, 250L)
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (hasAudioFocus) {
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pauseMusic()
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> runCatching { mediaPlayer?.setVolume(0.25f, 0.25f) }
                AudioManager.AUDIOFOCUS_GAIN -> runCatching { mediaPlayer?.setVolume(1.0f, 1.0f) }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        dsp = AudioBoxDsp(this)
        fmRadio = FmRadio(this, ::emitUiSync)
        selectedFolder = AudioPrefs.getLastFolder(this)
        createChannel()
        initMediaSession()
        initPlayer()

        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
        ContextCompat.registerReceiver(
            this,
            noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_EXPORTED
        )

        reloadLibrary(restoreLast = true)
    }

    private fun initMediaSession() {
        mediaSession = MediaSessionCompat(this, "AudioBoxSession").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() { resumePlayback() }
                override fun onPause() { pausePlayback() }
                override fun onSkipToNext() { playNext() }
                override fun onSkipToPrevious() { playPrev() }
                override fun onSeekTo(pos: Long) { seekTo(pos.toInt()) }
                override fun onStop() { pausePlayback() }
            })
            isActive = true
        }
    }

    private fun initPlayer() {
        focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(musicAttributes)
            .setOnAudioFocusChangeListener(focusListener, mainHandler)
            .build()

        val mp = MediaPlayer().apply {
            setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
            setOnCompletionListener { onTrackCompleted() }
            setOnErrorListener { _, _, _ ->
                isPrepared = false
                pauseMusic()
                true
            }
        }
        mediaPlayer = mp
        applyPlaybackDsp()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY_PAUSE -> togglePlayPause()
            ACTION_NEXT -> playNext()
            ACTION_PREV -> playPrev()
            ACTION_STOP -> {
                pausePlayback()
                fmRadio.stop {
                    stopWebServer()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    fun reloadLibrary(restoreLast: Boolean = false) {
        bgExecutor.execute {
            val scanned = AudioLibrary.scanAllTracks()
            mainHandler.post {
                val prevPath = getCurrentTrack()?.path ?: if (restoreLast) AudioPrefs.getLastPath(this) else null
                allTracks = scanned
                applyFolderFilter(selectedFolder, preservePath = prevPath)
                if (restoreLast && currentIndex >= 0 && !isPrepared) {
                    prepareTrackOnly(currentIndex, AudioPrefs.getLastPos(this))
                }
                emitUiSync()
            }
        }
    }

    fun getFolders(): List<String> {
        val set = LinkedHashSet<String>()
        set.add("Tất cả")
        allTracks.forEach { set.add(it.folder) }
        return set.toList()
    }

    fun getSelectedFolder(): String = selectedFolder

    fun selectFolder(folder: String) {
        selectedFolder = folder
        AudioPrefs.setLastFolder(this, folder)
        val prevPath = getCurrentTrack()?.path
        applyFolderFilter(folder, preservePath = prevPath)
        emitUiSync()
    }

    private fun applyFolderFilter(folder: String, preservePath: String?) {
        val filtered = if (folder == "Tất cả") allTracks else allTracks.filter { it.folder == folder }
        queue = if (filtered.isNotEmpty() || folder == "Tất cả") {
            filtered
        } else {
            selectedFolder = "Tất cả"
            allTracks
        }
        currentIndex = if (preservePath != null) {
            queue.indexOfFirst { it.path == preservePath }
        } else {
            -1
        }
        if (currentIndex < 0 && queue.isNotEmpty()) {
            currentIndex = 0
        }
    }

    fun getCurrentQueue(): List<AudioTrack> = queue
    fun getCurrentIndex(): Int = currentIndex
    fun getCurrentTrack(): AudioTrack? = queue.getOrNull(currentIndex)
    fun getCurrentTitle(): String = currentDetail?.title ?: getCurrentTrack()?.title ?: "Chưa có bài nhạc"
    fun getCurrentArtist(): String = currentDetail?.artist ?: getCurrentTrack()?.artist ?: "Chép nhạc vào /AudioBox hoặc gửi qua Wi-Fi"
    fun getCurrentArtwork(): Bitmap? = currentDetail?.artwork
    fun getDspStatus(): String = dsp.statusText
    fun getDspEngine(): AudioBoxDsp = dsp
    fun getPlaybackSpeed(): Float = playbackSpeed

    fun getSleepRemainingMinutes(): Int {
        if (sleepEndTimeMs <= 0L) return 0
        val rem = sleepEndTimeMs - System.currentTimeMillis()
        return if (rem <= 0L) 0 else ((rem + 59_999L) / 60_000L).toInt()
    }

    fun setSleepTimerMinutes(minutes: Int) {
        mainHandler.removeCallbacks(sleepCheckRunnable)
        if (minutes <= 0) {
            sleepEndTimeMs = 0L
        } else {
            sleepEndTimeMs = System.currentTimeMillis() + minutes * 60_000L
            mainHandler.postDelayed(sleepCheckRunnable, 1000L)
        }
        emitUiSync()
    }

    fun isPlaying(): Boolean = runCatching { mediaPlayer?.isPlaying == true }.getOrDefault(false)
    fun getPositionMs(): Int = if (isPrepared) runCatching { mediaPlayer?.currentPosition ?: 0 }.getOrDefault(0) else 0
    fun getDurationMs(): Int = if (isPrepared) runCatching { mediaPlayer?.duration ?: 0 }.getOrDefault(0) else 0

    fun getVolume(): Int = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
    fun getMaxVolume(): Int = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    fun setVolume(v: Int) {
        val clamped = v.coerceIn(0, getMaxVolume())
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, clamped, 0)
        emitUiSync()
    }

    fun playAtIndex(index: Int) {
        mainHandler.post {
            if (index !in queue.indices) return@post
            currentIndex = index
            startTrack(queue[index], startMs = 0, autoPlay = true)
        }
    }

    private fun prepareTrackOnly(index: Int, seekMs: Int) {
        if (index !in queue.indices) return
        startTrack(queue[index], startMs = seekMs, autoPlay = false)
    }

    private fun startTrack(track: AudioTrack, startMs: Int, autoPlay: Boolean) {
        val mp = mediaPlayer ?: return
        musicStartRequest++
        dsp.release()
        isPrepared = false
        currentDetail = null
        AudioPrefs.setLastPath(this, track.path)

        val ok = runCatching {
            mp.reset()
            mp.setDataSource(track.path)
            mp.setAudioAttributes(musicAttributes)
            mp.prepare()
            isPrepared = true
            if (startMs > 0 && startMs < mp.duration) {
                mp.seekTo(startMs)
            }
            true
        }.getOrDefault(false)

        if (!ok) {
            isPrepared = false
            pauseMusic()
            Toast.makeText(this, "Không phát được: ${track.title}", Toast.LENGTH_SHORT).show()
            return
        }

        if (autoPlay) {
            requestFocusAndStart(mp)
        } else {
            pauseMusic()
        }

        bgExecutor.execute {
            val detail = AudioLibrary.extractDetail(track)
            mainHandler.post {
                if (getCurrentTrack()?.path == track.path) {
                    currentDetail = detail
                    updateMediaSessionAndNotification()
                    emitUiSync()
                }
            }
        }
        emitUiSync()
    }

    private fun requestFocusAndStart(mp: MediaPlayer) {
        val request = ++musicStartRequest
        fmRadio.stop {
            if (request == musicStartRequest) startMusic(mp)
        }
    }

    private fun startMusic(mp: MediaPlayer) {
        if (mp !== mediaPlayer || !isPrepared || isPlaying()) return
        if (!hasAudioFocus) {
            val granted = focusRequest?.let { audioManager.requestAudioFocus(it) } == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (!granted) {
                Toast.makeText(this, "Âm thanh đang được ứng dụng khác sử dụng.", Toast.LENGTH_SHORT).show()
                emitUiSync()
                return
            }
            hasAudioFocus = true
        }
        runCatching { mp.setVolume(1.0f, 1.0f) }
        if (runCatching { mp.start() }.isFailure) {
            isPrepared = false
            pauseMusic()
            Toast.makeText(this, "Không thể bắt đầu phát nhạc.", Toast.LENGTH_SHORT).show()
            return
        }
        if (playbackSpeed != 1.0f) {
            runCatching { mp.playbackParams = mp.playbackParams.setSpeed(playbackSpeed) }
        }
        applyPlaybackDsp()
        startForegroundSafe(buildNotification())
        updateMediaSessionAndNotification()
        emitUiSync()
    }

    fun togglePlayPause() {
        mainHandler.post {
            if (isPlaying()) {
                pausePlayback()
            } else {
                resumePlayback()
            }
        }
    }

    fun resumePlayback() {
        mainHandler.post {
            if (queue.isEmpty()) return@post
            if (!isPrepared) {
                val idx = if (currentIndex in queue.indices) currentIndex else 0
                playAtIndex(idx)
                return@post
            }
            mediaPlayer?.let { requestFocusAndStart(it) }
        }
    }

    fun pausePlayback() {
        mainHandler.post { pauseMusic() }
    }

    private fun pauseMusic() {
        musicStartRequest++
        val mp = mediaPlayer
        if (mp != null && isPrepared && runCatching { mp.isPlaying }.getOrDefault(false)) {
            AudioPrefs.setLastPos(this, runCatching { mp.currentPosition }.getOrDefault(0))
            if (runCatching { mp.pause() }.isFailure) {
                isPrepared = false
                runCatching { mp.reset() }
            }
        }
        dsp.applyFromPrefs(null)
        releaseAudioFocus()
        updateMediaSessionAndNotification()
        emitUiSync()
    }

    private fun releaseAudioFocus() {
        if (!hasAudioFocus) return
        hasAudioFocus = false
        focusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
    }

    internal fun getFmState(): FmRadio.State = fmRadio.state

    internal fun getLastFmFrequency(): Int = fmRadio.lastFrequency

    internal fun tuneFm(khz: Int) {
        fmRadio.tune(khz, ::prepareFm)
    }

    internal fun scanFm() {
        fmRadio.scan(::prepareFm)
    }

    internal fun getFmFavorites(): List<FmRadio.Favorite> = fmRadio.favorites

    internal fun saveFmFavorite(khz: Int, name: String) {
        fmRadio.saveFavorite(khz, name)
    }

    internal fun removeFmFavorite(khz: Int) {
        fmRadio.removeFavorite(khz)
    }

    private fun prepareFm() {
        pauseMusic()
    }

    internal fun stopFm() {
        fmRadio.stop()
    }

    fun playNext() {
        mainHandler.post {
            if (queue.isEmpty()) return@post
            val nextIdx = if (AudioPrefs.isShuffle(this) && queue.size > 1) {
                var r = Random.nextInt(queue.size)
                if (r == currentIndex) r = (r + 1) % queue.size
                r
            } else {
                (currentIndex + 1) % queue.size
            }
            playAtIndex(nextIdx)
        }
    }

    fun playPrev() {
        mainHandler.post {
            if (queue.isEmpty()) return@post
            if (getPositionMs() > 3500) {
                seekTo(0)
                return@post
            }
            val prevIdx = if (currentIndex <= 0) queue.lastIndex else currentIndex - 1
            playAtIndex(prevIdx)
        }
    }

    private fun onTrackCompleted() {
        if (queue.isEmpty()) {
            pauseMusic()
            return
        }
        when (AudioPrefs.getRepeatMode(this)) {
            AudioPrefs.REPEAT_ONE -> playAtIndex(currentIndex)
            AudioPrefs.REPEAT_OFF -> {
                if (currentIndex < queue.lastIndex) {
                    playNext()
                } else {
                    pausePlayback()
                    seekTo(0)
                }
            }
            else -> playNext()
        }
    }

    fun seekTo(ms: Int) {
        mainHandler.post {
            if (!isPrepared) return@post
            val dur = getDurationMs()
            val clamped = ms.coerceIn(0, dur)
            runCatching { mediaPlayer?.seekTo(clamped) }
            AudioPrefs.setLastPos(this, clamped)
            updateMediaSessionAndNotification()
            emitUiSync()
        }
    }

    fun cyclePlaybackSpeed(): Float {
        val speeds = floatArrayOf(1.0f, 1.15f, 1.25f, 1.5f, 0.85f)
        val idx = speeds.indexOfFirst { kotlin.math.abs(it - playbackSpeed) < 0.02f }
        playbackSpeed = speeds[(idx + 1) % speeds.size]
        if (isPrepared && isPlaying()) {
            runCatching {
                mediaPlayer?.let { it.playbackParams = it.playbackParams.setSpeed(playbackSpeed) }
            }
        }
        emitUiSync()
        return playbackSpeed
    }

    fun toggleDsp() {
        val next = !AudioPrefs.isDspEnabled(this)
        AudioPrefs.setDspEnabled(this, next)
        refreshDsp()
    }

    fun setPreset(idx: Int) {
        AudioPrefs.setPreset(this, idx)
        refreshDsp()
    }

    fun refreshDsp() {
        mainHandler.post {
            applyPlaybackDsp()
            emitUiSync()
        }
    }

    private fun applyPlaybackDsp() {
        val sessionId = if (hasAudioFocus && isPrepared && isPlaying()) mediaPlayer?.audioSessionId else null
        dsp.applyFromPrefs(sessionId)
    }

    fun isWebServerRunning(): Boolean = webServer?.isRunning() == true
    fun getWebServerUrl(): String? = webServer?.takeIf { it.isRunning() }?.getUrl()

    fun toggleWebServer(): String? {
        val cur = webServer
        if (cur != null && cur.isRunning()) {
            stopWebServer()
            emitUiSync()
            return null
        }
        val srv = AudioWebServer(this)
        val url = srv.start()
        if (url != null) {
            webServer = srv
            startForegroundSafe(buildNotification())
        }
        emitUiSync()
        return url
    }

    private fun stopWebServer() {
        webServer?.stop()
        webServer = null
    }

    fun onWifiFileUploaded(fileName: String) {
        mainHandler.post {
            Toast.makeText(this, "Đã nhận: $fileName", Toast.LENGTH_SHORT).show()
            reloadLibrary(restoreLast = false)
        }
    }

    private fun startForegroundSafe(notif: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateMediaSessionAndNotification() {
        val playing = isPlaying()
        val state = PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or
                    PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                    PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackStateCompat.ACTION_SEEK_TO
            )
            .setState(
                if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                getPositionMs().toLong(),
                if (playing) playbackSpeed else 0f
            )
            .build()
        mediaSession.setPlaybackState(state)

        val meta = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, getCurrentTitle())
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, getCurrentArtist())
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, getDurationMs().toLong())
            .apply {
                getCurrentArtwork()?.let { putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, it) }
            }
            .build()
        mediaSession.setMetadata(meta)

        if (playing || isWebServerRunning()) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification())
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        fun svcPi(code: Int, action: String) = PendingIntent.getService(
            this, code,
            Intent(this, AudioPlaybackService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val playing = isPlaying()
        val sub = if (isWebServerRunning()) {
            "${getCurrentArtist()} • Wi-Fi: ${getWebServerUrl()}"
        } else {
            getCurrentArtist()
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_audiobox_notif)
            .setContentTitle(getCurrentTitle())
            .setContentText(sub)
            .setLargeIcon(getCurrentArtwork())
            .setContentIntent(openIntent)
            .setOngoing(playing || isWebServerRunning())
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.ic_media_previous, "Trước", svcPi(1, ACTION_PREV))
            .addAction(
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (playing) "Tạm dừng" else "Phát",
                svcPi(2, ACTION_PLAY_PAUSE)
            )
            .addAction(android.R.drawable.ic_media_next, "Sau", svcPi(3, ACTION_NEXT))
            .setStyle(
                MediaNotifCompat.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Trình phát nhạc AudioBox",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Điều khiển phát nhạc và trạm Wi-Fi AudioBox"
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun emitUiSync() {
        sendBroadcast(Intent(ACTION_UI_SYNC).setPackage(packageName))
    }

    override fun onDestroy() {
        fmRadio.release()
        mainHandler.removeCallbacksAndMessages(null)
        stopWebServer()
        runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
        runCatching { unregisterReceiver(noisyReceiver) }
        dsp.release()
        releaseAudioFocus()
        runCatching {
            if (isPrepared) AudioPrefs.setLastPos(this, mediaPlayer?.currentPosition ?: 0)
            mediaPlayer?.release()
        }
        mediaPlayer = null
        mediaSession.release()
        bgExecutor.shutdownNow()
        super.onDestroy()
    }
}
// END AudioPlaybackService
