package org.mandir.tvreceiver

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.ui.PlayerView

/**
 * Full-screen, no-menu player for the program feed.
 *
 * - NDI (default): plays the NDI source "ATEM Program" sent by Playback Player.
 * - RTSP (backup): plays the configured stream (rtsp://<program-pc>:8554/program).
 * - Reconnects forever if the stream drops or the program PC restarts.
 * - Restarts the stream if it freezes or falls more than a few seconds behind live.
 * - OK / Menu on the remote opens settings. Back must be pressed twice to exit.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var playerView: PlayerView
    private lateinit var statusPanel: View
    private lateinit var statusText: TextView
    private lateinit var statsText: TextView
    private lateinit var ndiSurface: SurfaceView
    private var ndiActive = false
    private var ndiStarted = false
    private var lastRxBytes = -1L
    private var lastRxAt = 0L
    private var rxMbps = 0.0
    private var statsVisible = false
    private val handler = Handler(Looper.getMainLooper())

    private var player: ExoPlayer? = null
    private var retryDelayMs = RETRY_MIN_MS
    private var lastBackPressAt = 0L
    private var openedSettingsForMissingUrl = false

    // RTSP -> HLS fallback. Some TVs / streams fail over RTSP; MediaMTX serves the
    // same feed as HLS too (a little more delay, but very robust).
    private var useHlsFallback = false
    private var failuresInCurrentMode = 0
    private var reachedReady = false
    private var currentUrl = ""
    private var rtspProxy: RtspSdpFixProxy? = null
    private var audioUnderruns = 0
    private var droppedFrames = 0

    // Freeze / delay detection.
    private var lastPositionMs = -1L
    private var lastProgressAt = 0L
    private var playStartWallMs = -1L
    private var playStartPositionMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_player)
        playerView = findViewById(R.id.player_view)
        statusPanel = findViewById(R.id.status_panel)
        statusText = findViewById(R.id.status_text)
        statsText = findViewById(R.id.stats_text)
        ndiSurface = findViewById(R.id.ndi_surface)
        ndiSurface.holder.addCallback(ndiSurfaceCallback)
        applyUrlFromIntent(intent)
        val version = currentVersionCode()
        if (prefs.lastVersionCode != version) {
            prefs.lastVersionCode = version
            prefs.preferHls = false // give RTSP a fresh try after every app update
        }
    }

    @Suppress("DEPRECATION")
    private fun currentVersionCode(): Int = try {
        packageManager.getPackageInfo(packageName, 0).versionCode
    } catch (e: Exception) {
        0
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (applyUrlFromIntent(intent) && player != null) {
            resetMode()
            startPlayback()
        }
    }

    override fun onStart() {
        super.onStart()
        hideSystemUi()
        KeepAliveService.sync(this)
        if (prefs.useNdi) {
            startNdi()
            return
        }
        if (prefs.streamUrl.isBlank()) {
            showStatus(getString(R.string.status_no_url))
            if (!openedSettingsForMissingUrl) {
                openedSettingsForMissingUrl = true
                openSettings()
            }
            return
        }
        resetMode()
        startPlayback()
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacksAndMessages(null)
        releasePlayer()
        stopNdi()
    }

    // ---------------------------------------------------------------- NDI

    private fun startNdi() {
        handler.removeCallbacksAndMessages(null)
        releasePlayer()
        playerView.visibility = View.GONE
        ndiActive = true
        if (!NdiReceiver.init(this)) {
            showStatus(getString(R.string.ndi_unavailable))
            return
        }
        showStatus(getString(R.string.status_ndi_looking, prefs.ndiSource))
        ndiSurface.visibility = View.VISIBLE
        if (ndiSurface.holder.surface?.isValid == true) beginNdi(ndiSurface.holder)
        lastRxBytes = -1L
        handler.post(ndiMonitor)
    }

    private fun beginNdi(holder: SurfaceHolder) {
        if (ndiStarted || !ndiActive) return
        NdiReceiver.start(holder.surface, prefs.ndiSource, ndiExtraIps())
        ndiStarted = true
        Log.i(TAG, "NDI receiving '${prefs.ndiSource}' (NDI ${NdiReceiver.version()})")
    }

    private fun stopNdi() {
        ndiActive = false
        if (ndiStarted) NdiReceiver.stop()
        ndiStarted = false
    }

    /** The program PC's IP, if one is set, so NDI can find it across subnets/VLANs. */
    private fun ndiExtraIps(): String {
        val url = prefs.streamUrl
        if (url.isBlank()) return ""
        return try {
            Uri.parse(url).host ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    private val ndiSurfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) = beginNdi(holder)
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
        override fun surfaceDestroyed(holder: SurfaceHolder) {
            if (ndiStarted) NdiReceiver.stop()
            ndiStarted = false
        }
    }

    private val ndiMonitor = object : Runnable {
        override fun run() {
            if (!ndiActive) return
            val st = NdiReceiver.stats()
            val lastFrame = st["lastframe_ms"]?.toLongOrNull() ?: -1L
            if (lastFrame in 0..NDI_STALE_MS) {
                hideStatus()
                prefs.lastMode = "NDI"
            } else {
                showStatus(getString(R.string.status_ndi_waiting, prefs.ndiSource, st["sources"] ?: "0"))
            }
            measureNetwork()
            if (statsVisible) updateNdiStats(st)
            handler.postDelayed(this, NDI_MONITOR_MS)
        }
    }

    private fun measureNetwork() {
        val bytes = TrafficStats.getUidRxBytes(Process.myUid())
        val now = SystemClock.elapsedRealtime()
        if (bytes >= 0 && lastRxBytes >= 0 && now > lastRxAt) {
            rxMbps = (bytes - lastRxBytes) * 8.0 / 1000.0 / (now - lastRxAt)
        }
        lastRxBytes = bytes
        lastRxAt = now
    }

    private fun updateNdiStats(st: Map<String, String> = NdiReceiver.stats()) {
        val size = "${st["width"] ?: "-"}x${st["height"] ?: "-"}"
        statsText.text = "NDI  $size  source: ${st["srcfps"] ?: "-"} fps\n" +
            "showing: ${st["fps"] ?: "-"} fps   dropped: ${st["dropped"] ?: "-"}\n" +
            "network: ${"%.0f".format(rxMbps)} Mbit/s   sound: ${st["audio"] ?: "-"}\n" +
            "source: ${st["source"]?.ifEmpty { "-" } ?: "-"}"
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    /** `adb shell am start -n org.mandir.tvreceiver/.PlayerActivity -e url rtsp://...` sets the address. */
    private fun applyUrlFromIntent(intent: Intent?): Boolean {
        val raw = intent?.getStringExtra(EXTRA_URL) ?: return false
        intent.removeExtra(EXTRA_URL)
        val url = StreamUrl.normalize(raw)
        if (url.isEmpty()) return false
        prefs.streamUrl = url
        Log.i(TAG, "Stream address set from intent: $url")
        return true
    }

    private fun startPlayback() {
        handler.removeCallbacksAndMessages(null)
        releasePlayer()
        stopNdi()
        ndiSurface.visibility = View.GONE
        playerView.visibility = View.VISIBLE

        val configured = prefs.streamUrl
        val url = if (useHlsFallback) StreamUrl.hlsFallbackFor(configured) ?: configured else configured
        currentUrl = url
        reachedReady = false
        if (url.isBlank()) {
            showStatus(getString(R.string.status_no_url))
            return
        }
        showStatus(getString(R.string.status_connecting, url))

        // Small buffers: this is a live feed on a local network, so we want to
        // stay close to live rather than protect against internet-style jitter.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(MIN_BUFFER_MS, MAX_BUFFER_MS, START_BUFFER_MS, REBUFFER_MS)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val newPlayer = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .build()
        newPlayer.addListener(listener)
        audioUnderruns = 0
        droppedFrames = 0
        newPlayer.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioUnderrun(
                eventTime: AnalyticsListener.EventTime,
                bufferSize: Int,
                bufferSizeMs: Long,
                elapsedSinceLastFeedMs: Long,
            ) {
                audioUnderruns++
                Log.w(TAG, "Audio underrun #$audioUnderruns")
            }

            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, count: Int, elapsedMs: Long) {
                droppedFrames += count
            }
        })
        try {
            newPlayer.setMediaSource(buildMediaSource(url))
        } catch (e: Exception) {
            Log.e(TAG, "Bad stream address: $url", e)
            newPlayer.release()
            scheduleReconnect(getString(R.string.reason_bad_url))
            return
        }
        newPlayer.playWhenReady = true
        newPlayer.prepare()
        playerView.player = newPlayer
        player = newPlayer

        lastPositionMs = -1L
        lastProgressAt = SystemClock.elapsedRealtime()
        playStartWallMs = -1L
        handler.postDelayed(watchdog, WATCHDOG_INTERVAL_MS)
        handler.postDelayed(catchUp, CATCHUP_INTERVAL_MS)
    }

    /**
     * Keeps RTSP close to live. Whatever sits in the buffer is extra delay; after a network
     * hiccup it grows, so play slightly faster (pitch is kept) until it is small again.
     * HLS has its own speed control in ExoPlayer (see the live configuration).
     */
    private val catchUp = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (StreamUrl.isRtsp(currentUrl) && p.playbackState == Player.STATE_READY) {
                val ahead = p.bufferedPosition - p.currentPosition
                val speed = p.playbackParameters.speed
                val target = when {
                    ahead > CATCHUP_START_MS -> CATCHUP_SPEED
                    ahead < CATCHUP_STOP_MS -> 1f
                    else -> speed
                }
                if (target != speed) p.setPlaybackSpeed(target)
            }
            if (statsVisible) updateStats(p)
            handler.postDelayed(this, CATCHUP_INTERVAL_MS)
        }
    }

    private fun updateStats(p: ExoPlayer) {
        val mode = if (StreamUrl.isRtsp(currentUrl)) "RTSP" else "HLS"
        val ahead = (p.bufferedPosition - p.currentPosition).coerceAtLeast(0)
        val size = p.videoSize.let { if (it.width > 0) "${it.width}x${it.height}" else "-" }
        val codec = p.videoFormat?.sampleMimeType?.substringAfter('/') ?: "-"
        val live = if (StreamUrl.isRtsp(currentUrl)) {
            if (playStartWallMs >= 0) {
                val lost = (SystemClock.elapsedRealtime() - playStartWallMs) - (p.currentPosition - playStartPositionMs)
                "fell behind: ${lost.coerceAtLeast(0)} ms"
            } else "-"
        } else {
            val off = p.currentLiveOffset
            if (off != C.TIME_UNSET) "live offset: ${off} ms" else "-"
        }
        statsText.text = "$mode  $codec  $size\nbuffer: ${ahead} ms   speed: ${"%.2f".format(p.playbackParameters.speed)}x\n$live\naudio gaps: $audioUnderruns   dropped frames: $droppedFrames"
    }

    private fun buildMediaSource(url: String): MediaSource {
        val item = if (StreamUrl.isRtsp(url)) {
            MediaItem.fromUri(viaSdpFixProxy(url))
        } else {
            // Stay close to live on HLS. The relay suggests a safer (larger) offset;
            // if this TV rebuffers, ExoPlayer raises the target a little on its own.
            MediaItem.Builder()
                .setUri(url)
                .setLiveConfiguration(
                    MediaItem.LiveConfiguration.Builder()
                        .setTargetOffsetMs(HLS_TARGET_OFFSET_MS)
                        .setMinOffsetMs(HLS_MIN_OFFSET_MS)
                        .setMinPlaybackSpeed(HLS_MIN_SPEED)
                        .setMaxPlaybackSpeed(HLS_MAX_SPEED)
                        .build()
                )
                .build()
        }
        return if (StreamUrl.isRtsp(url)) {
            RtspMediaSource.Factory()
                // RTP over the RTSP TCP connection: no lost packets / smearing,
                // and only one port (8554) has to be open on the program PC.
                .setForceUseRtpTcp(true)
                .setTimeoutMs(RTSP_TIMEOUT_MS)
                .createMediaSource(item)
        } else {
            // HLS (http://.../index.m3u8), plain MPEG-TS over UDP (udp://...), etc.
            DefaultMediaSourceFactory(this).createMediaSource(item)
        }
    }

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_READY -> {
                    hideStatus()
                    retryDelayMs = RETRY_MIN_MS
                    reachedReady = true
                    failuresInCurrentMode = 0
                    // Remember what works on this TV so the next start is instant.
                    if (StreamUrl.hlsFallbackFor(prefs.streamUrl) != null) prefs.preferHls = useHlsFallback
                    prefs.lastMode = if (StreamUrl.isRtsp(currentUrl)) "RTSP" else "HLS"
                    if (StreamUrl.isRtsp(currentUrl)) prefs.lastRtspError = ""
                    Log.i(TAG, "Playing $currentUrl")
                }
                Player.STATE_ENDED -> scheduleReconnect(getString(R.string.reason_ended))
                else -> Unit
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying && playStartWallMs < 0) {
                playStartWallMs = SystemClock.elapsedRealtime()
                playStartPositionMs = player?.currentPosition ?: 0L
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.w(TAG, "Playback error on $currentUrl", error)
            val reason = describe(error)
            if (StreamUrl.isRtsp(currentUrl)) prefs.lastRtspError = reason
            scheduleReconnect(reason)
        }
    }

    /**
     * Runs every few seconds while a stream is open:
     * - if the picture has not moved for [STALL_TIMEOUT_MS], reconnect;
     * - if playback has fallen more than [MAX_DRIFT_MS] behind real time
     *   (after network hiccups), reconnect to jump back to live.
     */
    private val watchdog = object : Runnable {
        override fun run() {
            val p = player ?: return
            val now = SystemClock.elapsedRealtime()
            val position = p.currentPosition
            if (position != lastPositionMs) {
                lastPositionMs = position
                lastProgressAt = now
            }
            if (now - lastProgressAt > STALL_TIMEOUT_MS) {
                scheduleReconnect(getString(R.string.reason_stalled))
                return
            }
            if (isBehindLive(p, now)) {
                retryDelayMs = RETRY_MIN_MS
                startPlayback()
                return
            }
            handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    /**
     * RTSP: the position counts up steadily from the start, so compare it with the wall clock.
     * HLS: the position is relative to a sliding window and jumps back as old segments
     * drop off, so use the player's own live offset instead (ExoPlayer also speeds up
     * slightly to catch up on its own; this is only for big hiccups).
     */
    private fun isBehindLive(p: ExoPlayer, now: Long): Boolean {
        if (StreamUrl.isRtsp(currentUrl)) {
            if (playStartWallMs < 0) return false
            val drift = (now - playStartWallMs) - (p.currentPosition - playStartPositionMs)
            if (drift < 0) {
                // We started behind live and caught up (played faster); measure from here.
                playStartWallMs = now
                playStartPositionMs = p.currentPosition
                return false
            }
            if (drift > MAX_DRIFT_MS) {
                Log.i(TAG, "RTSP fell ${drift}ms behind live, reconnecting")
                return true
            }
            return false
        }
        val offset = p.currentLiveOffset
        if (offset != C.TIME_UNSET && offset > MAX_HLS_LIVE_OFFSET_MS) {
            Log.i(TAG, "HLS is ${offset}ms behind live, reconnecting")
            return true
        }
        return false
    }

    private fun scheduleReconnect(reason: String) {
        handler.removeCallbacksAndMessages(null)
        releasePlayer()
        if (!reachedReady) {
            failuresInCurrentMode++
            // Switch between RTSP and HLS after repeated failures to start.
            if (failuresInCurrentMode >= FAILURES_BEFORE_SWITCH &&
                StreamUrl.hlsFallbackFor(prefs.streamUrl) != null
            ) {
                useHlsFallback = !useHlsFallback
                failuresInCurrentMode = 0
                retryDelayMs = RETRY_MIN_MS
                Log.i(TAG, "Switching to ${if (useHlsFallback) "HLS" else "RTSP"}")
            }
        }
        showStatus(getString(R.string.status_reconnecting, currentUrl, reason, retryDelayMs / 1000))
        handler.postDelayed({ startPlayback() }, retryDelayMs)
        retryDelayMs = (retryDelayMs * 2).coerceAtMost(RETRY_MAX_MS)
    }

    private fun resetMode() {
        retryDelayMs = RETRY_MIN_MS
        useHlsFallback = prefs.preferHls && StreamUrl.hlsFallbackFor(prefs.streamUrl) != null
        failuresInCurrentMode = 0
    }

    /** Error code plus the underlying reasons, so a volunteer can read it out. */
    private fun describe(error: PlaybackException): String {
        val parts = mutableListOf(error.errorCodeName)
        var cause: Throwable? = error.cause
        var depth = 0
        while (cause != null && depth < 4) {
            val msg = cause.message?.takeIf { it.isNotBlank() }
            val text = if (msg != null) "${cause.javaClass.simpleName}: $msg" else cause.javaClass.simpleName
            if (parts.none { it.contains(text) }) parts.add(text)
            cause = cause.cause
            depth++
        }
        return parts.joinToString("\n").take(MAX_ERROR_CHARS)
    }

    /**
     * Routes plain rtsp:// through [RtspSdpFixProxy] so MediaMTX's blank session name
     * doesn't make the player reject the stream. Falls back to the direct address on error.
     */
    private fun viaSdpFixProxy(url: String): String {
        if (!url.startsWith("rtsp://", ignoreCase = true)) return url
        return try {
            val uri = Uri.parse(url)
            val host = uri.host ?: return url
            val port = if (uri.port > 0) uri.port else DEFAULT_RTSP_PORT
            val proxy = RtspSdpFixProxy(host, port).start()
            rtspProxy = proxy
            val userInfo = uri.encodedUserInfo?.let { "$it@" } ?: ""
            val query = uri.encodedQuery?.let { "?$it" } ?: ""
            "rtsp://${userInfo}127.0.0.1:${proxy.localPort}${uri.encodedPath ?: ""}$query"
        } catch (e: Exception) {
            Log.w(TAG, "Could not start RTSP relay, connecting directly", e)
            url
        }
    }

    private fun releasePlayer() {
        player?.let {
            it.removeListener(listener)
            it.release()
        }
        rtspProxy?.close()
        rtspProxy = null
        player = null
        playerView.player = null
    }

    private fun showStatus(message: String) {
        statusText.text = message
        statusPanel.visibility = View.VISIBLE
    }

    private fun hideStatus() {
        statusPanel.visibility = View.GONE
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_SETTINGS,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER -> {
                openSettings()
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_INFO -> {
                statsVisible = !statsVisible
                statsText.visibility = if (statsVisible) View.VISIBLE else View.GONE
                if (ndiActive) updateNdiStats() else player?.let { updateStats(it) }
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                val now = SystemClock.elapsedRealtime()
                if (now - lastBackPressAt < BACK_EXIT_WINDOW_MS) {
                    finish()
                } else {
                    lastBackPressAt = now
                    Toast.makeText(this, R.string.press_back_again, Toast.LENGTH_SHORT).show()
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    companion object {
        private const val TAG = "MandirTV"
        const val EXTRA_URL = "url"

        private const val MIN_BUFFER_MS = 1000
        private const val MAX_BUFFER_MS = 3000
        // ~0.5 s of cushion: small enough to stay near live, big enough that normal network
        // wobble never runs the audio dry (an empty buffer is heard as a short gap).
        private const val START_BUFFER_MS = 500
        private const val REBUFFER_MS = 1000
        private const val FAILURES_BEFORE_SWITCH = 2
        private const val DEFAULT_RTSP_PORT = 554
        private const val MAX_ERROR_CHARS = 400
        private const val RTSP_TIMEOUT_MS = 8000L

        private const val RETRY_MIN_MS = 2000L
        private const val RETRY_MAX_MS = 10000L
        private const val WATCHDOG_INTERVAL_MS = 2000L
        private const val STALL_TIMEOUT_MS = 15000L
        private const val MAX_DRIFT_MS = 3000L
        private const val MAX_HLS_LIVE_OFFSET_MS = 8000L
        private const val HLS_TARGET_OFFSET_MS = 1000L
        private const val CATCHUP_INTERVAL_MS = 500L
        // Only after a real hiccup, and gently: speed changes are audible in music.
        private const val CATCHUP_START_MS = 2000L
        private const val CATCHUP_STOP_MS = 700L
        private const val CATCHUP_SPEED = 1.03f
        private const val HLS_MIN_OFFSET_MS = 500L
        private const val HLS_MIN_SPEED = 0.97f
        private const val HLS_MAX_SPEED = 1.08f
        private const val BACK_EXIT_WINDOW_MS = 2500L
        private const val NDI_MONITOR_MS = 500L
        private const val NDI_STALE_MS = 3000L
    }
}
