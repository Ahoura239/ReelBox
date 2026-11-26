package org.reelbox.reelbox;

import static org.junit.Assert.*;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.graphics.Rect;
import java.time.Duration;
import java.util.ArrayList;
import android.widget.FrameLayout;
import android.widget.TextView;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.Implementation;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowAudioManager;

/** Actual buildUi callbacks and MotionEvent dispatch; framework window/audio readback.
 * Only the inherited harness VLC XML layout seam is shadowed. Never construct JNI.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, qualifiers = "w360dp-h780dp-mdpi",
    shadows = {NativePlayerLevelsAndroidTest.AttachedVideoLayout.class, NativePlayerLevelsAndroidTest.VolumePolicy.class,
        NativePlayerAudioAndroidTest.OptionsBoundary.class},
    instrumentedPackages = {"org.videolan.libvlc"})
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
public class NativePlayerLevelsAndroidTest {
    /** Extend the existing XML seam to replace VLC's unavailable R.color.black
     * during real window attachment. Android View attachment still runs. */
    @Implements(org.videolan.libvlc.util.VLCVideoLayout.class)
    public static class AttachedVideoLayout extends NativePlayerLifecycleAndroidTest.VideoLayout {
        @Implementation protected void onAttachedToWindow() {
            Shadow.directlyOn(layout, View.class, "onAttachedToWindow");
            layout.setBackgroundColor(android.graphics.Color.BLACK);
        }
    }
    /** Framework policy seam only: ordinary writes/readback use ShadowAudioManager. */
    @Implements(AudioManager.class)
    public static class VolumePolicy extends ShadowAudioManager {
        boolean fixed, denied, ignored;
        int writes, lastFlags = -1;
        @Implementation protected boolean isVolumeFixed() { return fixed; }
        @Override @Implementation protected void setStreamVolume(int stream, int index, int flags) {
            writes++; lastFlags = flags;
            if (denied) throw new SecurityException("Policy denies volume writes");
            if (!ignored) super.setStreamVolume(stream, index, flags);
        }
    }
    private VlcPlayerActivity activity;
    private FrameLayout root;
    private PlayerOverlayView overlay;
    private AudioManager audio;
    private long down;
    private static Field field(String name) throws Exception {
        Field f = VlcPlayerActivity.class.getDeclaredField(name); f.setAccessible(true); return f;
    }
    private void set(String name, Object value) throws Exception { field(name).set(activity, value); }
    private Object get(String name) throws Exception { return field(name).get(activity); }
    private void call(String name) throws Exception {
        Method m = VlcPlayerActivity.class.getDeclaredMethod(name); m.setAccessible(true); m.invoke(activity);
    }
    @Before public void createActualActivityUiWithoutDecoder() throws Exception {
        Intent intent = new Intent().putExtra("url", "https://example.invalid/video.mp4")
            .putExtra("title", "Levels fixture").putExtra(NativePlayerRequests.REQUEST_ID, "levels-player");
        var controller = Robolectric.buildActivity(VlcPlayerActivity.class, intent);
        activity = controller.get();
        activity.setTheme(android.R.style.Theme_Material_NoActionBar);
        Settings.System.putInt(activity.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, 128);
        controller.create().start();
        // Deliberate JNI stop is a fixture error, not the state under test.
        set("error", false); call("render"); controller.resume().visible();
        audio = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
        root = (FrameLayout) get("root"); overlay = (PlayerOverlayView) get("overlay");
        overlay.setForeground(true);
        layout();
    }
    private void layout() {
        root.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(780, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, 360, 780);
    }
    @After public void close() throws Exception {
        if (activity != null) { activity.finish(); call("onDestroy"); ((ExecutorService) get("teardown")).shutdownNow(); }
        NativePlayerRequests.INSTANCE.getResults().dispose();
    }
    private void touch(int action, float x, float y) {
        if (action == MotionEvent.ACTION_DOWN) down = SystemClock.uptimeMillis();
        MotionEvent e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0);
        try { root.dispatchTouchEvent(e); } finally { e.recycle(); }
    }
    private void swipe(float x, float from, float to) {
        touch(MotionEvent.ACTION_DOWN, x, from); touch(MotionEvent.ACTION_MOVE, x, to); touch(MotionEvent.ACTION_UP, x, to);
    }
    @Test public void leftVerticalSwipeChangesOnlyWindowBrightnessAndRestoresSystemSentinelOnPause() throws Exception {
        assertEquals(-1f, activity.getWindow().getAttributes().screenBrightness, 0f);
        int volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        swipe(60, 450, 220);
        float changed = activity.getWindow().getAttributes().screenBrightness;
        assertTrue("Left swipe must apply a real window-only brightness override", changed > 128f / 255f && changed <= 1f);
        assertEquals(volume, audio.getStreamVolume(AudioManager.STREAM_MUSIC));
        assertEquals(128, Settings.System.getInt(activity.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS));
        call("onPause");
        assertEquals("Restore follow-system sentinel, not a guessed brightness", -1f, activity.getWindow().getAttributes().screenBrightness, 0f);
    }

    @Test public void rightSwipeRoundsMusicStepsReadsBackAndClampsWithoutStartupMutation() {
        VolumePolicy policy = Shadow.extract(audio);
        assertEquals("Building the actual UI must never set system volume", 0, policy.writes);
        policy.setStreamMaxVolume(15); policy.setStreamVolume(5);
        int ring = audio.getStreamVolume(AudioManager.STREAM_RING);
        swipe(300, 450, 420); // 5/15 + 30/468 = 5.96 steps, rounded to six.
        assertEquals("Right swipe must change real STREAM_MUSIC in rounded steps", 6, audio.getStreamVolume(AudioManager.STREAM_MUSIC));
        assertEquals(ring, audio.getStreamVolume(AudioManager.STREAM_RING));
        assertEquals(-1f, activity.getWindow().getAttributes().screenBrightness, 0f);
        assertEquals("Volume 40%", ((TextView) overlay.findViewWithTag("player-feedback")).getText().toString());
        assertEquals("Quiet adjustment: no OS sound or panel flags", 0, policy.lastFlags);
        swipe(300, 450, -500); assertEquals(15, audio.getStreamVolume(AudioManager.STREAM_MUSIC));
        swipe(300, 220, 2000); assertEquals(0, audio.getStreamVolume(AudioManager.STREAM_MUSIC));
    }

    @Test public void fixedVolumeSkipsWritesAndReportsActualMusicLevel() {
        VolumePolicy policy = Shadow.extract(audio);
        policy.setStreamMaxVolume(15); policy.setStreamVolume(5); policy.fixed = true;
        swipe(300, 450, 220);
        assertEquals("Fixed device volume must not receive writes", 0, policy.writes);
        assertEquals(5, audio.getStreamVolume(AudioManager.STREAM_MUSIC));
        assertEquals("Volume 33%", ((TextView) overlay.findViewWithTag("player-feedback")).getText().toString());
    }

    @Test public void deniedVolumeDoesNotCrashOrReportAnImaginaryRequestedValue() {
        VolumePolicy policy = Shadow.extract(audio);
        policy.setStreamMaxVolume(15); policy.setStreamVolume(5); policy.denied = true;
        swipe(300, 450, 220);
        assertEquals(5, audio.getStreamVolume(AudioManager.STREAM_MUSIC));
        assertEquals("Volume 33%", ((TextView) overlay.findViewWithTag("player-feedback")).getText().toString());
    }

    @Test public void ignoredVolumeWritesDisplayFrameworkReadback() {
        VolumePolicy policy = Shadow.extract(audio);
        policy.setStreamMaxVolume(15); policy.setStreamVolume(5); policy.ignored = true;
        swipe(300, 450, 220);
        assertEquals(5, audio.getStreamVolume(AudioManager.STREAM_MUSIC));
        assertEquals("Volume 33%", ((TextView) overlay.findViewWithTag("player-feedback")).getText().toString());
    }

    @Test public void brightnessResumesChosenOverrideButStopAndDestroyRestoreOriginalWindowValue() throws Exception {
        activity.getWindow().setAttributes(withBrightness(.23f));
        swipe(60, 450, 350);
        float chosen = activity.getWindow().getAttributes().screenBrightness;
        assertTrue(chosen > .23f);
        call("onPause"); call("onStop");
        assertEquals(.23f, activity.getWindow().getAttributes().screenBrightness, 0f);
        call("onStart"); call("onResume");
        assertEquals("Returning to the same player retains its chosen override", chosen,
            activity.getWindow().getAttributes().screenBrightness, 0f);
        call("onDestroy");
        assertEquals(.23f, activity.getWindow().getAttributes().screenBrightness, 0f);
    }

    private android.view.WindowManager.LayoutParams withBrightness(float value) {
        android.view.WindowManager.LayoutParams attrs = activity.getWindow().getAttributes();
        attrs.screenBrightness = value; return attrs;
    }

    private Bundle stoppedState() throws Exception {
        call("onPause"); call("onStop");
        Bundle saved = new Bundle();
        Method save = VlcPlayerActivity.class.getDeclaredMethod("onSaveInstanceState", Bundle.class);
        save.setAccessible(true); save.invoke(activity, saved);
        return saved;
    }

    private void recreate(Bundle saved, String request, String url) throws Exception {
        Intent intent = VlcPlayerActivity.Companion.intent(activity,
            NativePlayerLaunch.Companion.from(Map.of("url", url, "title", "Levels fixture"), List.of()), request);
        call("onDestroy");
        var controller = Robolectric.buildActivity(VlcPlayerActivity.class, intent);
        controller.get().setTheme(android.R.style.Theme_Material_NoActionBar);
        // Run the real onCreate/state wiring. OptionsBoundary deliberately stops at
        // JNI; clearing that fixture error simulates ready playback, never decoding.
        controller.create(saved).start();
        activity = controller.get(); set("error", false); call("render"); controller.resume().visible();
        root = (FrameLayout) get("root"); overlay = (PlayerOverlayView) get("overlay");
        audio = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
        layout();
    }

    @Test public void sameRequestRecreationRetainsOverrideAndOriginalSentinelEvenWhenStateSavedAfterStop() throws Exception {
        swipe(60, 450, 350);
        float chosen = activity.getWindow().getAttributes().screenBrightness;
        Bundle saved = stoppedState();
        assertEquals(-1f, activity.getWindow().getAttributes().screenBrightness, 0f);
        recreate(saved, "levels-player", "https://example.invalid/video.mp4");
        assertEquals("Recreation of this player must retain its chosen brightness", chosen,
            activity.getWindow().getAttributes().screenBrightness, 0f);
        swipe(60, 450, 400);
        call("onStop");
        assertEquals("The recreation must still restore the ORIGINAL sentinel", -1f,
            activity.getWindow().getAttributes().screenBrightness, 0f);
    }

    @Test public void savedBrightnessNeverLeaksIntoAnotherRequestOrSource() throws Exception {
        swipe(60, 450, 350);
        Bundle saved = stoppedState();
        recreate(saved, "different-player", "https://example.invalid/video.mp4");
        assertEquals(-1f, activity.getWindow().getAttributes().screenBrightness, 0f);
        recreate(saved, "levels-player", "https://example.invalid/different.mp4");
        assertEquals(-1f, activity.getWindow().getAttributes().screenBrightness, 0f);
    }

    @Test public void unavailableSystemBrightnessDoesNotInventABaseline() {
        Settings.System.putString(activity.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, null);
        swipe(60, 450, 220);
        assertEquals("An unreadable follow-system value is not a guessed 50%", -1f,
            activity.getWindow().getAttributes().screenBrightness, 0f);
        assertEquals(View.GONE, overlay.findViewWithTag("player-feedback").getVisibility());
    }

    @Test public void nativeSettingsSheetInheritsWindowBrightnessAndCancelsTheOldFinger() throws Exception {
        touch(MotionEvent.ACTION_DOWN, 60, 450); touch(MotionEvent.ACTION_MOVE, 60, 400);
        float chosen = activity.getWindow().getAttributes().screenBrightness;
        call("showSettings");
        android.app.Dialog sheet = (android.app.Dialog) get("dialog");
        assertNotNull(sheet); assertTrue(sheet.isShowing());
        assertEquals("A native sheet owns a separate window but must retain the player's brightness", chosen,
            sheet.getWindow().getAttributes().screenBrightness, 0f);
        assertEquals(View.GONE, feedback().getVisibility());
        sheet.dismiss(); Shadows.shadowOf(Looper.getMainLooper()).idle(); layout();
        touch(MotionEvent.ACTION_MOVE, 60, 220); touch(MotionEvent.ACTION_UP, 60, 220);
        assertEquals("Dismissal must not revive a cancelled finger", chosen,
            activity.getWindow().getAttributes().screenBrightness, 0f);
        swipe(60, 450, 400);
        assertTrue(activity.getWindow().getAttributes().screenBrightness > chosen);
    }

    @Test public void settingsSheetSuspendResumeSynchronizesBothWindowsWithoutEnablingModalGestures() throws Exception {
        activity.getWindow().setAttributes(withBrightness(.23f));
        swipe(60, 450, 350);
        float chosen = activity.getWindow().getAttributes().screenBrightness;
        PlayerOverlayView.LevelControls retained = overlay.getLevelControls();
        call("showSettings");
        android.app.Dialog sheet = (android.app.Dialog) get("dialog");
        call("onPause");
        assertEquals(.23f, activity.getWindow().getAttributes().screenBrightness, 0f);
        assertEquals("Suspension must restore the foremost dialog window too", .23f,
            sheet.getWindow().getAttributes().screenBrightness, 0f);
        assertNull(retained.write(true, .9f));
        call("onStop"); call("onStart"); call("onResume");
        assertEquals(chosen, activity.getWindow().getAttributes().screenBrightness, 0f);
        assertEquals(chosen, sheet.getWindow().getAttributes().screenBrightness, 0f);
        assertNull("Brightness restoration must not enable modal callbacks", retained.write(true, .9f));
        swipe(60, 450, 220);
        assertEquals(chosen, activity.getWindow().getAttributes().screenBrightness, 0f);
        sheet.dismiss(); Shadows.shadowOf(Looper.getMainLooper()).idle(); layout();
        assertNull(get("dialog"));
        assertEquals(chosen, activity.getWindow().getAttributes().screenBrightness, 0f);
        swipe(60, 450, 400);
        assertTrue(activity.getWindow().getAttributes().screenBrightness > chosen);
    }

    @Test public void onlyCurrentSheetDismissResumesBrightnessAndBackgroundDismissNeverReenablesLevels() throws Exception {
        swipe(60, 450, 350);
        float chosen = activity.getWindow().getAttributes().screenBrightness;
        PlayerOverlayView.LevelControls retained = overlay.getLevelControls();
        call("showSettings");
        android.app.Dialog oldSheet = (android.app.Dialog) get("dialog");
        call("showSettings");
        android.app.Dialog current = (android.app.Dialog) get("dialog");
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertSame("Old asynchronous dismissal must not clear the replacement owner", current, get("dialog"));
        assertFalse(oldSheet.isShowing());
        assertNull(retained.write(true, .9f));
        // A current-owner dismissal must also repair a temporarily restored window.
        call("restoreBrightness");
        current.dismiss(); Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("Current-owner dismissal resumes the chosen override", chosen,
            activity.getWindow().getAttributes().screenBrightness, 0f);
        call("showSettings"); current = (android.app.Dialog) get("dialog");
        call("onPause"); current.dismiss(); Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(-1f, activity.getWindow().getAttributes().screenBrightness, 0f);
        assertNull("Background dismissal must not enable retained callbacks", retained.write(true, .9f));
        call("onResume");
        assertEquals(chosen, activity.getWindow().getAttributes().screenBrightness, 0f);
    }

    @Test public void retainedNativeCallbacksCannotAdjustAfterOverlayDisposalOrActivityFinish() {
        PlayerOverlayView.LevelControls stale = overlay.getLevelControls();
        overlay.release();
        assertNull("A released overlay no longer owns native window callbacks", stale.write(true, .8f));
        assertNull(stale.write(false, .8f));
        assertNull(stale.read(true));
        assertEquals(-1f, activity.getWindow().getAttributes().screenBrightness, 0f);
        assertEquals(0, ((VolumePolicy) Shadow.extract(audio)).writes);
        activity.finish();
        assertNull(stale.write(true, .8f)); assertNull(stale.write(false, .8f));
    }

    private final List<Long> relative = new ArrayList<>();
    private int toggles, reads, writes;
    private float left = .5f, right = .5f;
    private Runnable readHook, writeHook;
    private void recordingOverlay() {
        overlay.release(); root.removeView(overlay);
        overlay = new PlayerOverlayView(activity, new PlayerOverlayView.Callbacks() {
            public void onClose() {} public void onTogglePlayback() { toggles++; }
            public void onSeekRelative(long value) { relative.add(value); }
            public void onSeekTo(long value) {} public void onSettings() {}
            public void onExternal() {} public void onRetry(boolean software) {}
            public void onPictureInPicture() {}
        });
        overlay.setLevelControls(new PlayerOverlayView.LevelControls() {
            public Float read(boolean brightness) {
                reads++; if (readHook != null) readHook.run(); return brightness ? left : right;
            }
            public Float write(boolean brightness, float value) {
                writes++; if (brightness) left = value; else right = value;
                if (writeHook != null) writeHook.run(); return brightness ? left : right;
            }
        });
        root.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        overlay.render(gestureState(false, false)); layout();
    }
    private PlayerOverlayState gestureState(boolean error, boolean pip) {
        return new PlayerOverlayState("Gesture fixture", 30_000L, 120_000L, true, false, error, true, 1f, pip);
    }
    private View feedback() { return overlay.findViewWithTag("player-feedback"); }
    private void idle(long ms) { Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms)); }
    private void tap(float x, float y) {
        touch(MotionEvent.ACTION_DOWN, x, y); idle(16); touch(MotionEvent.ACTION_UP, x, y);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }
    private void tapControl(String tag) {
        layout(); View button = overlay.findViewWithTag(tag);
        assertTrue("Real button touch dispatch requires an attached window", button.isAttachedToWindow());
        Rect rect = new Rect(0, 0, button.getWidth(), button.getHeight());
        root.offsetDescendantRectToMyCoords(button, rect);
        tap(rect.exactCenterX(), rect.exactCenterY());
    }

    @Test public void slopAndHorizontalRejectionPreserveTapsDoubleTapsAndImmediateButtons() {
        recordingOverlay();
        touch(MotionEvent.ACTION_DOWN, 60, 450); touch(MotionEvent.ACTION_MOVE, 62, 448); touch(MotionEvent.ACTION_UP, 62, 448);
        idle(ViewConfiguration.getDoubleTapTimeout() + 40);
        assertEquals(View.GONE, overlay.findViewWithTag("player-controls").getVisibility());
        assertEquals(0, reads); assertEquals(0, writes);
        touch(MotionEvent.ACTION_DOWN, 60, 450); touch(MotionEvent.ACTION_MOVE, 100, 448);
        touch(MotionEvent.ACTION_MOVE, 60, 220); touch(MotionEvent.ACTION_UP, 60, 220);
        idle(ViewConfiguration.getDoubleTapTimeout() + 40);
        assertEquals("A rejected horizontal stream cannot become vertical later", 0, writes);
        assertEquals(View.GONE, overlay.findViewWithTag("player-controls").getVisibility());
        tap(60, 250); idle(70); tap(60, 250); idle(ViewConfiguration.getDoubleTapTimeout() + 40);
        assertEquals(List.of(-10_000L), relative); assertEquals(0, writes);
        // Existing double-tap seeking intentionally reveals the transport chrome.
        assertEquals(View.VISIBLE, overlay.findViewWithTag("player-controls").getVisibility());
        tapControl("player-play");
        assertEquals("Transport gets UP immediately, before double-tap timeout", 1, toggles);
        assertEquals(0, writes);
    }

    @Test public void gestureSideIsPinnedOnDownEvenAcrossMidlineAndDoesNotCreateTapOrSeek() {
        recordingOverlay();
        touch(MotionEvent.ACTION_DOWN, 175, 450); touch(MotionEvent.ACTION_MOVE, 185, 350);
        touch(MotionEvent.ACTION_MOVE, 300, 250); touch(MotionEvent.ACTION_UP, 300, 250);
        assertTrue(left > .5f); assertEquals(.5f, right, 0f);
        float brightness = left;
        touch(MotionEvent.ACTION_DOWN, 185, 450); touch(MotionEvent.ACTION_MOVE, 175, 350);
        touch(MotionEvent.ACTION_MOVE, 60, 250); touch(MotionEvent.ACTION_UP, 60, 250);
        assertEquals(brightness, left, 0f); assertTrue(right > .5f);
        idle(ViewConfiguration.getDoubleTapTimeout() + 40);
        assertTrue(relative.isEmpty()); assertEquals(0, toggles);
        assertEquals(View.VISIBLE, overlay.findViewWithTag("player-controls").getVisibility());
    }

    private void multiTouchDown() {
        MotionEvent.PointerProperties a = new MotionEvent.PointerProperties(), b = new MotionEvent.PointerProperties();
        a.id = 0; b.id = 1; a.toolType = b.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords ca = new MotionEvent.PointerCoords(), cb = new MotionEvent.PointerCoords();
        ca.x = 60; ca.y = 400; cb.x = 300; cb.y = 400; ca.pressure = cb.pressure = 1;
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(),
            MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2,
            new MotionEvent.PointerProperties[]{a, b}, new MotionEvent.PointerCoords[]{ca, cb}, 0, 0, 1, 1, 0, 0, 0, 0);
        try { root.dispatchTouchEvent(event); } finally { event.recycle(); }
    }

    @Test public void interruptionsCancelGestureUntilFreshDownEvenIfEligibilityReturnsBeforeUp() {
        for (String interruption : List.of("background", "dialog", "error", "pip", "lock", "cancel", "multitouch")) {
            recordingOverlay(); writes = reads = 0; left = right = .5f;
            touch(MotionEvent.ACTION_DOWN, 60, 450); touch(MotionEvent.ACTION_MOVE, 60, 400);
            assertEquals(interruption, 1, writes);
            if (interruption.equals("background")) overlay.setForeground(false);
            if (interruption.equals("dialog")) overlay.setMenuOpen(true);
            if (interruption.equals("error")) overlay.render(gestureState(true, false));
            if (interruption.equals("pip")) overlay.render(gestureState(false, true));
            if (interruption.equals("lock")) overlay.findViewWithTag("player-lock").performClick();
            if (interruption.equals("cancel")) touch(MotionEvent.ACTION_CANCEL, 60, 400);
            if (interruption.equals("multitouch")) multiTouchDown();
            assertEquals(interruption + " must clear feedback", View.GONE, feedback().getVisibility());
            overlay.setForeground(true); overlay.setMenuOpen(false); overlay.render(gestureState(false, false));
            if (interruption.equals("lock")) overlay.findViewWithTag("player-unlock").performClick();
            layout();
            touch(MotionEvent.ACTION_MOVE, 60, 220); touch(MotionEvent.ACTION_UP, 60, 220);
            assertEquals(interruption + " must not rearm an old finger", 1, writes);
            swipe(60, 450, 400); assertEquals(interruption + " must permit a fresh gesture", 2, writes);
        }
    }

    @Test public void disposalHidesActiveLevelFeedbackAndRejectsRemainingMotionEvents() {
        recordingOverlay();
        touch(MotionEvent.ACTION_DOWN, 60, 450); touch(MotionEvent.ACTION_MOVE, 60, 400);
        assertEquals(View.VISIBLE, feedback().getVisibility());
        overlay.release();
        assertEquals("Disposal cancels the active level indicator", View.GONE, feedback().getVisibility());
        touch(MotionEvent.ACTION_MOVE, 60, 220); touch(MotionEvent.ACTION_UP, 60, 220);
        idle(1000); assertEquals(1, writes);
    }

    @Test public void levelCallbacksCannotResurrectGestureAfterReentrantCancellation() {
        recordingOverlay();
        readHook = () -> { overlay.setMenuOpen(true); overlay.setMenuOpen(false); };
        swipe(60, 450, 400);
        assertEquals("Cancellation inside read cannot rearm the gesture", 0, writes);
        readHook = null;
        writeHook = () -> { overlay.setForeground(false); overlay.setForeground(true); };
        touch(MotionEvent.ACTION_DOWN, 60, 450); touch(MotionEvent.ACTION_MOVE, 60, 400);
        assertEquals(1, writes);
        assertEquals("Cancellation inside write cannot repaint feedback", View.GONE, feedback().getVisibility());
        touch(MotionEvent.ACTION_MOVE, 60, 220); touch(MotionEvent.ACTION_UP, 60, 220);
        assertEquals(1, writes);
    }
}
