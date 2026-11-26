package org.reelbox.reelbox

/** Distinguishes asynchronous dismissal callbacks from replaced native sheets. */
class PlayerMenuSession {
    private var current: Any? = null
    fun open(): Any = Any().also { current = it }
    fun close(owner: Any): Boolean {
        if (current !== owner) return false
        current = null
        return true
    }
}

/** Timeline conversion shared by native controls and relative seek callbacks. */
object PlayerSeekMath {
    fun fromProgress(durationMs: Long, progress: Int): Long {
        val duration = durationMs.coerceAtLeast(0)
        val fraction = progress.coerceIn(0, 10000).toLong()
        // Each product is bounded independently; duration * fraction may overflow.
        return (duration / 10000L) * fraction + (duration % 10000L) * fraction / 10000L
    }

    fun relative(positionMs: Long, deltaMs: Long): Long {
        val position = positionMs.coerceAtLeast(0)
        return if (deltaMs > 0 && position > Long.MAX_VALUE - deltaMs) Long.MAX_VALUE
        else (position + deltaMs).coerceAtLeast(0)
    }
}

/**
 * Deterministic chrome policy. No Android dependency, wall clock, or timer.
 * The view supplies monotonic milliseconds and schedules only [deadlineMs].
 * Playback snapshots do not count as interaction and cannot extend a deadline.
 */
class PlayerControlsState {
    private var visible = true
    private var playing = false
    private var loading = false
    private var error = false
    private var pip = false
    private var inForeground = true
    private var seeking = false
    private var menuOpen = false
    private var released = false
    var locked = false
        private set
    val chromeVisible: Boolean get() = visible && !pip && !locked && !released
    val unlockVisible: Boolean get() = locked && !pip && !released
    var deadlineMs: Long? = null
        private set

    fun playback(playing: Boolean, loading: Boolean, error: Boolean, pip: Boolean, now: Long) {
        if (released) return
        val exitingPip = this.pip && !pip
        val newError = error && !this.error
        this.playing = playing
        this.loading = loading
        this.error = error
        this.pip = pip
        if (exitingPip || newError) visible = true
        if (newError) { locked = false; seeking = false; menuOpen = false }
        schedule(now)
    }

    fun tap(now: Long) {
        if (released || pip || locked || error || seeking || menuOpen) return
        visible = !visible
        deadlineMs = null
        schedule(now)
    }

    fun interact(now: Long) {
        if (released || pip || locked) return
        visible = true
        deadlineMs = null
        schedule(now)
    }

    fun menu(open: Boolean, now: Long) {
        if (released || menuOpen == open) return
        menuOpen = open
        if (open) visible = true
        deadlineMs = null
        schedule(now)
    }

    fun seeking(active: Boolean, now: Long) {
        if (released || seeking == active) return
        seeking = active
        if (active) visible = true
        deadlineMs = null
        schedule(now)
    }

    fun lock(locked: Boolean, now: Long) {
        if (released || pip || error) return
        this.locked = locked
        visible = !locked
        deadlineMs = null
        schedule(now)
    }

    fun foreground(foreground: Boolean, now: Long) {
        if (released || inForeground == foreground) return
        inForeground = foreground
        deadlineMs = null
        schedule(now)
    }

    fun tick(now: Long) {
        if (!released && deadlineMs?.let { now >= it } == true) {
            visible = false
            deadlineMs = null
        }
    }

    fun release() {
        released = true
        visible = false
        deadlineMs = null
    }

    private fun schedule(now: Long) {
        if (!playing || loading || error || pip || locked || seeking || menuOpen || !inForeground || !chromeVisible) {
            deadlineMs = null
        } else if (deadlineMs == null) deadlineMs = now + 3000L
    }
}
