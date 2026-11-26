package org.reelbox.reelbox.tests

import org.reelbox.reelbox.PlayerControlsState
import org.reelbox.reelbox.PlayerMenuSession
import org.reelbox.reelbox.PlayerSeekMath
import java.math.BigInteger

private var passed = 0
private var failed = 0
private fun case(name: String, run: () -> Unit) {
    try {
        run()
        passed++
        println("PASS $name")
    } catch (failure: Throwable) {
        failed++
        println("FAIL $name: ${failure.message}")
    }
}
private fun expect(value: Boolean, message: String) { check(value) { message } }

fun main() {
    case("playing idle hides at precisely 3000ms; progress renders preserve deadline") {
        val controls = PlayerControlsState()
        controls.playback(playing = true, loading = false, error = false, pip = false, now = 0)
        for (now in listOf(500L, 1000L, 2000L, 2999L)) {
            controls.playback(true, false, false, false, now)
            controls.tick(now)
            expect(controls.chromeVisible, "progress render hid controls before deadline")
        }
        controls.tick(3000)
        expect(!controls.chromeVisible, "idle playback did not hide")
        controls.playback(true, false, false, false, 3500)
        expect(!controls.chromeVisible, "progress render reopened controls")
    }
    case("buffering does not force chrome or consume the playing deadline") {
        val controls = PlayerControlsState()
        controls.playback(true, true, false, false, 0)
        controls.tick(5000)
        expect(controls.chromeVisible, "initial buffering hid controls before actual playback")
        controls.playback(true, false, false, false, 6000)
        controls.tick(8999)
        expect(controls.chromeVisible, "buffering consumed playback idle time")
        controls.tick(9000)
        expect(!controls.chromeVisible, "playback did not hide after buffering")
    }
    case("PiP suppresses chrome and cancels timers; exit restores controls") {
        val controls = PlayerControlsState()
        controls.playback(true, false, false, true, 0)
        expect(!controls.chromeVisible, "PiP retained controls")
        expect(controls.deadlineMs == null, "PiP retained timer")
        controls.playback(true, false, false, false, 5000)
        expect(controls.chromeVisible, "PiP exit did not restore controls")
    }
    case("error reveals recovery after idle hide") {
        val controls = PlayerControlsState()
        controls.playback(true, false, false, false, 0)
        controls.tick(3000)
        controls.playback(false, false, true, false, 4000)
        expect(controls.chromeVisible, "error recovery remained hidden")
        expect(controls.deadlineMs == null, "error scheduled auto hide")
    }
    case("manual tap hides paused and loading controls without reopening on ticks") {
        for (loading in listOf(false, true)) {
            val controls = PlayerControlsState()
            controls.playback(false, loading, false, false, 0)
            controls.tap(100)
            expect(!controls.chromeVisible, "manual tap did not hide paused/loading chrome")
            controls.playback(false, loading, false, false, 1000)
            expect(!controls.chromeVisible, "render reopened manually hidden controls")
            controls.tap(1200)
            expect(controls.chromeVisible, "manual tap did not restore controls")
        }
    }
    case("seeking and menus hold visibility then restart idle timeout on release") {
        for (menu in listOf(false, true)) {
            val controls = PlayerControlsState()
            controls.playback(true, false, false, false, 0)
            if (menu) controls.menu(true, 2500) else controls.seeking(true, 2500)
            controls.tick(12000)
            expect(controls.chromeVisible && controls.deadlineMs == null, "active interaction auto hid")
            if (menu) controls.menu(false, 12000) else controls.seeking(false, 12000)
            controls.tick(14999)
            expect(controls.chromeVisible, "interaction release did not grant full idle interval")
            controls.tick(15000)
            expect(!controls.chromeVisible, "interaction release never auto hid")
        }
    }
    case("lock suppresses controls, unlock restores, error always unlocks recovery") {
        val controls = PlayerControlsState()
        controls.playback(true, false, false, false, 0)
        controls.lock(true, 100)
        expect(controls.locked && !controls.chromeVisible, "lock retained chrome")
        controls.tap(200)
        expect(!controls.chromeVisible, "tap bypassed lock")
        controls.lock(false, 300)
        expect(controls.chromeVisible && !controls.locked, "unlock did not restore controls")
        controls.lock(true, 400)
        controls.playback(false, false, true, false, 500)
        expect(!controls.locked && controls.chromeVisible, "error recovery trapped behind lock")
    }
    case("PiP suppresses lock affordance and ignores video interaction") {
        val controls = PlayerControlsState()
        controls.playback(true, false, false, false, 0)
        controls.lock(true, 100)
        controls.playback(true, false, false, true, 200)
        controls.tap(300)
        expect(!controls.chromeVisible && !controls.unlockVisible, "PiP overlay leakage")
    }
    case("background and release cancel scheduling; release ignores all later events") {
        val controls = PlayerControlsState()
        controls.playback(true, false, false, false, 0)
        controls.foreground(false, 500)
        expect(controls.deadlineMs == null, "background timer remained live")
        controls.foreground(true, 7000)
        expect(controls.deadlineMs == 10000L, "foreground did not grant fresh idle interval")
        controls.release()
        controls.tap(9000)
        controls.playback(true, false, true, false, 10000)
        controls.foreground(true, 12000)
        expect(controls.deadlineMs == null && !controls.chromeVisible, "released policy scheduled or reopened")
    }
    case("explicit control interaction renews timeout; overlapping holds release independently") {
        val controls = PlayerControlsState()
        controls.playback(true, false, false, false, 0)
        controls.interact(2500)
        controls.tick(3000)
        expect(controls.chromeVisible, "button interaction failed to renew timeout")
        controls.seeking(true, 4000)
        controls.menu(true, 4200)
        controls.seeking(false, 5000)
        expect(controls.deadlineMs == null, "seek completion ignored open menu")
        controls.menu(false, 6000)
        expect(controls.deadlineMs == 9000L, "last hold release did not restart timer")
    }
    case("old sheet dismissal cannot end a newer sheet's visibility hold") {
        val menus = PlayerMenuSession()
        val old = menus.open()
        val current = menus.open()
        expect(!menus.close(old), "late old onDismiss cleared the new sheet hold")
        expect(menus.close(current), "current sheet could not release its hold")
        expect(!menus.close(current), "duplicate dismissal released a hold twice")
    }
    case("normal progress conversion preserves floor millisecond targets") {
        expect(PlayerSeekMath.fromProgress(120_000, 2500) == 30_000L, "normal quarter seek")
        expect(PlayerSeekMath.fromProgress(123_457, 3333) == 41_148L, "fractional millisecond flooring")
    }
    case("accepted native maximum duration reaches exact end without overflow") {
        val duration = Long.MAX_VALUE / 1000L
        expect(PlayerSeekMath.fromProgress(duration, 10000) == duration, "native maximum wrapped before clamp")
    }
    case("full Long duration progress matches arbitrary precision across boundaries") {
        for (duration in listOf(0L, 1L, 9999L, 10_001L, Long.MAX_VALUE / 1000, Long.MAX_VALUE)) {
            for (progress in listOf(0, 1, 3333, 5000, 9999, 10000)) {
                val expected = BigInteger.valueOf(duration).multiply(BigInteger.valueOf(progress.toLong()))
                    .divide(BigInteger.valueOf(10000)).toLong()
                expect(PlayerSeekMath.fromProgress(duration, progress) == expected,
                    "duration=$duration progress=$progress expected=$expected")
            }
        }
    }
    case("progress clamps invalid duration and out-of-range thumb values") {
        expect(PlayerSeekMath.fromProgress(-1, 5000) == 0L, "negative duration")
        expect(PlayerSeekMath.fromProgress(Long.MIN_VALUE, 10000) == 0L, "minimum duration")
        expect(PlayerSeekMath.fromProgress(120_000, -1) == 0L, "negative progress")
        expect(PlayerSeekMath.fromProgress(120_000, Int.MAX_VALUE) == 120_000L, "oversized progress")
    }
    case("relative seek saturates rather than wrapping and clamps negative positions") {
        expect(PlayerSeekMath.relative(30_000, 10_000) == 40_000L, "normal forward")
        expect(PlayerSeekMath.relative(30_000, -10_000) == 20_000L, "normal rewind")
        expect(PlayerSeekMath.relative(Long.MAX_VALUE - 5, 10_000) == Long.MAX_VALUE, "positive overflow")
        expect(PlayerSeekMath.relative(Long.MAX_VALUE, Long.MAX_VALUE) == Long.MAX_VALUE, "max delta overflow")
        expect(PlayerSeekMath.relative(5, Long.MIN_VALUE) == 0L, "rewind below zero")
        expect(PlayerSeekMath.relative(-5, 10) == 10L, "negative starting position")
    }
    println("Player controls: $passed tests passed; $failed failed")
    check(failed == 0) { "$failed controls regression(s) failed" }
}
