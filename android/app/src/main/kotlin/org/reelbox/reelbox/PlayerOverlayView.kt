package org.reelbox.reelbox

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Immutable engine snapshot. Repeated snapshots are not user interactions. */
data class PlayerOverlayState(
    val title: String,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playing: Boolean = false,
    val loading: Boolean = false,
    val error: Boolean = false,
    val seekable: Boolean = false,
    val speed: Float = 1f,
    val pip: Boolean = false,
)

/** Cinema chrome only: no decoder, URL, history, or activity ownership. */
class PlayerOverlayView(context: Context, private val callbacks: Callbacks) : FrameLayout(context) {
    interface LevelControls {
        fun read(brightness: Boolean): Float?
        fun write(brightness: Boolean, level: Float): Float?
    }
    var levelControls: LevelControls? = null
    interface Callbacks {
        fun onClose()
        fun onTogglePlayback()
        fun onSeekRelative(deltaMs: Long)
        fun onSeekTo(positionMs: Long)
        fun onSettings()
        fun onExternal()
        fun onRetry(software: Boolean)
        fun onPictureInPicture()
    }

    private val handler = Handler(Looper.getMainLooper())
    private val controls = PlayerControlsState()
    private var state = PlayerOverlayState("")
    private var released = false
    private var foreground = true
    private var menuOpen = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var levelGesture = 0 // 0 idle, 1 pending axis, 2 vertical, 3 rejected until next DOWN.
    private var downX = 0f
    private var downY = 0f
    private var brightnessGesture = true
    private var initialLevel = 0f
    private var dragging = false
    private var cancellingDrag = false
    private var suppressCancelledTouch = false
    private var scheduledDeadline: Long? = null
    private var renderedPlaying: Boolean? = null
    private val safeInsets = android.graphics.Rect()
    private val header = LinearLayout(context)
    private val gestures = View(context).apply {
        tag = "player-video-gestures"
        contentDescription = "Video. Tap for controls; double-tap left or right to seek ten seconds"
        isClickable = true
        isFocusable = true
    }
    private val chrome = LinearLayout(context).apply {
        tag = "player-controls"
        orientation = LinearLayout.VERTICAL
        clipChildren = true
    }
    private val title = label(16f).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val play = icon("play", "Play", "player-play") { callbacks.onTogglePlayback() }
    private val back = icon("back", "Close player", "player-back") { callbacks.onClose() }
    private val external = icon("external", "Open external player", "player-external") { callbacks.onExternal() }
    private val settings = icon("settings", "Player settings", "player-settings") { callbacks.onSettings() }
    private val lock = icon("lock", "Lock screen controls", "player-lock") {
        controls.lock(true, now()); updateVisibility()
    }
    private val unlock = icon("unlock", "Unlock screen controls", "player-unlock") {
        controls.lock(false, now()); updateVisibility()
    }
    private val rewind = icon("rewind", "Rewind ten seconds", "player-rewind") { callbacks.onSeekRelative(-10000L) }
    private val forward = icon("forward", "Forward ten seconds", "player-forward") { callbacks.onSeekRelative(10000L) }
    private val pip = icon("pip", "Picture in picture", "player-pip") { callbacks.onPictureInPicture() }
    private val elapsed = label(12f).apply { tag = "player-clock"; gravity = Gravity.CENTER }
    private val remaining = label(12f).apply { tag = "player-remaining"; gravity = Gravity.CENTER }
    private val speed = label(12f).apply { gravity = Gravity.CENTER_VERTICAL; setTextColor(0xFFD0D0D0.toInt()) }
    private val seek = SeekBar(context).apply {
        tag = "player-seek"
        contentDescription = "Seek video"
        max = 10000
        progressTintList = ColorStateList.valueOf(CORAL)
        progressBackgroundTintList = ColorStateList.valueOf(0xFF666666.toInt())
        thumbTintList = ColorStateList.valueOf(Color.WHITE)
        splitTrack = false
        minimumHeight = dp(48)
        // Keep a 48dp touch area and a 2dp track, without API-29 min/max
        // ProgressBar setters (the player also supports Android 24).
        progressDrawable = LayerDrawable(arrayOf(
            playerSurface(0xFF666666.toInt(), dp(1).toFloat()),
            ClipDrawable(playerSurface(CORAL, dp(1).toFloat()), Gravity.LEFT, ClipDrawable.HORIZONTAL),
        )).apply {
            setId(0, android.R.id.background); setId(1, android.R.id.progress)
            for (layer in 0..1) { setLayerHeight(layer, dp(2)); setLayerGravity(layer, Gravity.CENTER_VERTICAL) }
        }
        thumb = GradientDrawable().apply {
            shape = GradientDrawable.OVAL; setColor(Color.WHITE); setSize(dp(10), dp(10))
        }
    }
    private val loading = ProgressBar(context).apply {
        tag = "player-loading"
        contentDescription = "Buffering video"
        indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }
    private val errorPanel = LinearLayout(context).apply {
        tag = "player-error"
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(16), dp(20), dp(12))
        background = playerSurface(0xF0242424.toInt(), dp(16).toFloat())
    }
    private val errorScroll = ScrollView(context).apply { isFillViewport = false; addView(errorPanel) }
    private val errorContainer = FrameLayout(context).apply {
        setPadding(dp(20), dp(56), dp(20), dp(8))
        addView(errorScroll, LayoutParams(-1, -2, Gravity.CENTER))
    }
    private val center = FrameLayout(context)
    private val transport = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private val bottom = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val feedback = label(14f).apply {
        tag = "player-feedback"
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = playerSurface(0xD0242424.toInt(), dp(16).toFloat())
        visibility = View.GONE
    }
    private val hideFeedback = Runnable { if (!released) feedback.visibility = View.GONE }
    private val hide = Runnable {
        scheduledDeadline = null
        if (!released) { controls.tick(now()); updateVisibility() }
    }
    private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent) = true
        override fun onSingleTapConfirmed(event: MotionEvent): Boolean {
            if (levelEligible()) gestures.performClick()
            return true
        }
        override fun onDoubleTap(event: MotionEvent): Boolean {
            if (levelEligible() && state.seekable) {
                val delta = if (event.x < gestures.width / 2f) -10000L else 10000L
                controls.interact(now())
                callbacks.onSeekRelative(delta)
                if (released) return true
                feedback.text = if (delta < 0) "−10 s" else "+10 s"
                (feedback.layoutParams as LayoutParams).apply {
                    gravity = Gravity.CENTER_VERTICAL or if (delta < 0) Gravity.LEFT else Gravity.RIGHT
                    leftMargin = dp(24); rightMargin = dp(24)
                    feedback.layoutParams = this
                }
                feedback.visibility = View.VISIBLE
                handler.removeCallbacks(hideFeedback)
                handler.postDelayed(hideFeedback, 700)
                updateVisibility()
            }
            return true
        }
    }, handler).apply { setIsLongpressEnabled(false) }

    init {
        // The only gesture detector is a sibling BELOW chrome. Buttons receive
        // ACTION_UP immediately; they never wait for double-tap confirmation.
        addView(gestures, LayoutParams(-1, -1))
        addView(chrome, LayoutParams(-1, -1))
        header.apply {
            gravity = Gravity.CENTER_VERTICAL
            background = scrim(true)
            addView(back, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(title, LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(View(context), LinearLayout.LayoutParams(dp(32), dp(48)))
            addView(external, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        chrome.addView(header, LinearLayout.LayoutParams(-1, dp(48)))
        transport.addView(rewind, LinearLayout.LayoutParams(dp(48), dp(48)))
        transport.addView(play, LinearLayout.LayoutParams(dp(64), dp(64)).apply {
            leftMargin = dp(20); rightMargin = dp(20)
        })
        transport.addView(forward, LinearLayout.LayoutParams(dp(48), dp(48)))
        play.background = playerSurface(0xB8242424.toInt(), dp(32).toFloat())
        center.addView(transport, LayoutParams(-2, -2, Gravity.CENTER))
        chrome.addView(center, LinearLayout.LayoutParams(-1, 0, 1f))
        bottom.background = scrim(false)
        val timeline = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(elapsed, LinearLayout.LayoutParams(dp(60), dp(48)))
            addView(seek, LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(remaining, LinearLayout.LayoutParams(dp(68), dp(48)))
        }
        bottom.addView(timeline, LinearLayout.LayoutParams(-1, dp(48)))
        val footer = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(lock, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(speed, LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(pip, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(settings, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        bottom.addView(footer, LinearLayout.LayoutParams(-1, dp(48)))
        chrome.addView(bottom, LinearLayout.LayoutParams(-1, -2))
        errorPanel.addView(label(18f).apply {
            text = "Unable to play this video"
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(-1, -2))
        errorPanel.addView(label(14f).apply {
            text = "Check your connection and retry, or open this source in another player."
            setTextColor(0xFFCCCCCC.toInt())
            setPadding(0, dp(8), 0, dp(12))
        }, LinearLayout.LayoutParams(-1, -2))
        val recovery = LinearLayout(context)
        recovery.addView(action("Retry", "player-retry") { callbacks.onRetry(false) },
            LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(8) })
        recovery.addView(action("External player", "player-error-external") { callbacks.onExternal() },
            LinearLayout.LayoutParams(0, dp(48), 1f))
        errorPanel.addView(recovery, LinearLayout.LayoutParams(-1, -2))
        errorPanel.addView(action("Try software decoding", "player-retry-software", subtle = true) {
            callbacks.onRetry(true)
        }, LinearLayout.LayoutParams(-1, dp(48)))
        addView(errorContainer, LayoutParams(-1, -1))
        addView(loading, LayoutParams(dp(24), dp(24), Gravity.CENTER))
        addView(unlock, LayoutParams(dp(48), dp(48), Gravity.RIGHT or Gravity.CENTER_VERTICAL).apply {
            rightMargin = dp(16)
        })
        unlock.background = playerSurface(0xB8242424.toInt(), dp(24).toFloat())
        addView(feedback, LayoutParams(-2, -2, Gravity.CENTER))
        gestures.setOnClickListener {
            if (!released) { controls.tap(now()); updateVisibility() }
        }
        gestures.setOnTouchListener { _, event -> handleVideoTouch(event); true }
        seek.setOnTouchListener { _, event ->
            when {
                released -> true
                event.actionMasked == MotionEvent.ACTION_DOWN -> {
                    suppressCancelledTouch = false
                    false
                }
                suppressCancelledTouch -> true
                event.actionMasked == MotionEvent.ACTION_CANCEL -> {
                    suppressCancelledTouch = true
                    cancelActiveScrub(); updateVisibility(); true
                }
                else -> false
            }
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) {
                if (released) return
                dragging = true
                controls.seeking(true, now()); updateVisibility()
            }
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (released || !fromUser || !canSeek()) return
                val target = PlayerSeekMath.fromProgress(state.durationMs, progress)
                updateClock(target)
                if (!dragging) {
                    // Keyboard/accessibility changes never send onStopTrackingTouch.
                    controls.interact(now())
                    callbacks.onSeekTo(target)
                    updateVisibility()
                }
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                if (released || !dragging) return
                dragging = false
                controls.seeking(false, now())
                if (cancellingDrag) return
                if (canSeek()) {
                    callbacks.onSeekTo(PlayerSeekMath.fromProgress(state.durationMs, bar.progress))
                }
                updateVisibility()
            }
        })
        updateVisibility()
    }

    fun render(state: PlayerOverlayState) {
        if (released) return
        this.state = state
        controls.playback(state.playing, state.loading, state.error, state.pip, now())
        val displayTitle = state.title.ifBlank { "ReelBox" }
        if (title.text.toString() != displayTitle) title.text = displayTitle
        if (renderedPlaying != state.playing) {
            renderedPlaying = state.playing
            play.setImageDrawable(PlayerIcon(if (state.playing) "pause" else "play", intrinsicSize = dp(28)))
            play.contentDescription = if (state.playing) "Pause" else "Play"
        }
        play.isEnabled = !state.error
        syncSeekEnabled()
        rewind.isEnabled = state.seekable && !state.error; forward.isEnabled = rewind.isEnabled
        rewind.alpha = if (rewind.isEnabled) 1f else .4f
        forward.alpha = rewind.alpha
        val displaySpeed = "${state.speed.toString().removeSuffix(".0")}×"
        if (speed.text.toString() != displaySpeed) speed.text = displaySpeed
        if (!dragging) {
            seek.progress = if (state.durationMs > 0)
                (state.positionMs.toDouble() / state.durationMs * 10000).toInt().coerceIn(0, 10000) else 0
            updateClock(state.positionMs)
        }
        updateVisibility()
    }

    fun setMenuOpen(open: Boolean) {
        if (!released) { menuOpen = open; controls.menu(open, now()); updateVisibility() }
    }

    fun setForeground(foreground: Boolean) {
        if (!released) { this.foreground = foreground; controls.foreground(foreground, now()); updateVisibility() }
    }

    /** Inset controls, not scrims: their backgrounds must reach every edge. */
    fun setSafeInsets(left: Int, top: Int, right: Int, bottom: Int) {
        if (released) return
        if (safeInsets.left == left && safeInsets.top == top && safeInsets.right == right && safeInsets.bottom == bottom) return
        safeInsets.set(left, top, right, bottom)
        header.setPadding(left, top, right, 0)
        header.layoutParams = (header.layoutParams as LinearLayout.LayoutParams).apply { height = dp(48) + top }
        this.bottom.setPadding(left, 0, right, bottom)
        center.setPadding(left, 0, right, 0)
        // Center within the padded safe rectangle; asymmetric CENTER margins
        // translate by their full difference and can push recovery offscreen.
        errorContainer.setPadding(dp(20) + left, dp(56) + top, dp(20) + right, dp(8) + bottom)
        unlock.layoutParams = (unlock.layoutParams as LayoutParams).apply { rightMargin = dp(16) + right }
        updateVisibility()
    }

    fun release() {
        if (released) return
        // GestureDetector has its own pending taps; cancel them and level HUD.
        cancelLevelGesture()
        released = true
        levelControls = null
        levelGesture = 3
        controls.release()
        scheduledDeadline = null
        handler.removeCallbacksAndMessages(null)
        gestures.setOnTouchListener(null)
        gestures.setOnClickListener(null)
        seek.setOnSeekBarChangeListener(null)
        // Freeze the last frame until the activity detaches; release must not
        // flash a new chrome state or let a pending confirmed tap change it.
    }

    private fun updateClock(position: Long) {
        val elapsedText = playerTime(position)
        if (elapsed.text.toString() != elapsedText) {
            elapsed.text = elapsedText
            elapsed.contentDescription = "Elapsed $elapsedText"
        }
        val remainingText = if (state.durationMs > 0) "−${playerTime((state.durationMs - position).coerceAtLeast(0))}" else "—:—"
        if (remaining.text.toString() != remainingText) {
            remaining.text = remainingText
            remaining.contentDescription = if (state.durationMs > 0) "Remaining $remainingText" else "Remaining time unknown"
        }
    }

    private fun updateVisibility() {
        if (released) return
        if (!levelEligible()) cancelLevelGesture()
        syncSeekEnabled()
        gestures.visibility = if (state.pip) View.GONE else View.VISIBLE
        importantForAccessibility = if (state.pip) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        chrome.visibility = if (controls.chromeVisible && !state.pip) View.VISIBLE else View.GONE
        unlock.visibility = if (controls.unlockVisible && !state.pip) View.VISIBLE else View.GONE
        loading.visibility = if (state.loading && !state.error && !state.pip && !controls.locked) View.VISIBLE else View.GONE
        errorScroll.visibility = if (state.error && !state.pip) View.VISIBLE else View.GONE
        errorContainer.visibility = errorScroll.visibility
        errorPanel.visibility = errorScroll.visibility
        transport.visibility = if (state.error) View.GONE else View.VISIBLE
        bottom.visibility = if (state.error) View.GONE else View.VISIBLE
        if (state.pip || controls.locked || state.error) feedback.visibility = View.GONE
        val loadingGravity = if (controls.chromeVisible) Gravity.TOP or Gravity.RIGHT else Gravity.CENTER
        val loadingTop = if (controls.chromeVisible) dp(12) + safeInsets.top else 0
        val loadingRight = if (controls.chromeVisible) dp(60) + safeInsets.right else 0
        val loadingParams = loading.layoutParams as LayoutParams
        if (loadingParams.gravity != loadingGravity || loadingParams.topMargin != loadingTop || loadingParams.rightMargin != loadingRight) {
            loadingParams.gravity = loadingGravity
            loadingParams.topMargin = loadingTop
            loadingParams.rightMargin = loadingRight
            loading.layoutParams = loadingParams
        }
        if (scheduledDeadline != controls.deadlineMs) {
            handler.removeCallbacks(hide)
            scheduledDeadline = controls.deadlineMs
            scheduledDeadline?.let { handler.postDelayed(hide, (it - now()).coerceAtLeast(0)) }
        }
    }

    private fun canSeek() = state.seekable && state.durationMs > 0 && !state.error && !state.pip && !controls.locked

    private fun levelEligible() = !released && foreground && !menuOpen && !state.pip && !state.error && !controls.locked

    private fun cancelLevelGesture() {
        levelGesture = 3
        val cancel = MotionEvent.obtain(now(), now(), MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        try { detector.onTouchEvent(cancel) } finally { cancel.recycle() }
        handler.removeCallbacks(hideFeedback)
        feedback.visibility = View.GONE
    }

    private fun handleVideoTouch(event: MotionEvent) {
        if (released) return
        if (!levelEligible() || event.pointerCount != 1 || event.actionMasked == MotionEvent.ACTION_CANCEL ||
            event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            cancelLevelGesture(); return
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y
                brightnessGesture = downX < gestures.width / 2f
                levelGesture = 1
                detector.onTouchEvent(event)
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = abs(event.x - downX)
                val dy = abs(event.y - downY)
                if (levelGesture == 1 && maxOf(dx, dy) > touchSlop) {
                    if (dy > dx * 1.5f) {
                        val start = levelControls?.read(brightnessGesture)
                        if (start == null || !start.isFinite() || levelGesture != 1 || !levelEligible()) {
                            cancelLevelGesture(); return
                        }
                        cancelLevelGesture()
                        initialLevel = start
                        levelGesture = 2
                    } else { cancelLevelGesture(); return }
                }
                if (levelGesture == 2) {
                    val value = (initialLevel + (downY - event.y) / (gestures.height * .6f).coerceAtLeast(1f)).coerceIn(0f, 1f)
                    val actual = levelControls?.write(brightnessGesture, value) ?: return
                    if (levelGesture != 2 || !levelEligible() || !actual.isFinite()) return
                    feedback.text = "${if (brightnessGesture) "Brightness" else "Volume"} ${(actual.coerceIn(0f, 1f) * 100).roundToInt()}%"
                    feedback.layoutParams = (feedback.layoutParams as LayoutParams).apply { gravity = Gravity.CENTER }
                    feedback.visibility = View.VISIBLE
                    handler.removeCallbacks(hideFeedback)
                    handler.postDelayed(hideFeedback, 700)
                }
            }
            MotionEvent.ACTION_UP -> {
                if (levelGesture == 1) detector.onTouchEvent(event)
                levelGesture = 0
            }
        }
    }

    private fun syncSeekEnabled() {
        if (!canSeek()) cancelActiveScrub()
        seek.isEnabled = canSeek()
    }

    private fun cancelActiveScrub() {
        if (!dragging || cancellingDrag) return
        // Parent touch targets can outlive a disabled/hidden SeekBar. Consume
        // the rest of this finger stream even if playback recovers before UP;
        // only a fresh DOWN may rearm touch seeking. Non-touch input is separate.
        suppressCancelledTouch = true
        cancellingDrag = true
        val cancel = MotionEvent.obtain(now(), now(), MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        try {
            // AbsSeekBar must see CANCEL while still enabled to clear its own
            // tracking state. Its onStop callback is cancellation, never a seek.
            seek.onTouchEvent(cancel)
        } finally {
            cancel.recycle()
            seek.isPressed = false
            dragging = false
            controls.seeking(false, now())
            cancellingDrag = false
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Resolve responsive sizes before children measure, including inset-only
        // changes where onSizeChanged would not run (rotation/PiP transitions).
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val size = if (h - safeInsets.top - safeInsets.bottom < dp(240)) dp(48) else dp(64)
        val playParams = play.layoutParams as LinearLayout.LayoutParams
        if (playParams.width != size || playParams.height != size) {
            play.layoutParams = playParams.apply { width = size; height = size }
        }
        val errorWidth = (w - safeInsets.left - safeInsets.right - dp(40)).coerceAtMost(dp(440)).coerceAtLeast(0)
        val errorParams = errorScroll.layoutParams as LayoutParams
        if (errorParams.width != errorWidth) errorScroll.layoutParams = errorParams.apply { width = errorWidth }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun icon(kind: String, description: String, viewTag: String, action: () -> Unit) = ImageView(context).apply {
        tag = viewTag
        contentDescription = description
        setImageDrawable(PlayerIcon(kind, intrinsicSize = dp(24)))
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(12), dp(12), dp(12), dp(12))
        background = RippleDrawable(ColorStateList.valueOf(0x35FFFFFF), null, playerSurface(Color.WHITE, dp(24).toFloat()))
        isFocusable = true
        setOnClickListener {
            if (!released && !state.pip && (!controls.locked || viewTag == "player-unlock")) {
                controls.interact(now()); action(); if (!released) updateVisibility()
            }
        }
    }

    private fun action(text: String, viewTag: String, subtle: Boolean = false, action: () -> Unit) = label(if (subtle) 12f else 14f).apply {
        tag = viewTag; this.text = text; contentDescription = text
        gravity = Gravity.CENTER; maxLines = 2
        setPadding(dp(8), dp(4), dp(8), dp(4))
        setTextColor(if (subtle) 0xFFBDBDBD.toInt() else Color.WHITE)
        if (!subtle) background = playerSurface(0xFF3A3A3A.toInt(), dp(12).toFloat())
        isFocusable = true
        setOnClickListener {
            if (!released && !state.pip) {
                controls.interact(now()); action(); if (!released) updateVisibility()
            }
        }
    }
    private fun label(size: Float) = TextView(context).apply {
        textSize = size; setTextColor(Color.WHITE)
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        includeFontPadding = false
    }
    private fun scrim(top: Boolean) = GradientDrawable(
        if (top) GradientDrawable.Orientation.TOP_BOTTOM else GradientDrawable.Orientation.BOTTOM_TOP,
        intArrayOf(0xC9000000.toInt(), 0x00000000),
    )
    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
    private fun now() = SystemClock.uptimeMillis()

    companion object { private val CORAL = Color.rgb(255, 130, 118) }
}

private fun playerTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return if (seconds >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    else String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
}

internal fun playerSurface(color: Int, radius: Float) = GradientDrawable().apply {
    setColor(color); cornerRadius = radius
}

/** One consistent 24-unit, rounded 1.7-unit stroke family; no font glyph icons. */
internal class PlayerIcon(
    private val kind: String,
    private val tint: Int = Color.WHITE,
    private val intrinsicSize: Int = 24,
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint; style = Paint.Style.STROKE; strokeWidth = 1.7f
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    override fun draw(canvas: Canvas) {
        canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.scale(bounds.width() / 24f, bounds.height() / 24f)
        fun line(vararg coordinates: Float) {
            val path = Path(); path.moveTo(coordinates[0], coordinates[1])
            for (i in 2 until coordinates.size step 2) path.lineTo(coordinates[i], coordinates[i + 1])
            canvas.drawPath(path, paint)
        }
        when (kind) {
            "play" -> line(9f, 5f, 19f, 12f, 9f, 19f, 9f, 5f)
            "pause" -> { line(8f, 5f, 8f, 19f); line(16f, 5f, 16f, 19f) }
            "back" -> { line(14f, 5f, 7f, 12f, 14f, 19f); line(7f, 12f, 21f, 12f) }
            "external" -> {
                line(14f, 4f, 21f, 4f, 21f, 11f); line(21f, 4f, 11f, 14f)
                line(10f, 5f, 4f, 5f, 4f, 20f, 19f, 20f, 19f, 14f)
            }
            "pip" -> { canvas.drawRoundRect(3f, 5f, 21f, 19f, 1f, 1f, paint); canvas.drawRect(12f, 11f, 18f, 16f, paint) }
            "lock", "unlock" -> {
                canvas.drawRoundRect(5f, 10f, 19f, 21f, 2f, 2f, paint)
                if (kind == "lock") canvas.drawArc(8f, 2f, 16f, 13f, 180f, 180f, false, paint)
                else canvas.drawArc(8f, 2f, 18f, 13f, 180f, 150f, false, paint)
                line(12f, 14f, 12f, 17f)
            }
            "settings" -> {
                line(4f, 7f, 20f, 7f); line(4f, 17f, 20f, 17f)
                canvas.drawCircle(9f, 7f, 3f, Paint(paint).apply { style = Paint.Style.FILL; color = 0xFF242424.toInt() })
                canvas.drawCircle(9f, 7f, 3f, paint)
                canvas.drawCircle(15f, 17f, 3f, Paint(paint).apply { style = Paint.Style.FILL; color = 0xFF242424.toInt() })
                canvas.drawCircle(15f, 17f, 3f, paint)
            }
            "rewind", "forward" -> {
                canvas.save()
                if (kind == "forward") { canvas.translate(24f, 0f); canvas.scale(-1f, 1f) }
                canvas.drawArc(4f, 4f, 21f, 21f, -105f, 285f, false, paint)
                line(4f, 3f, 4f, 9f, 10f, 9f)
                canvas.restore()
                // Numerals are paths, not device-dependent emoji/icon glyphs.
                line(9f, 12f, 10f, 11f, 10f, 17f)
                canvas.drawRoundRect(13f, 11f, 17f, 17f, 1.5f, 1.5f, paint)
            }
            "check" -> line(5f, 12f, 10f, 17f, 20f, 7f)
            "close" -> { line(6f, 6f, 18f, 18f); line(18f, 6f, 6f, 18f) }
        }
        canvas.restore()
    }
    override fun getIntrinsicWidth() = intrinsicSize
    override fun getIntrinsicHeight() = intrinsicSize
    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
    @Suppress("OVERRIDE_DEPRECATION") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Bottom-anchored native sheet, scrollable at small landscape heights/font sizes. */
internal fun playerChoiceSheet(
    context: Context, title: String, values: List<String>, selected: Int,
    dismissed: () -> Unit, pick: (Int) -> Unit,
): Dialog {
    fun dp(value: Int) = (value * context.resources.displayMetrics.density + .5f).toInt()
    val dialog = Dialog(context)
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
    val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(8), dp(12), dp(12))
        background = playerSurface(0xFF242424.toInt(), dp(20).toFloat())
    }
    val heading = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    heading.addView(TextView(context).apply {
        text = title; textSize = 18f; setTextColor(Color.WHITE)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dp(12), 0, dp(8), 0)
    }, LinearLayout.LayoutParams(0, -2, 1f))
    heading.addView(ImageView(context).apply {
        contentDescription = "Close settings"
        setImageDrawable(PlayerIcon("close", intrinsicSize = dp(24))); setPadding(dp(12), dp(12), dp(12), dp(12))
        isFocusable = true; setOnClickListener { dialog.dismiss() }
    }, LinearLayout.LayoutParams(dp(48), dp(48)))
    panel.addView(heading, LinearLayout.LayoutParams(-1, -2))
    val choices = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    values.forEachIndexed { index, value ->
        val checked = index == selected
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = playerSurface(if (checked) 0xFF333333.toInt() else 0xFF242424.toInt(), dp(12).toFloat())
            contentDescription = "$value${if (checked) ", selected" else ""}"
            isSelected = checked; isFocusable = true
            setOnClickListener { dialog.dismiss(); pick(index) }
        }
        row.addView(TextView(context).apply {
            text = value; textSize = 15f; setTextColor(Color.WHITE)
            setPadding(0, 0, dp(12), 0)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(ImageView(context).apply {
            if (checked) setImageDrawable(PlayerIcon("check", Color.rgb(255, 130, 118)))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(24), dp(24)))
        choices.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
    }
    panel.addView(ScrollView(context).apply { addView(choices) }, LinearLayout.LayoutParams(-1, 0, 1f))
    dialog.setContentView(panel)
    dialog.setOnDismissListener { dismissed() }
    dialog.window?.apply {
        setBackgroundDrawableResource(android.R.color.transparent)
        addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        setDimAmount(.55f)
        setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        val metrics = context.resources.displayMetrics
        val contentHeight = dp(76 + values.size * 60)
        setLayout((metrics.widthPixels - dp(24)).coerceAtMost(dp(560)),
            contentHeight.coerceAtMost((metrics.heightPixels * .82f).toInt()))
    }
    dialog.show()
    return dialog
}
