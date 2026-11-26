package org.reelbox.reelbox

import android.app.Activity
import android.app.Dialog
import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Rational
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** Embedded LGPL LibVLC; never launches proprietary KMPlayer or rewrites source
 * hosts. APIs verified against libvlc-all 3.7.7 sources and classes.jar on Maven
 * Central. LibVLC owns asynchronous network I/O and normal TLS/auth validation.
 * No network fetch, trust-manager override or media proxy exists in this view.
 *
 * Background policy is deliberately pause, not an unowned background decoder.
 * PiP retains the video/decoder; closing the view releases it on a worker.
 */
@Suppress("DEPRECATION") // API 24 compatibility branches alongside modern APIs.
class VlcPlayerActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val teardown = Executors.newSingleThreadExecutor()
    private var vlc: LibVLC? = null
    private var player: MediaPlayer? = null
    private lateinit var launch: NativePlayerLaunch
    private lateinit var surface: VLCVideoLayout
    private lateinit var root: FrameLayout
    private lateinit var overlay: PlayerOverlayView
    private var requestId = ""
    private var positionMs = 0L
    private var durationMs = 0L
    private var opened = false
    private var completed = false
    private var desiredPlaying = true
    private var foreground = false
    private var started = false
    private var closed = false
    private var loading = false
    private var releasing = false
    private var reloadRequested = false
    private var error = false
    private var pendingSeek: Long? = null
    private var seekWaitTicks = 0
    private var speed = 1f
    private var fit = "contain"
    private var hardware = true
    private var subtitles = true
    private var audioTrackId: Int? = null
    private var subtitleTrackId: Int? = null
    private var originalSystemUi = 0
    private var originalOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    private var originalBrightness: Float? = null
    private var chosenBrightness: Float? = null
    private lateinit var audio: AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private var hasFocus = false
    private var ducking = false
    private var resumeAfterFocus = false
    private var receiverRegistered = false
    private var dialog: Dialog? = null
    private val menuSession = PlayerMenuSession()

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        main.post {
            // A queued gain can outlive onStop even while the OS PiP flag stays
            // true. It cannot own focus or restart an invisible decoder.
            if (!playbackEligible()) {
                abandonFocus()
                return@post
            }
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> {
                    hasFocus = true
                    ducking = false
                    applyPlaybackVolume()
                    if (resumeAfterFocus && desiredPlaying && !error) {
                        resumeAfterFocus = false
                        resumeEligiblePlayback()
                    }
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    ducking = true
                    applyPlaybackVolume()
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS -> {
                    resumeAfterFocus = change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT && desiredPlaying
                    hasFocus = false
                    if (change == AudioManager.AUDIOFOCUS_LOSS) desiredPlaying = false
                    applyPlaybackVolume()
                    player?.pause()
                    render()
                }
            }
        }
    }
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pauseByUser()
        }
    }
    private val tick = object : Runnable {
        override fun run() {
            if (!playbackEligible()) return
            applyPendingSeek()
            snapshot()
            render()
            main.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        originalSystemUi = window.decorView.systemUiVisibility
        originalOrientation = requestedOrientation
        requestId = intent.getStringExtra(NativePlayerRequests.REQUEST_ID).orEmpty()
        // Even a failed/recreated launch has an identified cancellation result.
        setResult(RESULT_CANCELED, Intent().putExtra(NativePlayerRequests.REQUEST_ID, requestId))
        try {
            val extras = intent.extras
            val args = extras?.keySet()?.associateWith { extras.get(it) }.orEmpty()
            launch = NativePlayerLaunch.from(args, ownedRoots(this))
        } catch (_: Exception) {
            finish()
            return
        }
        // Window state belongs only to this player request, never another source
        // launched with a reused Android saved-state bundle.
        if (savedInstanceState?.getString("levelRequestId") == requestId &&
            savedInstanceState.getString("levelSource") == launch.url &&
            savedInstanceState.containsKey("levelOriginal") && savedInstanceState.containsKey("levelChosen")) {
            val original = savedInstanceState.getFloat("levelOriginal")
            val chosen = savedInstanceState.getFloat("levelChosen")
            if ((original == -1f || original in 0f..1f) && chosen in .01f..1f) {
                originalBrightness = original
                chosenBrightness = chosen
            }
        }
        positionMs = savedInstanceState?.getLong("positionMs") ?: launch.positionMs
        durationMs = savedInstanceState?.getLong("durationMs") ?: 0
        opened = savedInstanceState?.getBoolean("opened") ?: false
        desiredPlaying = savedInstanceState?.getBoolean("playing") ?: launch.autoplay
        speed = savedInstanceState?.getFloat("speed") ?: launch.speed
        fit = savedInstanceState?.getString("fit") ?: launch.videoFit
        hardware = savedInstanceState?.getBoolean("hardware") ?: launch.hardwareAcceleration
        subtitles = savedInstanceState?.getBoolean("subtitles") ?: launch.subtitleEnabled
        if (savedInstanceState?.containsKey("audioTrack") == true) audioTrackId = savedInstanceState.getInt("audioTrack")
        if (savedInstanceState?.containsKey("subtitleTrack") == true) subtitleTrackId = savedInstanceState.getInt("subtitleTrack")
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        volumeControlStream = AudioManager.STREAM_MUSIC
        if (Build.VERSION.SDK_INT >= 26) {
            focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setOnAudioFocusChangeListener(focusListener, main).build()
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), RECEIVER_NOT_EXPORTED)
        else registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        receiverRegistered = true
        requestedOrientation = when (launch.orientation) {
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        buildUi()
        configureWindow()
        publish()
        updatePolling()
        load()
    }

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surface = VLCVideoLayout(this)
        root.addView(surface, FrameLayout.LayoutParams(-1, -1))
        overlay = PlayerOverlayView(this, object : PlayerOverlayView.Callbacks {
            override fun onClose() { finish() }
            override fun onTogglePlayback() { togglePlay() }
            override fun onSeekRelative(deltaMs: Long) { seekTo(PlayerSeekMath.relative(positionMs, deltaMs)) }
            override fun onSeekTo(positionMs: Long) { seekTo(positionMs) }
            override fun onSettings() { showSettings() }
            override fun onExternal() { external() }
            override fun onRetry(software: Boolean) { retry(software) }
            override fun onPictureInPicture() {
                if (!enterPip()) toast("Picture-in-picture is unavailable")
            }
        })
        overlay.levelControls = object : PlayerOverlayView.LevelControls {
            override fun read(brightness: Boolean): Float? {
                if (!levelsEligible() || overlay.levelControls !== this) return null
                if (!brightness) {
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    return if (max > 0) audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max else null
                }
                val current = window.attributes.screenBrightness
                return if (current >= 0f) current.coerceIn(0f, 1f) else try {
                    (Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f).coerceIn(0f, 1f)
                } catch (_: Settings.SettingNotFoundException) { null }
                catch (_: SecurityException) { null }
            }
            override fun write(brightness: Boolean, level: Float): Float? {
                if (!levelsEligible() || overlay.levelControls !== this || !level.isFinite()) return null
                if (!brightness) {
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    if (max <= 0) return null
                    try {
                        if (!audio.isVolumeFixed) {
                            val min = if (Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(AudioManager.STREAM_MUSIC) else 0
                            audio.setStreamVolume(AudioManager.STREAM_MUSIC,
                                (level.coerceIn(0f, 1f) * max).roundToInt().coerceIn(min, max), 0)
                        }
                    } catch (_: SecurityException) { /* Policy can deny a write; report the real level. */ }
                    return read(false)
                }
                if (originalBrightness == null) originalBrightness = window.attributes.screenBrightness
                window.attributes = window.attributes.apply { screenBrightness = level.coerceIn(.01f, 1f) }
                return window.attributes.screenBrightness.also { chosenBrightness = it }
            }
        }
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        root.setOnApplyWindowInsetsListener { _, insets ->
            // Insets never pad the video. Only the sibling chrome avoids bars.
            if (inPip()) overlay.setSafeInsets(0, 0, 0, 0)
            else if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                overlay.setSafeInsets(bars.left, bars.top, bars.right, bars.bottom)
            } else overlay.setSafeInsets(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            insets
        }
        render()
    }

    @Suppress("DEPRECATION")
    private fun configureWindow() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        root.requestApplyInsets()
    }

    private fun load() {
        if (closed || !::launch.isInitialized) return
        if (releasing) { reloadRequested = true; return }
        error = false
        loading = true
        completed = false
        pendingSeek = positionMs.takeIf { it > 0 }
        seekWaitTicks = 0
        render()
        try {
            // Pinned 3.7.7 core scores SoXR explicit-only; without this option
            // rate conversion can fall back to the nearest-neighbor resampler.
            // Keep device backend, channel layout and unity gain defaults intact.
            val engine = LibVLC(applicationContext, arrayListOf("--audio-resampler=soxr"))
            vlc = engine
            val current = MediaPlayer(engine)
            player = current
            current.attachViews(surface, null, true, false)
            applyFit()
            current.setVideoTitleDisplay(MediaPlayer.Position.Disable, 0)
            current.setEventListener { event ->
                if (!closed && player === current) handleEvent(current, event)
            }
            val media = Media(engine, mediaUri(launch.url))
            try {
                media.setHWDecoderEnabled(hardware, false)
                launch.subtitleUrl?.let { media.addSlave(IMedia.Slave(IMedia.Slave.Type.Subtitle, 4, mediaUri(it).toString())) }
                current.media = media
            } finally { media.release() }
            current.rate = speed
            // Paused/ineligible launches still preroll for duration/tracks, but
            // stay muted. A retry under the same focus lease retains ducking.
            if (desiredPlaying && foreground && !requestFocus()) desiredPlaying = false
            applyPlaybackVolume()
            current.play()
            render()
        } catch (_: Exception) { fail() }
        catch (_: LinkageError) { fail() }
    }

    private fun handleEvent(current: MediaPlayer, event: MediaPlayer.Event) {
        if (error) {
            if (event.type == MediaPlayer.Event.Playing) current.pause()
            return // Errors remain visible until an explicit retry creates a new engine.
        }
        when (event.type) {
            MediaPlayer.Event.Opening -> { loading = true }
            MediaPlayer.Event.Buffering -> {
                loading = event.buffering < 100f
            }
            MediaPlayer.Event.Playing -> {
                opened = true
                loading = false
                error = false
                applyPendingSeek()
                current.rate = speed
                restoreTracks()
                applyPlaybackVolume()
                if (!desiredPlaying || !playbackEligible() || !hasFocus) current.pause()
                snapshot()
            }
            MediaPlayer.Event.Paused -> { loading = false; snapshot() }
            MediaPlayer.Event.TimeChanged -> {
                if (pendingSeek == null) positionMs = event.timeChanged.coerceAtLeast(0)
                publish()
            }
            // Length can temporarily collapse during buffering/decoder teardown.
            // This activity owns one source, so retain its longest known length.
            MediaPlayer.Event.LengthChanged -> { durationMs = maxOf(durationMs, event.lengthChanged); publish() }
            MediaPlayer.Event.SeekableChanged -> applyPendingSeek()
            MediaPlayer.Event.ESAdded -> restoreTracks()
            MediaPlayer.Event.EndReached -> {
                // A truncated/ended input is not proof that the episode finished.
                // Validate the last observed checkpoint BEFORE replacing it with
                // the duration; otherwise an early EOF fabricates 100% + auto-next.
                val tolerance = (durationMs / 50L).coerceIn(1L, 2000L)
                val atEnd = opened && pendingSeek == null && durationMs > 0 &&
                    positionMs > 0 && positionMs <= durationMs && durationMs - positionMs <= tolerance
                if (!atEnd) {
                    completed = false
                    desiredPlaying = false
                    // Stopped decoders may reset their time/length. Preserve the
                    // last observed checkpoint for explicit retry or handoff.
                    fail(captureSnapshot = false)
                    publish()
                    return
                }
                completed = true
                desiredPlaying = false
                if (durationMs > 0) positionMs = durationMs
                publish()
                finish()
                return
            }
            // LibVLC exposes no reliable network-vs-decoder reason here. Never
            // auto-retry this event: software retry requires explicit user choice.
            MediaPlayer.Event.EncounteredError -> fail()
        }
        render()
    }

    private fun applyPendingSeek() {
        val value = pendingSeek ?: return
        val current = player ?: return
        if (current.isSeekable) {
            val duration = maxOf(0L, durationMs, current.length)
            positionMs = if (duration > 0) value.coerceAtMost(duration) else value
            pendingSeek = null
            current.setTime(positionMs)
        } else if (opened && ++seekWaitTicks > 12) {
            pendingSeek = null
            toast("This stream does not support seeking")
        }
    }

    private fun snapshot() {
        val current = player ?: return
        if (!error) {
            if (pendingSeek == null && !completed) positionMs = current.time.takeIf { it >= 0 } ?: positionMs
            durationMs = maxOf(durationMs, current.length)
        }
        publish()
    }

    // An overrun makes the length uncertain, not the measured checkpoint.
    // Keep canonical timing intact for EOF validation and later length metadata.
    private fun credibleDuration(): Long = durationMs.coerceAtLeast(0).takeIf { it >= positionMs } ?: 0L

    private fun publish() {
        val duration = credibleDuration()
        val position = positionMs.coerceAtLeast(0)
        NativePlayerRequests.results.update(requestId, position, duration, opened, completed)
        setResult(RESULT_OK, Intent().putExtra(NativePlayerRequests.REQUEST_ID, requestId)
            .putExtra("positionMs", position).putExtra("durationMs", duration)
            .putExtra("opened", opened).putExtra("completed", completed && opened))
    }

    private fun render() {
        if (!::overlay.isInitialized || closed) return
        val current = player
        overlay.render(PlayerOverlayState(
            title = launch.title, positionMs = positionMs.coerceAtLeast(0), durationMs = credibleDuration(),
            playing = current?.isPlaying == true, loading = loading, error = error,
            seekable = current?.isSeekable == true, speed = speed, pip = inPip(),
        ))
        if (current?.isPlaying == true && playbackEligible()) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun togglePlay() {
        val current = player ?: return
        if (current.isPlaying || desiredPlaying && loading) pauseByUser()
        else if (requestFocus()) {
            resumeAfterFocus = false
            desiredPlaying = true
            applyPlaybackVolume()
            current.play()
        } else toast("Audio is in use by another app")
        render()
    }

    private fun pauseByUser() {
        desiredPlaying = false
        resumeAfterFocus = false
        applyPlaybackVolume()
        player?.pause()
        snapshot()
        render()
    }

    private fun seekTo(value: Long) {
        val current = player ?: return
        if (!current.isSeekable || error) { toast("This stream is not seekable"); return }
        positionMs = value.coerceAtLeast(0).let { if (durationMs > 0) it.coerceAtMost(durationMs) else it }
        pendingSeek = null
        current.setTime(positionMs)
        publish()
        render()
    }

    private fun fail(captureSnapshot: Boolean = true) {
        if (captureSnapshot) snapshot()
        error = true
        loading = false
        applyPlaybackVolume()
        player?.pause()
        dialog?.dismiss()
        render()
    }

    private fun retry(software: Boolean) {
        if (closed || releasing) return
        snapshot()
        if (software) hardware = false
        desiredPlaying = true
        if (player == null && vlc == null) load()
        else { reloadRequested = true; releaseEngine() }
    }

    private fun external() {
        snapshot()
        pauseByUser()
        try {
            val ok = NativeFileIntents(this).openExternal(mapOf(
                "url" to launch.url, "title" to launch.title, "positionMs" to positionMs,
                "packageName" to launch.externalPackage,
                "subtitleUrl" to launch.subtitleUrl.takeIf { subtitles }))
            if (!ok) toast("No external video player is installed")
        } catch (_: Exception) { toast("This source could not be handed to an external player") }
    }

    private fun restoreTracks() {
        val current = player ?: return
        audioTrackId?.let { id -> if (current.audioTracks?.any { it.id == id } == true) current.setAudioTrack(id) }
        if (!subtitles) current.setSpuTrack(-1)
        else subtitleTrackId?.let { id -> if (current.spuTracks?.any { it.id == id } == true) current.setSpuTrack(id) }
    }

    private fun chooseTrack(subtitle: Boolean) {
        val current = player ?: return
        val tracks = (if (subtitle) current.spuTracks else current.audioTracks).orEmpty().filter { it.id >= 0 }
        val ids = if (subtitle) listOf(-1) + tracks.map { it.id } else tracks.map { it.id }
        val names = if (subtitle) listOf("Off") + tracks.map { it.name } else tracks.map { it.name }
        if (ids.isEmpty()) { toast("No audio tracks available yet"); return }
        val selected = if (subtitle) { if (subtitles) current.spuTrack else -1 } else current.audioTrack
        showChoices(if (subtitle) "Subtitles" else "Audio track", names, ids.indexOf(selected)) { index ->
            if (player !== current) return@showChoices
            val id = ids[index]
            val accepted = if (subtitle) current.setSpuTrack(id) else current.setAudioTrack(id)
            if (accepted) {
                if (subtitle) { subtitles = id != -1; subtitleTrackId = id }
                else audioTrackId = id
            } else toast("This track is not available")
        }
    }

    private fun chooseFit() {
        val values = listOf("contain", "cover", "fill")
        showChoices("Video fit", listOf("Fit (letterbox)", "Cover (crop)", "Stretch"), values.indexOf(fit)) {
            fit = values[it]; applyFit()
        }
    }

    private fun applyFit() {
        player?.setVideoScale(when (fit) {
            "cover" -> MediaPlayer.ScaleType.SURFACE_FIT_SCREEN
            "fill" -> MediaPlayer.ScaleType.SURFACE_FILL
            else -> MediaPlayer.ScaleType.SURFACE_BEST_FIT
        })
    }

    private fun chooseSpeed() {
        val rates = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)
        showChoices("Playback speed", rates.map { "${it}×" }, rates.indexOf(speed)) {
            speed = rates[it]; player?.rate = speed; render()
        }
    }

    private fun showSettings() {
        showChoices("Player settings", listOf("Audio track", "Subtitles", "Video fit", "Playback speed"), -1) {
            when (it) {
                0 -> chooseTrack(false)
                1 -> chooseTrack(true)
                2 -> chooseFit()
                3 -> chooseSpeed()
            }
        }
    }

    private fun showChoices(title: String, values: List<String>, selected: Int, pick: (Int) -> Unit) {
        if (closed || inPip()) return
        // Invalidate the old owner before dismiss(): Android delivers onDismiss
        // asynchronously, potentially after the replacement sheet has opened.
        val owner = menuSession.open()
        dialog?.dismiss()
        overlay.setMenuOpen(true)
        dialog = playerChoiceSheet(this, title, values, selected,
            dismissed = {
                if (menuSession.close(owner)) {
                    dialog = null
                    overlay.setMenuOpen(false)
                    resumeBrightness()
                }
            },
            pick = { index -> if (!closed && !inPip()) pick(index) })
        dialog?.window?.let { sheetWindow ->
            sheetWindow.attributes = sheetWindow.attributes.apply { screenBrightness = window.attributes.screenBrightness }
        }
    }

    private fun applyPlaybackVolume() {
        // Playing is decoder state, not an audio-focus gain. Also preserve the
        // preroll mute through late events, user pause, focus loss and errors.
        player?.setVolume(when {
            !desiredPlaying || !playbackEligible() || !hasFocus || error -> 0
            ducking -> 25
            else -> 100 // LibVLC unity, not an amplification/boost.
        })
    }

    private fun requestFocus(): Boolean {
        if (!playbackEligible()) return false
        if (hasFocus) return true
        hasFocus = if (Build.VERSION.SDK_INT >= 26) audio.requestAudioFocus(focusRequest!!) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        else audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        // A fresh granted lease starts at unity; an existing ducked lease above
        // must wait for AUDIOFOCUS_GAIN, including across decoder retries.
        if (hasFocus) ducking = false
        return hasFocus
    }

    private fun abandonFocus() {
        hasFocus = false
        ducking = false
        applyPlaybackVolume()
        if (!::audio.isInitialized) return
        if (Build.VERSION.SDK_INT >= 26) focusRequest?.let { audio.abandonAudioFocusRequest(it) }
        else audio.abandonAudioFocus(focusListener)
    }

    private fun inPip() = Build.VERSION.SDK_INT >= 26 && isInPictureInPictureMode

    private fun enterPip(): Boolean {
        if (!::launch.isInitialized || !launch.pipEnabled || !opened || error || Build.VERSION.SDK_INT < 26 ||
            !packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return false
        dialog?.dismiss()
        return try {
            enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build())
        } catch (_: RuntimeException) { false }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (desiredPlaying && player?.isPlaying == true) enterPip()
    }

    private fun playbackEligible() = !closed && started && (foreground || inPip())

    private fun brightnessEligible() = !closed && started && foreground && !inPip() && !error

    private fun levelsEligible() = brightnessEligible() && dialog == null

    private fun setWindowBrightness(value: Float) {
        window.attributes = window.attributes.apply { screenBrightness = value }
        dialog?.window?.let { sheetWindow ->
            sheetWindow.attributes = sheetWindow.attributes.apply { screenBrightness = value }
        }
    }

    private fun restoreBrightness() {
        val original = originalBrightness ?: return
        setWindowBrightness(original)
    }

    private fun resumeBrightness() {
        val chosen = chosenBrightness ?: return
        if (brightnessEligible()) setWindowBrightness(chosen)
    }

    private fun updatePolling() {
        main.removeCallbacks(tick)
        if (playbackEligible()) main.postDelayed(tick, 500)
    }

    private fun resumeEligiblePlayback() {
        updatePolling()
        if (!playbackEligible() || !::launch.isInitialized || error) return
        val current = player ?: return
        try {
            // AWindow drops holder callbacks on destruction. Resizing cannot
            // reconnect it; release the stale VideoHelper before reattaching.
            if (!current.vlcVout.areViewsAttached()) {
                current.detachViews()
                current.attachViews(surface, null, true, false)
                applyFit()
                current.setVideoTrackEnabled(true)
            }
            current.updateVideoSurfaces()
            if (desiredPlaying && requestFocus()) {
                applyPlaybackVolume()
                if (!current.isPlaying) {
                    resumeAfterFocus = false
                    current.play()
                }
            }
            snapshot()
            render()
        } catch (_: Exception) { fail() }
    }

    override fun onPictureInPictureModeChanged(inPip: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(inPip, newConfig)
        if (!::overlay.isInitialized) return
        if (inPip) { restoreBrightness(); dialog?.dismiss() }
        else resumeBrightness()
        if (!playbackEligible()) {
            player?.pause()
            snapshot()
            abandonFocus()
        }
        resumeEligiblePlayback()
        render()
        root.requestApplyInsets()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::root.isInitialized) {
            configureWindow()
            resumeEligiblePlayback()
        }
    }

    override fun onStart() {
        super.onStart()
        started = true
        // Visible PiP can return without onResume. Full screen still waits for
        // resumed eligibility, so a keyguard-covered start cannot resume audio.
        if (inPip()) resumeEligiblePlayback() else updatePolling()
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        if (::overlay.isInitialized) overlay.setForeground(true)
        resumeBrightness()
        resumeEligiblePlayback()
    }

    override fun onPause() {
        restoreBrightness()
        foreground = false
        if (::overlay.isInitialized) overlay.setForeground(false)
        updatePolling()
        if (!playbackEligible()) {
            // Retain user intent through a screen blank or late PiP entry.
            player?.pause()
            snapshot()
            abandonFocus()
        }
        render()
        super.onPause()
    }

    override fun onStop() {
        restoreBrightness()
        started = false
        foreground = false
        if (::overlay.isInitialized) overlay.setForeground(false)
        updatePolling()
        // The OS PiP flag can remain true when the display is off. Stopped
        // activities must always suspend, without changing the user's intent.
        player?.pause()
        snapshot()
        abandonFocus()
        render()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        snapshot()
        outState.putLong("positionMs", positionMs)
        outState.putLong("durationMs", durationMs)
        outState.putBoolean("opened", opened)
        outState.putBoolean("playing", desiredPlaying)
        outState.putFloat("speed", speed)
        outState.putString("fit", fit)
        outState.putBoolean("hardware", hardware)
        outState.putBoolean("subtitles", subtitles)
        audioTrackId?.let { outState.putInt("audioTrack", it) }
        subtitleTrackId?.let { outState.putInt("subtitleTrack", it) }
        if (originalBrightness != null && chosenBrightness != null && ::launch.isInitialized) {
            outState.putString("levelRequestId", requestId)
            outState.putString("levelSource", launch.url)
            outState.putFloat("levelOriginal", originalBrightness!!)
            outState.putFloat("levelChosen", chosenBrightness!!)
        }
        super.onSaveInstanceState(outState)
    }

    override fun finish() {
        restoreBrightness()
        if (!closed) {
            snapshot()
            publish()
            closed = true
            desiredPlaying = false
            main.removeCallbacks(tick)
            dialog?.dismiss()
            if (::overlay.isInitialized) overlay.release()
            abandonFocus()
            releaseEngine()
        }
        super.finish()
    }

    /** View detachment must run on main; native stop/release can wait for network
     * shutdown and are serialized off-main. No stale callbacks can touch a retry. */
    private fun releaseEngine() {
        val old = player
        val engine = vlc
        player = null
        vlc = null
        if (old == null && engine == null) return
        old?.setEventListener(null)
        old?.pause() // Silence immediately; native stop may wait for network I/O.
        old?.detachViews()
        releasing = true
        teardown.execute {
            try { old?.stop() } catch (_: Exception) { }
            try { old?.release() } catch (_: Exception) { }
            try { engine?.release() } catch (_: Exception) { }
            main.post {
                releasing = false
                if (!closed && reloadRequested) { reloadRequested = false; load() }
            }
        }
    }

    override fun onDestroy() {
        restoreBrightness()
        snapshot()
        closed = true
        main.removeCallbacksAndMessages(null)
        dialog?.dismiss()
        if (::overlay.isInitialized) overlay.release()
        if (receiverRegistered) { unregisterReceiver(noisy); receiverRegistered = false }
        abandonFocus()
        releaseEngine()
        teardown.shutdown()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.systemUiVisibility = originalSystemUi
        // Orientation is activity-scoped, never mutate the Flutter host's window.
        if (requestedOrientation != originalOrientation) requestedOrientation = originalOrientation
        super.onDestroy()
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    companion object {
        fun ownedRoots(context: Context): List<File> = listOfNotNull(context.filesDir, context.cacheDir,
            context.getExternalFilesDir(null), context.externalCacheDir)
        private fun mediaUri(value: String): Uri = if (value.startsWith('/')) Uri.fromFile(File(value)) else Uri.parse(value)
        fun intent(context: Context, value: NativePlayerLaunch, id: String): Intent = Intent(context, VlcPlayerActivity::class.java)
            .putExtra(NativePlayerRequests.REQUEST_ID, id)
            .putExtra("url", value.url).putExtra("title", value.title).putExtra("positionMs", value.positionMs)
            .putExtra("autoplay", value.autoplay).putExtra("externalPackage", value.externalPackage)
            .putExtra("orientation", value.orientation).putExtra("videoFit", value.videoFit).putExtra("speed", value.speed)
            .putExtra("subtitleEnabled", value.subtitleEnabled).putExtra("subtitleUrl", value.subtitleUrl)
            .putExtra("hardwareAcceleration", value.hardwareAcceleration).putExtra("pipEnabled", value.pipEnabled)
    }
}
