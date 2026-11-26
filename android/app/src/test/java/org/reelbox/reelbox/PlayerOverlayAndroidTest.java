package org.reelbox.reelbox;

import static org.junit.Assert.*;

import android.app.Activity;
import android.graphics.Rect;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.SeekBar;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;

/**
 * Host-side tests of the actual native view, not a policy model or source-string checks.
 * PAUSED gives deterministic main Handler/gesture timing. LEGACY tests real Android view
 * geometry and touch dispatch, NOT device pixels, native Skia, video decoding or PiP OS UI.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, qualifiers = "w360dp-h780dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
public class PlayerOverlayAndroidTest {
    private ActivityController<Activity> controller;
    private PlayerOverlayView overlay;
    private RecordingCallbacks callbacks;
    private int width = 360;
    private int height = 780;
    private boolean released;

    private static final class RecordingCallbacks implements PlayerOverlayView.Callbacks {
        int closes, toggles, settings, external, pip;
        final List<Long> relative = new ArrayList<>();
        final List<Long> absolute = new ArrayList<>();
        final List<Long> absoluteAt = new ArrayList<>();
        final List<Boolean> retries = new ArrayList<>();
        Runnable closeHook, relativeHook;
        @Override public void onClose() { closes++; if (closeHook != null) closeHook.run(); }
        @Override public void onTogglePlayback() { toggles++; }
        @Override public void onSeekRelative(long deltaMs) {
            relative.add(deltaMs);
            if (relativeHook != null) relativeHook.run();
        }
        @Override public void onSeekTo(long positionMs) {
            absoluteAt.add(SystemClock.uptimeMillis());
            absolute.add(positionMs);
        }
        @Override public void onSettings() { settings++; }
        @Override public void onExternal() { external++; }
        @Override public void onRetry(boolean software) { retries.add(software); }
        @Override public void onPictureInPicture() { pip++; }
        int actionCount() {
            return closes + toggles + settings + external + pip
                    + relative.size() + absolute.size() + retries.size();
        }
    }

    @Before public void createRealAttachedOverlay() {
        controller = Robolectric.buildActivity(Activity.class);
        controller.get().setTheme(android.R.style.Theme_Material_NoActionBar);
        controller.setup().visible();
        callbacks = new RecordingCallbacks();
        overlay = new PlayerOverlayView(controller.get(), callbacks);
        controller.get().setContentView(overlay);
        overlay.setForeground(true);
        overlay.render(state(true, false, false));
        layout(360, 780);
        tagged("player-video-gestures");
    }

    @After public void destroyRealAttachedOverlay() {
        if (overlay != null && !released) overlay.release();
        if (controller != null) controller.pause().stop().destroy();
    }

    private PlayerOverlayState state(boolean playing, boolean error, boolean pip) {
        return stateAt(30_000L, playing, error, pip);
    }

    private PlayerOverlayState stateAt(long position, boolean playing, boolean error, boolean pip) {
        return new PlayerOverlayState("A long title — عنوان فارسی برای آزمایش رابط ویدیو",
                position, 120_000L, playing, false, error, true, 1.0f, pip);
    }

    private void layout(int w, int h) {
        width = w; height = h;
        overlay.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        overlay.layout(0, 0, w, h);
    }

    private View tagged(String tag) {
        View result = overlay.findViewWithTag(tag);
        assertNotNull("Required real view tag missing: " + tag, result);
        return result;
    }

    private boolean visible(View view) {
        for (View node = view; node != null; ) {
            if (node.getVisibility() != View.VISIBLE || node.getAlpha() <= 0f) return false;
            if (node == overlay) return true;
            node = node.getParent() instanceof View ? (View) node.getParent() : null;
        }
        return false;
    }

    private void assertChrome(boolean expected) {
        assertEquals("Chrome visibility", expected, visible(tagged("player-controls")));
    }

    private PlayerControlsState controls() {
        try {
            java.lang.reflect.Field field = overlay.getClass().getDeclaredField("controls");
            field.setAccessible(true);
            return (PlayerControlsState) field.get(overlay);
        } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
    }

    private void idle(long milliseconds) {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(milliseconds));
    }

    private void idleUntil(long uptime) {
        long remaining = uptime - SystemClock.uptimeMillis();
        if (remaining > 0) idle(remaining);
    }

    private Rect bounds(View child) {
        Rect rect = new Rect(0, 0, child.getWidth(), child.getHeight());
        overlay.offsetDescendantRectToMyCoords(child, rect);
        return rect;
    }

    private void dispatch(int action, float x, float y, long downTime) {
        MotionEvent event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0);
        try { overlay.dispatchTouchEvent(event); }
        finally { event.recycle(); }
    }

    private void rawTap(float x, float y) {
        long down = SystemClock.uptimeMillis();
        dispatch(MotionEvent.ACTION_DOWN, x, y, down);
        idle(16);
        dispatch(MotionEvent.ACTION_UP, x, y, down);
        // Android View posts PerformClick at the current uptime; drain it without
        // advancing through GestureDetector's delayed single-tap confirmation.
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private void tapVideo() {
        // Away from header, transport buttons, unlock button and bottom scrub bar.
        rawTap(width * 0.17f, height * 0.27f);
        idle(ViewConfiguration.getDoubleTapTimeout() + 40L);
    }

    private void doubleTapVideo(float fraction) {
        rawTap(width * fraction, height * 0.32f);
        idle(70);
        rawTap(width * fraction, height * 0.32f);
        idle(ViewConfiguration.getDoubleTapTimeout() + 40L);
    }

    private void tapControl(String tag) {
        layout(width, height);
        View target = tagged(tag);
        assertTrue("Control is not visible: " + tag, visible(target));
        assertTrue("Control disabled: " + tag, target.isEnabled());
        Rect rect = bounds(target);
        assertTrue("Control has no touch area: " + tag + " " + rect, rect.width() > 0 && rect.height() > 0);
        rawTap(rect.exactCenterX(), rect.exactCenterY());
    }

    @Test public void videoSingleTapHidesAndShowsChrome() {
        assertChrome(true);
        tapVideo();
        assertChrome(false);
        tapVideo();
        assertChrome(true);
    }

    @Test public void playingAutoHidesAtThreeSeconds() {
        idle(2999);
        assertChrome(true);
        idle(2);
        assertChrome(false);
    }

    @Test public void progressRendersDoNotExtendIdleDeadline() {
        idle(1000);
        overlay.render(stateAt(31_000L, true, false, false));
        idle(1000);
        overlay.render(stateAt(32_000L, true, false, false));
        idle(1001);
        assertChrome(false);
    }

    @Test public void progressRenderNeverReshowsHiddenChrome() {
        tapVideo();
        assertChrome(false);
        overlay.render(stateAt(31_000L, true, false, false));
        layout(width, height);
        assertChrome(false);
        idle(4000);
        assertChrome(false);
    }

    @Test public void scrubHoldsTimerAndReleaseResumesIt() {
        View seek = tagged("player-seek");
        assertTrue("Real native SeekBar required", seek instanceof SeekBar);
        idle(2000);
        // Window traversal can change attached-view bounds. Resolve the live
        // touch target AFTER idling, not from a stale pre-traversal rectangle.
        Rect rect = bounds(seek);
        float y = rect.exactCenterY();
        float x = rect.left + rect.width() * 0.35f;
        long down = SystemClock.uptimeMillis();
        dispatch(MotionEvent.ACTION_DOWN, x, y, down);
        dispatch(MotionEvent.ACTION_MOVE, x + rect.width() * 0.10f, y, down);
        assertTrue("Real SeekBar must receive and track the touch", seek.isPressed());
        assertTrue("Finger tracking must only preview until UP", callbacks.absolute.isEmpty());
        idle(4500);
        assertChrome(true);
        long stoppedAt = SystemClock.uptimeMillis();
        dispatch(MotionEvent.ACTION_UP, x + rect.width() * 0.10f, y, down);
        assertEquals("Finger UP commits exactly once", 1, callbacks.absolute.size());
        long position = callbacks.absolute.get(callbacks.absolute.size() - 1);
        assertTrue("Seek target must be within duration: " + position, position >= 0 && position <= 120_000L);
        Long deadline = controls().getDeadlineMs();
        assertEquals("Production idle interval stays exactly 3000ms", Long.valueOf(callbacks.absoluteAt.get(0) + 3000), deadline);
        // Android's pressed/ripple traversal advances Robolectric uptime during UP
        // (observed +15ms). Relative idleFor(2999) AFTER UP crossed the deadline.
        // Assert against the production monotonic deadline, without widening it.
        System.out.println("SCRUB_CLOCK stoppedAt=" + stoppedAt + " afterUp=" + SystemClock.uptimeMillis()
                + " deadline=" + deadline);
        idleUntil(deadline - 1);
        assertChrome(true);
        idleUntil(deadline);
        assertChrome(false);
        assertEquals(1, callbacks.absolute.size());
    }

    @Test public void errorCancelsActiveScrubWithoutCommittingAndRetryRecovers() {
        assertCancelledScrubRecovers("error");
    }

    @Test public void seekabilityLossCancelsActiveScrubWithoutCommitting() {
        assertCancelledScrubRecovers("unseekable");
    }

    @Test public void pipCancelsActiveScrubWithoutCommitting() {
        assertCancelledScrubRecovers("pip");
    }

    @Test public void lockCancelsActiveScrubWithoutCommitting() {
        assertCancelledScrubRecovers("lock");
    }

    @Test public void seekabilityRecoveryBeforeFingerUpCannotCommitCancelledScrub() {
        assertRecoveryBeforeFingerUp("unseekable", false);
    }

    @Test public void errorRecoveryBeforeFingerUpCannotCommitCancelledScrub() {
        assertRecoveryBeforeFingerUp("error", false);
    }

    @Test public void pipRecoveryBeforeFingerUpCannotCommitCancelledScrub() {
        assertRecoveryBeforeFingerUp("pip", false);
    }

    @Test public void unlockBeforeFingerUpCannotCommitCancelledScrub() {
        assertRecoveryBeforeFingerUp("lock", false);
    }

    @Test public void cancelledTouchSuppressionDoesNotBlockAccessibilitySeeking() {
        assertRecoveryBeforeFingerUp("unseekable", true);
    }

    private void assertRecoveryBeforeFingerUp(String interruption, boolean accessibility) {
        idle(1000);
        SeekBar seek = (SeekBar) tagged("player-seek");
        Rect rect = bounds(seek);
        float x = rect.left + rect.width() * .35f;
        float y = rect.exactCenterY();
        long down = SystemClock.uptimeMillis();
        dispatch(MotionEvent.ACTION_DOWN, x, y, down);
        dispatch(MotionEvent.ACTION_MOVE, x + rect.width() * .15f, y, down);
        assertTrue("Fixture must start actual native tracking", seek.isPressed());
        assertTrue(callbacks.absolute.isEmpty());
        if (interruption.equals("lock")) tagged("player-lock").performClick();
        else overlay.render(new PlayerOverlayState("Interrupted", 45_000L, 120_000L,
                true, false, interruption.equals("error"), !interruption.equals("unseekable"),
                1f, interruption.equals("pip")));
        assertFalse(seek.isPressed());
        if (interruption.equals("lock")) tagged("player-unlock").performClick();
        // Recover WHILE the original finger is still down: its parent touch
        // target must not be allowed to restart native tracking on MOVE or UP.
        overlay.render(stateAt(75_000L, true, false, false));
        layout(width, height);
        assertTrue(seek.isEnabled());
        if (accessibility) {
            assertTrue(seek.performAccessibilityAction(
                    android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null));
            assertEquals("Non-touch seeking remains immediate", 1, callbacks.absolute.size());
            callbacks.absolute.clear();
        }
        dispatch(MotionEvent.ACTION_MOVE, x + rect.width() * .25f, y, down);
        assertFalse("Cancelled finger cannot restart native tracking after recovery", seek.isPressed());
        dispatch(MotionEvent.ACTION_UP, x + rect.width() * .25f, y, down);
        assertTrue("Cancelled finger cannot commit after recovery", callbacks.absolute.isEmpty());
        assertFalse(seek.isPressed());
        rect = bounds(seek);
        long freshDown = SystemClock.uptimeMillis();
        float freshX = rect.left + rect.width() * .3f;
        dispatch(MotionEvent.ACTION_DOWN, freshX, rect.exactCenterY(), freshDown);
        dispatch(MotionEvent.ACTION_MOVE, freshX + rect.width() * .2f, rect.exactCenterY(), freshDown);
        assertTrue("A fresh finger stream must still start tracking", seek.isPressed());
        dispatch(MotionEvent.ACTION_UP, freshX + rect.width() * .2f, rect.exactCenterY(), freshDown);
        assertEquals("A fresh scrub commits exactly once", 1, callbacks.absolute.size());
    }

    private void assertCancelledScrubRecovers(String interruption) {
        idle(2000);
        SeekBar seek = (SeekBar) tagged("player-seek");
        Rect rect = bounds(seek);
        float x = rect.left + rect.width() * .35f;
        float y = rect.exactCenterY();
        long down = SystemClock.uptimeMillis();
        dispatch(MotionEvent.ACTION_DOWN, x, y, down);
        dispatch(MotionEvent.ACTION_MOVE, x + rect.width() * .2f, y, down);
        assertTrue("Test requires real active SeekBar tracking", seek.isPressed());
        assertTrue("Finger drag is preview only until release", callbacks.absolute.isEmpty());
        if (interruption.equals("lock")) tagged("player-lock").performClick();
        else overlay.render(new PlayerOverlayState("Interrupted", 45_000L, 120_000L,
                true, false, interruption.equals("error"), !interruption.equals("unseekable"),
                1f, interruption.equals("pip")));
        assertFalse("Interruption must cancel pressed/tracking before disabling SeekBar", seek.isPressed());
        dispatch(MotionEvent.ACTION_UP, x + rect.width() * .2f, y, down);
        assertTrue("Cancelled scrub must never reach decoder callback", callbacks.absolute.isEmpty());
        if (interruption.equals("error")) {
            tagged("player-retry").performClick();
            assertEquals(List.of(false), callbacks.retries);
        }
        if (interruption.equals("lock")) tagged("player-unlock").performClick();
        overlay.render(stateAt(75_000L, true, false, false));
        assertEquals("Recovery must resume real progress snapshots", 6250, seek.getProgress());
        assertEquals("1:15", ((android.widget.TextView) tagged("player-clock")).getText().toString());
        assertTrue(seek.isEnabled());
        Long deadline = controls().getDeadlineMs();
        assertNotNull("Cancelled seek cannot strand visibility hold", deadline);
        idleUntil(deadline - 1);
        assertChrome(true);
        idleUntil(deadline);
        assertChrome(false);
    }

    @Test public void nativeTouchCancelDoesNotCommitScrub() {
        SeekBar seek = (SeekBar) tagged("player-seek");
        Rect rect = bounds(seek);
        long down = SystemClock.uptimeMillis();
        dispatch(MotionEvent.ACTION_DOWN, rect.exactCenterX(), rect.exactCenterY(), down);
        dispatch(MotionEvent.ACTION_MOVE, rect.right - 30, rect.exactCenterY(), down);
        assertTrue(seek.isPressed());
        dispatch(MotionEvent.ACTION_CANCEL, rect.right - 30, rect.exactCenterY(), down);
        assertFalse(seek.isPressed());
        assertTrue("ACTION_CANCEL is not a committed seek", callbacks.absolute.isEmpty());
        assertNotNull(controls().getDeadlineMs());
    }

    @Test public void keyboardSeekCommitsImmediatelyAndRenewsVisibleDeadline() {
        assertNonTouchSeekCommits(false);
    }

    @Test public void accessibilitySeekCommitsImmediatelyAndRenewsVisibleDeadline() {
        assertNonTouchSeekCommits(true);
    }

    private void assertNonTouchSeekCommits(boolean accessibility) {
        SeekBar seek = (SeekBar) tagged("player-seek");
        long oldDeadline = controls().getDeadlineMs();
        idle(2500);
        int oldProgress = seek.getProgress();
        long interactedAt = SystemClock.uptimeMillis();
        if (accessibility) assertTrue(seek.performAccessibilityAction(
                android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null));
        else {
            seek.requestFocus();
            assertTrue(seek.dispatchKeyEvent(new android.view.KeyEvent(
                    android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_RIGHT)));
            seek.dispatchKeyEvent(new android.view.KeyEvent(
                    android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_DPAD_RIGHT));
        }
        assertTrue("Real user action must move SeekBar", seek.getProgress() > oldProgress);
        assertEquals("Non-touch change has no stop-tracking event: commit it immediately once",
                List.of(120_000L * seek.getProgress() / 10000), callbacks.absolute);
        Long deadline = controls().getDeadlineMs();
        assertNotNull(deadline);
        assertTrue("Non-touch seek must renew interaction deadline", deadline >= interactedAt + 3000);
        idleUntil(oldDeadline + 1);
        assertChrome(true);
        idleUntil(deadline - 1);
        assertChrome(true);
        idleUntil(deadline);
        assertChrome(false);
        assertEquals("No deferred duplicate seek", 1, callbacks.absolute.size());
    }

    @Test public void maximumNativeDurationSeekCannotOverflow() {
        long duration = Long.MAX_VALUE / 1000L; // Accepted native millisecond range.
        overlay.render(new PlayerOverlayState("Long source", duration / 4, duration,
                true, false, false, true, 1f, false));
        SeekBar seek = (SeekBar) tagged("player-seek");
        seek.setKeyProgressIncrement(10000);
        seek.requestFocus();
        assertTrue(seek.dispatchKeyEvent(new android.view.KeyEvent(
                android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_RIGHT)));
        assertEquals(10000, seek.getProgress());
        assertEquals("End-of-timeline target must equal duration without intermediate overflow",
                List.of(duration), callbacks.absolute);
    }

    @Test public void openMenuHoldsTimerAndDismissResumesIt() {
        idle(2000);
        tapControl("player-settings");
        assertEquals("Settings dispatch is immediate", 1, callbacks.settings);
        overlay.setMenuOpen(true);
        idle(4500);
        assertChrome(true);
        overlay.render(stateAt(34_000L, true, false, false));
        assertChrome(true);
        overlay.setMenuOpen(false);
        idle(2999);
        assertChrome(true);
        idle(2);
        assertChrome(false);
    }

    @Test public void delayedOldDialogDismissCannotReleaseNestedSheetHold() {
        PlayerMenuSession sessions = new PlayerMenuSession();
        android.app.Dialog[] sheets = new android.app.Dialog[2];
        int[] dismissals = {0};
        Object oldOwner = sessions.open();
        overlay.setMenuOpen(true);
        sheets[0] = PlayerOverlayViewKt.playerChoiceSheet(controller.get(), "Settings",
                List.of("Playback speed"), -1,
                () -> {
                    dismissals[0]++;
                    if (sessions.close(oldOwner)) overlay.setMenuOpen(false);
                    return kotlin.Unit.INSTANCE;
                },
                index -> {
                    // Replacement invalidates the old owner BEFORE dismissing it.
                    Object newOwner = sessions.open();
                    sheets[0].dismiss();
                    overlay.setMenuOpen(true);
                    sheets[1] = PlayerOverlayViewKt.playerChoiceSheet(controller.get(), "Playback speed",
                            List.of("1×", "2×"), 0,
                            () -> {
                                if (sessions.close(newOwner)) overlay.setMenuOpen(false);
                                return kotlin.Unit.INSTANCE;
                            }, value -> kotlin.Unit.INSTANCE);
                    return kotlin.Unit.INSTANCE;
                });
        View row = findDescription(sheets[0].getWindow().getDecorView(), "Playback speed");
        assertNotNull(row);
        row.performClick();
        assertNotNull("Actual choice must open a nested sheet", sheets[1]);
        assertEquals("Old onDismiss must still be queued", 0, dismissals[0]);
        idle(4000);
        assertEquals(1, dismissals[0]);
        assertTrue(sheets[1].isShowing());
        assertChrome(true);
        assertNull("Nested sheet must retain the auto-hide hold", controls().getDeadlineMs());
        long dismissedAt = SystemClock.uptimeMillis();
        sheets[1].dismiss();
        idleUntil(dismissedAt + 2999);
        assertChrome(true);
        idleUntil(dismissedAt + 3001);
        assertChrome(false);
    }

    private View findDescription(View root, String description) {
        if (description.equals(String.valueOf(root.getContentDescription()))) return root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                View result = findDescription(group.getChildAt(i), description);
                if (result != null) return result;
            }
        }
        return null;
    }

    @Test public void pausedSingleTapStillHidesChrome() {
        overlay.render(state(false, false, false));
        idle(5000);
        assertChrome(true);
        tapVideo();
        assertChrome(false);
        idle(5000);
        assertChrome(false);
    }

    @Test public void playButtonDispatchesImmediatelyWithoutGestureDelay() {
        tapControl("player-play");
        assertEquals(1, callbacks.toggles);
        assertChrome(true);
        idle(ViewConfiguration.getDoubleTapTimeout() + 40L);
        assertEquals("Button must not also bubble into video gesture", 1, callbacks.toggles);
        assertChrome(true);
    }

    @Test public void leftDoubleTapSeeksBackWithoutSingleTapChromeToggle() {
        doubleTapVideo(0.18f);
        assertEquals(List.of(-10_000L), callbacks.relative);
        assertEquals(0, callbacks.toggles);
        assertChrome(true);
    }

    @Test public void rightDoubleTapSeeksForwardWithoutSingleTapChromeToggle() {
        doubleTapVideo(0.82f);
        assertEquals(List.of(10_000L), callbacks.relative);
        assertEquals(0, callbacks.toggles);
        assertChrome(true);
    }

    @Test public void lockedSuppressesChromeGesturesAndSeekingUntilUnlock() {
        Rect play = bounds(tagged("player-play"));
        Rect seek = bounds(tagged("player-seek"));
        tapControl("player-lock");
        assertTrue("Unlock affordance must remain visible", visible(tagged("player-unlock")));
        assertChrome(false);
        List<View> lockedTargets = new ArrayList<>();
        collectClickable(overlay, lockedTargets);
        lockedTargets.remove(tagged("player-video-gestures")); // Consuming surface, tested below.
        assertEquals("Unlock must be the only active visible control", List.of(tagged("player-unlock")), lockedTargets);
        int before = callbacks.actionCount();
        tapVideo();
        doubleTapVideo(0.18f);
        doubleTapVideo(0.82f);
        rawTap(play.exactCenterX(), play.exactCenterY());
        rawTap(seek.left + seek.width() * 0.8f, seek.exactCenterY());
        assertEquals("Locked controls or gestures dispatched a callback", before, callbacks.actionCount());
        assertChrome(false);
        assertTrue(visible(tagged("player-unlock")));
        tapControl("player-unlock");
        assertChrome(true);
        assertFalse(visible(tagged("player-unlock")));
        tapControl("player-play");
        assertEquals(1, callbacks.toggles);
    }

    @Test public void pictureInPictureHidesAllOverlayUiAndSuppressesTaps() {
        overlay.render(state(true, false, true));
        layout(width, height);
        assertChrome(false);
        for (String tag : List.of("player-play", "player-back", "player-external", "player-settings",
                "player-lock", "player-unlock", "player-seek", "player-loading", "player-error")) {
            assertFalse("PiP leaked visible overlay: " + tag, visible(tagged(tag)));
        }
        List<View> pipTargets = new ArrayList<>();
        collectClickable(overlay, pipTargets);
        assertTrue("PiP must expose no active overlay targets", pipTargets.isEmpty());
        int before = callbacks.actionCount();
        tapVideo();
        doubleTapVideo(0.18f);
        doubleTapVideo(0.82f);
        idle(4000);
        assertEquals(before, callbacks.actionCount());
        assertChrome(false);
    }

    @Test public void errorClearsLockAndPresentsReachableRecovery() {
        tapControl("player-lock");
        assertTrue(visible(tagged("player-unlock")));
        overlay.render(state(false, true, false));
        layout(width, height);
        assertFalse("Error must clear lock", visible(tagged("player-unlock")));
        View error = tagged("player-error");
        assertTrue("Recovery panel must be visible", visible(error));
        List<View> recoveryButtons = new ArrayList<>();
        collectClickable(error, recoveryButtons);
        assertFalse("Recovery panel must offer an actionable control", recoveryButtons.isEmpty());
        // Click real recovery controls; onRetry(false/true) must be reachable, not just text.
        for (View button : recoveryButtons) {
            Rect rect = bounds(button);
            rawTap(rect.exactCenterX(), rect.exactCenterY());
        }
        assertTrue("Retry must be reachable from error recovery UI", callbacks.retries.contains(false));
        idle(5000);
        assertTrue("Error recovery cannot auto-hide", visible(error));
    }

    @Test public void errorRecoveryStaysInsideStronglyAsymmetricSafeInsets() {
        overlay.render(state(false, true, false));
        for (int[] size : new int[][] {{360, 780}, {780, 360}}) {
            for (int[] insets : new int[][] {{80, 64, 0, 8}, {0, 8, 80, 64}, {0, 0, 0, 0}}) {
                overlay.setSafeInsets(insets[0], insets[1], insets[2], insets[3]);
                layout(size[0], size[1]);
                Rect safe = new Rect(insets[0] + 20, insets[1] + 56,
                        size[0] - insets[2] - 20, size[1] - insets[3] - 8);
                View panel = tagged("player-error");
                android.widget.ScrollView scroll = (android.widget.ScrollView) panel.getParent();
                Rect viewport = bounds(scroll);
                System.out.println("ERROR_SAFE_LAYOUT " + size[0] + "x" + size[1]
                        + " safe=" + safe + " scroll=" + viewport + " panel=" + bounds(panel));
                assertTrue("Recovery viewport must stay within safe bounds: " + viewport + " safe=" + safe,
                        safe.contains(viewport));
                assertEquals("Recovery viewport must be centered in the safe horizontal area",
                        safe.left + (safe.width() - viewport.width()) / 2, viewport.left);
                View header = (View) tagged("player-back").getParent();
                assertEquals("Error state must not reintroduce a top scrim gap", 0, bounds(header).top);
                assertEquals(new Rect(0, 0, size[0], size[1]), bounds(tagged("player-video-gestures")));
                for (String tag : List.of("player-retry", "player-error-external", "player-retry-software")) {
                    View action = tagged(tag);
                    action.requestRectangleOnScreen(new Rect(0, 0, action.getWidth(), action.getHeight()), true);
                    Rect target = bounds(action);
                    assertTrue("Recovery action must be visible: " + tag, visible(action));
                    assertTrue("Recovery action must have a full touch target: " + target,
                            target.width() > 0 && target.height() >= 48);
                    assertTrue("Scrolled recovery action must remain inside safe viewport: " + tag + "=" + target,
                            viewport.contains(target));
                    int before = callbacks.actionCount();
                    rawTap(target.exactCenterX(), target.exactCenterY());
                    assertEquals("Real safe-area recovery touch must dispatch exactly once: " + tag,
                            before + 1, callbacks.actionCount());
                    layout(size[0], size[1]);
                }
            }
        }
        assertEquals("Each orientation/inset case must expose both retry modes", 12, callbacks.retries.size());
        assertEquals(6, callbacks.external);
    }

    private void collectClickable(View view, List<View> result) {
        if (!visible(view)) return;
        if (view.isClickable() && view.isEnabled()) result.add(view);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) collectClickable(group.getChildAt(i), result);
        }
    }

    @Test public void releaseCancelsPendingAutoHideAndGestureCallbacks() throws Exception {
        // Check real Android Handler queue removal, not merely a released-state guard.
        rawTap(width * 0.17f, height * 0.27f);
        assertChrome(true);
        List<android.os.Handler> handlers = new ArrayList<>();
        boolean hadPendingCallbacks = false;
        for (java.lang.reflect.Field field : overlay.getClass().getDeclaredFields()) {
            if (!android.os.Handler.class.isAssignableFrom(field.getType())) continue;
            field.setAccessible(true);
            android.os.Handler handler = (android.os.Handler) field.get(overlay);
            assertSame("Overlay Handler must use Android's main looper", Looper.getMainLooper(), handler.getLooper());
            handlers.add(handler);
            hadPendingCallbacks |= handler.hasMessages(0); // Runnable posts use what=0.
        }
        assertFalse("Expected real overlay Handler", handlers.isEmpty());
        assertTrue("Test must start with actual timer callbacks queued", hadPendingCallbacks);
        int before = callbacks.actionCount();
        overlay.release();
        released = true;
        for (android.os.Handler handler : handlers) {
            assertFalse("release left callbacks on the overlay Handler", handler.hasMessages(0));
        }
        boolean chromeAfterRelease = visible(tagged("player-controls"));
        idle(10_000);
        assertEquals(before, callbacks.actionCount());
        assertEquals("No delayed gesture may change released UI", chromeAfterRelease, visible(tagged("player-controls")));
    }

    @Test public void closeCallbackReleaseFreezesLastFrameAndLeavesNoCallbacks() throws Exception {
        String[] frozen = new String[1];
        callbacks.closeHook = () -> {
            frozen[0] = uiSnapshot(overlay);
            overlay.release();
            released = true;
        };
        tagged("player-back").performClick();
        assertEquals(1, callbacks.closes);
        assertEquals("Click wrapper must not repaint after callback released overlay", frozen[0], uiSnapshot(overlay));
        assertReleasedHasNoCallbacks();
        idle(10_000);
        assertEquals(frozen[0], uiSnapshot(overlay));
        assertEquals(1, callbacks.actionCount());
    }

    @Test public void gestureCallbackReleaseCannotPaintOrScheduleSeekFeedback() throws Exception {
        String[] frozen = new String[1];
        callbacks.relativeHook = () -> {
            frozen[0] = uiSnapshot(overlay);
            overlay.release();
            released = true;
        };
        doubleTapVideo(.82f);
        assertNotNull(frozen[0]);
        assertEquals("Double tap must stop after callback releases overlay", frozen[0], uiSnapshot(overlay));
        assertReleasedHasNoCallbacks();
        idle(10_000);
        assertEquals(frozen[0], uiSnapshot(overlay));
        assertEquals(1, callbacks.actionCount());
    }

    private void assertReleasedHasNoCallbacks() throws Exception {
        for (java.lang.reflect.Field field : overlay.getClass().getDeclaredFields()) {
            if (!android.os.Handler.class.isAssignableFrom(field.getType())) continue;
            field.setAccessible(true);
            android.os.Handler handler = (android.os.Handler) field.get(overlay);
            assertFalse("Released overlay scheduled a later callback", handler.hasMessages(0));
        }
    }

    private String uiSnapshot(View view) {
        StringBuilder result = new StringBuilder();
        result.append(view.getClass().getSimpleName()).append(':').append(view.getTag())
                .append(':').append(view.getVisibility()).append(':').append(view.isEnabled())
                .append(':').append(view.getAlpha()).append(':').append(view.getContentDescription());
        if (view instanceof android.widget.TextView) result.append(':').append(((android.widget.TextView) view).getText());
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) result.append('[').append(uiSnapshot(group.getChildAt(i))).append(']');
        }
        return result.toString();
    }

    @Test public void backgroundStopsTimerAndForegroundResumesIt() {
        idle(2000);
        overlay.setForeground(false);
        idle(5000);
        assertChrome(true);
        long resumedAt = SystemClock.uptimeMillis();
        overlay.setForeground(true);
        // Frame traversal inside setForeground may itself advance shadow time.
        // Anchor to the interaction, with a small vsync allowance at the boundary.
        idleUntil(resumedAt + 2950);
        assertChrome(true);
        idleUntil(resumedAt + 3050);
        assertChrome(false);
    }

    @Test public void closeAndExternalButtonsDispatchThroughRealTouch() {
        tapControl("player-external");
        assertEquals(1, callbacks.external);
        tapControl("player-back");
        assertEquals(1, callbacks.closes);
        assertEquals(0, callbacks.toggles);
    }

    @Test public void repeatedPlaybackSnapshotsDoNotReallocateIconsOrRequestLayout() {
        android.widget.ImageView button = (android.widget.ImageView) tagged("player-play");
        android.graphics.drawable.Drawable icon = button.getDrawable();
        for (boolean[] phase : new boolean[][] {{true, false}, {true, true}, {false, true}, {false, false}}) {
            if (visible(tagged("player-controls")) != phase[0]) tapVideo();
            PlayerOverlayState baseline = new PlayerOverlayState(state(true, false, false).getTitle(),
                    30_100L, 120_000L, true, phase[1], false, true, 1f, false);
            overlay.render(baseline);
            layout(width, height);
            assertFalse(overlay.isLayoutRequested());
            int initialProgress = ((SeekBar) tagged("player-seek")).getProgress();
            int[] clockWrites = {0};
            android.text.TextWatcher watcher = new android.text.TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) { clockWrites[0]++; }
                @Override public void afterTextChanged(android.text.Editable s) {}
            };
            android.widget.TextView elapsed = (android.widget.TextView) tagged("player-clock");
            android.widget.TextView remaining = (android.widget.TextView) tagged("player-remaining");
            elapsed.addTextChangedListener(watcher);
            remaining.addTextChangedListener(watcher);
            for (int i = 0; i < 40; i++) overlay.render(baseline);
            // Both clocks stay in the same displayed second while engine position advances.
            for (int i = 0; i < 40; i++) overlay.render(new PlayerOverlayState(baseline.getTitle(),
                    30_100L + i * 20L, 120_000L, true, phase[1], false, true, 1f, false));
            assertSame("Repeated/advancing snapshots must reuse the transport drawable", icon, button.getDrawable());
            assertFalse("Stable visible/hidden/buffering snapshots must not relayout the player", overlay.isLayoutRequested());
            assertEquals("Sub-second progress must not rewrite unchanged clock text", 0, clockWrites[0]);
            assertTrue("Engine progress must still advance", ((SeekBar) tagged("player-seek")).getProgress() > initialProgress);
            assertChrome(phase[0]);
            assertEquals("Buffering indicator must follow the snapshot", phase[1], visible(tagged("player-loading")));
            elapsed.removeTextChangedListener(watcher);
            remaining.removeTextChangedListener(watcher);
        }
        overlay.render(state(false, false, false));
        assertEquals("Play", button.getContentDescription().toString());
        assertNotSame("A real state change must update the icon", icon, button.getDrawable());
    }

    @Test public void safeInsetsProtectControlsWithoutLeavingScrimGap() {
        for (int[] size : new int[][] {{360, 780}, {780, 360}}) {
            overlay.setSafeInsets(28, 32, 16, 24);
            layout(size[0], size[1]);
            View header = (View) tagged("player-back").getParent();
            assertNotNull("Header owns the actual top shadow", header.getBackground());
            assertEquals("Top scrim must start at the physical top, not below the safe area", 0, bounds(header).top);
            assertEquals(0, bounds(header).left);
            assertEquals(size[0], bounds(header).right);
            assertEquals(32, bounds(tagged("player-back")).top);
            assertEquals(28, bounds(tagged("player-back")).left);
            assertEquals(size[0] - 16, bounds(tagged("player-external")).right);
            assertEquals(size[1] - 24, bounds(tagged("player-settings")).bottom);
            assertEquals(new Rect(0, 0, size[0], size[1]), bounds(tagged("player-video-gestures")));
            overlay.setSafeInsets(0, 0, 0, 0);
            layout(size[0], size[1]);
            assertEquals("Immersive/PiP inset removal must move controls back to the top", 0,
                    bounds(tagged("player-back")).top);
        }
    }

    @Test public void portraitControlsStayInsideViewportAndDoNotOverlap() {
        assertGeometry(360, 780);
    }

    @Test public void landscapeControlsStayInsideViewportAndDoNotOverlap() {
        assertGeometry(780, 360);
    }

    private void assertGeometry(int w, int h) {
        layout(w, h);
        Rect viewport = new Rect(0, 0, w, h);
        List<View> controls = new ArrayList<>();
        for (String tag : List.of("player-play", "player-back", "player-external", "player-settings",
                "player-lock", "player-seek", "player-clock", "player-remaining")) {
            View view = tagged(tag);
            assertTrue("Required control not visible in " + w + "x" + h + ": " + tag, visible(view));
            Rect rect = bounds(view);
            System.out.println("HOST_LAYOUT " + w + "x" + h + " " + tag + "=" + rect);
            assertTrue("Zero-sized control " + tag + ": " + rect, rect.width() > 0 && rect.height() > 0);
            assertTrue("Offscreen control " + tag + ": " + rect + " viewport=" + viewport, viewport.contains(rect));
            controls.add(view);
        }
        // Also cover real extra controls (e.g. PiP and rewind), without prescribing
        // extra tags beyond the shared interface or overlooking sibling additions.
        List<View> extraTargets = new ArrayList<>();
        collectClickable(tagged("player-controls"), extraTargets);
        for (View view : extraTargets) {
            if (controls.contains(view)) continue;
            Rect rect = bounds(view);
            System.out.println("HOST_LAYOUT " + w + "x" + h + " " + view.getTag() + "=" + rect);
            assertTrue("Zero-sized touch target: " + view.getTag(), rect.width() > 0 && rect.height() > 0);
            assertTrue("Offscreen touch target " + view.getTag() + ": " + rect, viewport.contains(rect));
            controls.add(view);
        }
        for (int i = 0; i < controls.size(); i++) {
            for (int j = i + 1; j < controls.size(); j++) {
                View a = controls.get(i), b = controls.get(j);
                assertFalse("Overlapping controls " + a.getTag() + "=" + bounds(a)
                        + " and " + b.getTag() + "=" + bounds(b), Rect.intersects(bounds(a), bounds(b)));
            }
        }
    }
}
