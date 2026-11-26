package org.reelbox.reelbox;

import android.content.Context;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.LooperMode;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.util.ReflectionHelpers;
import org.videolan.R;
import org.videolan.libvlc.AWindow;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.interfaces.IVLCVout;
import org.videolan.libvlc.util.DisplayManager;
import org.videolan.libvlc.util.VLCVideoLayout;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;
import static org.junit.Assert.*;

/** Real activity methods + pinned AWindow/VideoHelper, but no JNI decoder or XML resources.
 * SurfaceHolder callbacks are delivered explicitly; these tests do not render video.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, shadows = {
    NativePlayerLifecycleAndroidTest.Decoder.class,
    NativePlayerLifecycleAndroidTest.VideoLayout.class
}, instrumentedPackages = {"org.videolan.libvlc"})
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
public class NativePlayerLifecycleAndroidTest {
    private static Field field(String name) throws Exception {
        Field f = VlcPlayerActivity.class.getDeclaredField(name); f.setAccessible(true); return f;
    }
    private static void set(VlcPlayerActivity a, String name, Object value) throws Exception { field(name).set(a, value); }
    private static Object get(VlcPlayerActivity a, String name) throws Exception { return field(name).get(a); }
    private static void call(VlcPlayerActivity a, String name) throws Exception {
        Class<?> type = VlcPlayerActivity.class;
        Method m;
        while (true) {
            try { m = type.getDeclaredMethod(name); break; }
            catch (NoSuchMethodException e) { type = type.getSuperclass(); }
        }
        m.setAccessible(true); m.invoke(a);
    }

    /** Robolectric's default holder returns null; supply a host Surface, never a decoded frame. */
    public static class LifecycleSurface extends SurfaceView {
        final org.robolectric.shadows.ShadowSurfaceView.FakeSurfaceHolder holder =
            new org.robolectric.shadows.ShadowSurfaceView.FakeSurfaceHolder() {
                final android.view.Surface surface = new android.view.Surface(new android.graphics.SurfaceTexture(0));
                @Override public android.view.Surface getSurface() { return surface; }
            };
        LifecycleSurface(Context context) { super(context); }
        @Override public SurfaceHolder getHolder() { return holder; }
    }

    /** XML-only seam: production LibVLC VideoHelper still discovers/attaches real SurfaceViews. */
    @Implements(VLCVideoLayout.class)
    public static class VideoLayout extends org.robolectric.shadows.ShadowViewGroup {
        @RealObject VLCVideoLayout layout;
        @Implementation protected void __constructor__(Context context) {
            Shadow.invokeConstructor(FrameLayout.class, layout, from(Context.class, context));
            FrameLayout frame = new FrameLayout(context); frame.setId(R.id.player_surface_frame);
            SurfaceView video = new LifecycleSurface(context); video.setId(R.id.surface_video);
            SurfaceView subtitles = new LifecycleSurface(context); subtitles.setId(R.id.surface_subtitles);
            frame.addView(video); frame.addView(subtitles); layout.addView(frame);
        }
    }

    /** JNI-only state seam, except attach/detach/scale/update deliberately call real LibVLC Java. */
    @Implements(value = MediaPlayer.class, callThroughByDefault = false)
    public static class Decoder {
        @RealObject MediaPlayer player;
        AWindow window = new AWindow(null);
        List<String> calls = new ArrayList<>();
        boolean playing = true;
        long time = 123_456L;
        float rate = 1.5f;
        int audioTrack = 7, spuTrack = 11;
        @Implementation protected IVLCVout getVLCVout() { return window; }
        @Implementation protected void attachViews(VLCVideoLayout layout, DisplayManager dm, boolean subtitles, boolean texture) {
            calls.add("attach");
            Shadow.directlyOn(player, MediaPlayer.class, "attachViews", from(VLCVideoLayout.class, layout),
                from(DisplayManager.class, dm), from(boolean.class, subtitles), from(boolean.class, texture));
        }
        @Implementation protected void detachViews() {
            calls.add("detach"); Shadow.directlyOn(player, MediaPlayer.class, "detachViews");
        }
        @Implementation protected void setVideoScale(MediaPlayer.ScaleType scale) {
            Shadow.directlyOn(player, MediaPlayer.class, "setVideoScale", from(MediaPlayer.ScaleType.class, scale));
        }
        @Implementation protected MediaPlayer.ScaleType getVideoScale() {
            return Shadow.directlyOn(player, MediaPlayer.class, "getVideoScale");
        }
        @Implementation protected void updateVideoSurfaces() {
            calls.add("update"); Shadow.directlyOn(player, MediaPlayer.class, "updateVideoSurfaces");
        }
        @Implementation protected void setVideoTrackEnabled(boolean enabled) { calls.add("video:" + enabled); }
        @Implementation protected void play() { calls.add("play"); playing = true; }
        @Implementation protected void pause() { calls.add("pause"); playing = false; }
        @Implementation protected boolean isPlaying() { return playing; }
        @Implementation protected boolean isSeekable() { return true; }
        @Implementation protected long getTime() { return time; }
        @Implementation protected long getLength() { return 3_600_000L; }
        @Implementation protected void setRate(float value) { rate = value; calls.add("rate"); }
        @Implementation protected float getRate() { return rate; }
        @Implementation protected long setTime(long value) { time = value; calls.add("seek"); return 0; }
        @Implementation protected void setMedia(org.videolan.libvlc.interfaces.IMedia media) { calls.add("media"); }
        @Implementation protected int setVolume(int value) { calls.add("volume:" + value); return 0; }
        @Implementation protected int getAudioTrack() { return audioTrack; }
        @Implementation protected int getSpuTrack() { return spuTrack; }
        @Implementation protected void stop() { calls.add("stop"); }
        @Implementation protected void release() { calls.add("release"); }
    }

    private static class Session implements AutoCloseable {
        final VlcPlayerActivity activity = Robolectric.buildActivity(VlcPlayerActivity.class).get();
        final MediaPlayer player = Shadow.newInstanceOf(MediaPlayer.class);
        final Decoder decoder = Shadow.extract(player);
        Session() throws Exception {
            set(activity, "launch", NativePlayerLaunch.Companion.from(Map.of(
                "url", "https://example.invalid/video.mp4", "title", "Lifecycle fixture"), List.of()));
            set(activity, "surface", new VLCVideoLayout(activity));
            FrameLayout root = new FrameLayout(activity);
            root.addView((VLCVideoLayout) get(activity, "surface"));
            set(activity, "root", root);
            PlayerOverlayView overlay = new PlayerOverlayView(activity, new PlayerOverlayView.Callbacks() {
                @Override public void onClose() {}
                @Override public void onTogglePlayback() {}
                @Override public void onSeekRelative(long value) {}
                @Override public void onSeekTo(long value) {}
                @Override public void onSettings() {}
                @Override public void onExternal() {}
                @Override public void onRetry(boolean software) {}
                @Override public void onPictureInPicture() {}
            });
            root.addView(overlay);
            set(activity, "overlay", overlay);
            set(activity, "player", player);
            set(activity, "opened", true);
            set(activity, "foreground", true);
            set(activity, "desiredPlaying", true);
            set(activity, "positionMs", decoder.time);
            set(activity, "speed", decoder.rate);
            set(activity, "fit", "cover");
            set(activity, "audioTrackId", decoder.audioTrack);
            set(activity, "subtitleTrackId", decoder.spuTrack);
            AudioManager audio = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
            set(activity, "audio", audio);
            set(activity, "focusRequest", new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).build());
            set(activity, "hasFocus", true);
            player.attachViews((VLCVideoLayout) get(activity, "surface"), null, true, false);
            player.setVideoScale(MediaPlayer.ScaleType.SURFACE_FIT_SCREEN);
            call(activity, "onStart");
            decoder.calls.clear();
        }
        SurfaceView video() throws Exception { return ((VLCVideoLayout) get(activity, "surface")).findViewById(R.id.surface_video); }
        List<SurfaceHolder.Callback> callbacks(SurfaceView view) {
            return new ArrayList<>(((LifecycleSurface) view).holder.getCallbacks());
        }
        void destroySurface() throws Exception {
            SurfaceView video = video();
            for (SurfaceHolder.Callback cb : callbacks(video)) cb.surfaceDestroyed(video.getHolder());
        }
        @Override public void close() throws Exception {
            player.detachViews();
            set(activity, "player", null);
            activity.finish();
            ((ExecutorService) get(activity, "teardown")).shutdownNow();
            NativePlayerRequests.INSTANCE.getResults().dispose();
        }
    }

    @Test public void pinnedAWindowDestroyUnregistersCallbacksAndCannotSelfReattach() throws Exception {
        try (Session s = new Session()) {
            SurfaceView video = s.video();
            assertTrue(s.decoder.window.areViewsAttached());
            assertFalse(s.callbacks(video).isEmpty());
            s.destroySurface();
            assertFalse("Pinned AWindow auto-detaches on SurfaceHolder destruction", s.decoder.window.areViewsAttached());
            assertTrue("No registered callback remains to observe a later surfaceCreated", s.callbacks(video).isEmpty());
            assertSame(s.player, get(s.activity, "player"));
        }
    }

    @Test public void pauseOnlyScreenBlankPausesAndResumesWithoutRecreatingIntactOutput() throws Exception {
        try (Session s = new Session()) {
            call(s.activity, "onPause");
            assertFalse("Power-button blanking may never call onStop", s.player.isPlaying());
            assertEquals(true, get(s.activity, "desiredPlaying"));
            assertTrue(s.decoder.window.areViewsAttached());
            assertEquals(false, get(s.activity, "hasFocus"));
            s.decoder.calls.clear();
            call(s.activity, "onResume");
            assertTrue(s.player.isPlaying());
            assertFalse("An intact surface must not restart the video track", s.decoder.calls.contains("attach"));
            assertFalse(s.decoder.calls.contains("detach"));
            assertFalse(s.decoder.calls.contains("seek"));
        }
    }

    @Test public void screenCycleReattachesLostOutputBeforeResumingSameMedia() throws Exception {
        try (Session s = new Session()) {
            call(s.activity, "onPause");
            call(s.activity, "onStop");
            s.destroySurface();
            assertFalse(s.decoder.window.areViewsAttached());
            s.decoder.calls.clear();
            call(s.activity, "onStart");
            call(s.activity, "onResume");
            assertTrue("Screen-on must reconnect the detached video output, not just play audio", s.decoder.window.areViewsAttached());
            assertSame("Never replace/reopen the media player for normal screen cycling", s.player, get(s.activity, "player"));
            assertEquals("Reconnect first, play only afterwards", "detach", s.decoder.calls.get(0));
            assertTrue(s.decoder.calls.indexOf("attach") < s.decoder.calls.indexOf("play"));
            assertEquals(123_456L, get(s.activity, "positionMs"));
            assertEquals(1.5f, s.player.getRate(), 0f);
            assertEquals(7, s.player.getAudioTrack()); assertEquals(11, s.player.getSpuTrack());
            assertEquals(MediaPlayer.ScaleType.SURFACE_FIT_SCREEN, s.player.getVideoScale());
            assertFalse(s.decoder.calls.contains("media")); assertFalse(s.decoder.calls.contains("seek"));
            assertFalse(s.decoder.calls.contains("stop")); assertFalse(s.decoder.calls.contains("release"));
        }
    }

    @Test public void pausedScreenCycleReconnectsVideoWithoutPlayingOrSeeking() throws Exception {
        try (Session s = new Session()) {
            s.decoder.playing = false;
            set(s.activity, "desiredPlaying", false);
            call(s.activity, "onPause");
            call(s.activity, "onStop");
            s.destroySurface();
            s.decoder.calls.clear();
            call(s.activity, "onStart");
            call(s.activity, "onResume");
            assertTrue(s.decoder.window.areViewsAttached());
            assertFalse(s.player.isPlaying());
            assertFalse(s.decoder.calls.contains("play"));
            assertFalse(s.decoder.calls.contains("seek"));
            assertSame(s.player, get(s.activity, "player"));
            assertEquals(123_456L, get(s.activity, "positionMs"));
        }
    }

    @Test public void latePipEntryReconnectsOutputAndRestoresPlaybackIntent() throws Exception {
        try (Session s = new Session()) {
            // Some transitions deliver onPause before entering PiP. Neither
            // ordering may lose the user's playback intent or the video output.
            call(s.activity, "onPause");
            assertFalse(s.player.isPlaying());
            s.destroySurface();
            s.decoder.calls.clear();
            ReflectionHelpers.setField(org.robolectric.Shadows.shadowOf(s.activity), "isInPictureInPictureMode", true);
            s.activity.onPictureInPictureModeChanged(true, new android.content.res.Configuration());
            assertTrue("Entering PiP must reconnect video before restarting audio", s.decoder.window.areViewsAttached());
            assertTrue("The lifecycle pause must not become a user pause", s.player.isPlaying());
            assertTrue(s.decoder.calls.indexOf("attach") < s.decoder.calls.indexOf("play"));
            assertFalse(s.decoder.calls.contains("media"));
            assertFalse(s.decoder.calls.contains("seek"));
            assertSame(s.player, get(s.activity, "player"));
        }
    }

    private static void pip(Session s) {
        ReflectionHelpers.setField(org.robolectric.Shadows.shadowOf(s.activity), "isInPictureInPictureMode", true);
    }
    private static void focus(Session s, int change) throws Exception {
        ((AudioManager.OnAudioFocusChangeListener) get(s.activity, "focusListener")).onAudioFocusChange(change);
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
    }
    private static int pendingTicks(Session s) throws Exception {
        int count = 0;
        android.os.Message message = ReflectionHelpers.getField(android.os.Looper.getMainLooper().getQueue(), "mMessages");
        while (message != null) {
            if (message.getCallback() == get(s.activity, "tick")) count++;
            message = ReflectionHelpers.getField(message, "next");
        }
        return count;
    }
    private static void assertSameMedia(Session s) throws Exception {
        assertSame(s.player, get(s.activity, "player"));
        assertEquals(123_456L, get(s.activity, "positionMs"));
        assertEquals(1.5f, s.player.getRate(), 0f);
        assertEquals(7, s.player.getAudioTrack()); assertEquals(11, s.player.getSpuTrack());
        assertEquals(MediaPlayer.ScaleType.SURFACE_FIT_SCREEN, s.player.getVideoScale());
        for (String forbidden : List.of("media", "seek", "stop", "release")) assertFalse(forbidden, s.decoder.calls.contains(forbidden));
    }

    @Test public void stoppedPipPausesAndAbandonsFocusWithoutChangingIntent() throws Exception {
        try (Session s = new Session()) {
            pip(s);
            call(s.activity, "onPause");
            assertTrue("Visible PiP is allowed to continue", s.player.isPlaying());
            s.decoder.time = 234_567L;
            call(s.activity, "onStop");
            assertFalse("Stopped PiP is not visible playback", s.player.isPlaying());
            assertEquals(false, get(s.activity, "hasFocus"));
            assertSame(get(s.activity, "focusRequest"), org.robolectric.Shadows.shadowOf((AudioManager) get(s.activity, "audio")).getLastAbandonedAudioFocusRequest());
            assertEquals(true, get(s.activity, "desiredPlaying"));
            assertEquals(234_567L, get(s.activity, "positionMs"));
        }
    }

    @Test public void stoppedPipRejectsLateFocusGainAndLifecycleCallbacks() throws Exception {
        try (Session s = new Session()) {
            pip(s); call(s.activity, "onPause");
            focus(s, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT);
            call(s.activity, "onStop");
            s.destroySurface(); s.decoder.calls.clear();
            focus(s, AudioManager.AUDIOFOCUS_GAIN);
            s.activity.onPictureInPictureModeChanged(true, new android.content.res.Configuration());
            s.activity.onConfigurationChanged(new android.content.res.Configuration());
            assertFalse("A delayed gain must not restart a stopped PiP decoder", s.player.isPlaying());
            assertEquals(false, get(s.activity, "hasFocus"));
            assertFalse(s.decoder.window.areViewsAttached());
            assertFalse(s.decoder.calls.contains("play"));
            assertFalse(s.decoder.calls.contains("attach"));
            assertEquals(true, get(s.activity, "desiredPlaying"));
        }
    }

    @Test public void visiblePipStartReconnectsBeforePlaybackWithoutResume() throws Exception {
        try (Session s = new Session()) {
            pip(s); call(s.activity, "onPause"); call(s.activity, "onStop");
            s.destroySurface(); s.decoder.playing = false; s.decoder.calls.clear();
            call(s.activity, "onStart");
            assertTrue("PiP may become visible without onResume", s.decoder.window.areViewsAttached());
            assertTrue(s.player.isPlaying());
            assertTrue(s.decoder.calls.indexOf("attach") < s.decoder.calls.indexOf("play"));
            assertSameMedia(s);
            s.decoder.calls.clear(); call(s.activity, "onStart");
            assertFalse("Intact repeated start is idempotent", s.decoder.calls.contains("attach"));
            assertFalse(s.decoder.calls.contains("detach"));
        }
    }

    @Test public void visiblePipConfigurationReconnectsLostOutput() throws Exception {
        try (Session s = new Session()) {
            pip(s); call(s.activity, "onPause"); s.destroySurface(); s.decoder.calls.clear();
            s.activity.onConfigurationChanged(new android.content.res.Configuration());
            assertTrue("updateVideoSurfaces alone cannot reattach AWindow", s.decoder.window.areViewsAttached());
            assertTrue(s.player.isPlaying()); assertSameMedia(s);
        }
    }

    @Test public void userPausedLatePipEntryReconnectsWithoutPlayingOrFocus() throws Exception {
        try (Session s = new Session()) {
            call(s.activity, "pauseByUser"); call(s.activity, "onPause");
            s.destroySurface(); s.decoder.calls.clear(); pip(s);
            s.activity.onPictureInPictureModeChanged(true, new android.content.res.Configuration());
            assertTrue(s.decoder.window.areViewsAttached());
            assertFalse(s.player.isPlaying()); assertFalse(s.decoder.calls.contains("play"));
            assertEquals(false, get(s.activity, "desiredPlaying"));
            assertEquals(false, get(s.activity, "hasFocus")); assertSameMedia(s);
        }
    }

    @Test public void userPausedPipStartReconnectsWithoutPlaying() throws Exception {
        try (Session s = new Session()) {
            call(s.activity, "pauseByUser"); pip(s); call(s.activity, "onPause"); call(s.activity, "onStop");
            s.destroySurface(); s.decoder.calls.clear(); call(s.activity, "onStart");
            assertTrue(s.decoder.window.areViewsAttached());
            assertFalse(s.player.isPlaying()); assertFalse(s.decoder.calls.contains("play"));
            assertEquals(false, get(s.activity, "desiredPlaying")); assertSameMedia(s);
        }
    }

    @Test public void focusDeniedLatePipEntryReconnectsButDoesNotPlay() throws Exception {
        try (Session s = new Session()) {
            call(s.activity, "onPause"); s.destroySurface(); s.decoder.calls.clear();
            org.robolectric.Shadows.shadowOf((AudioManager) get(s.activity, "audio")).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED);
            pip(s); s.activity.onPictureInPictureModeChanged(true, new android.content.res.Configuration());
            assertTrue(s.decoder.window.areViewsAttached());
            assertFalse(s.player.isPlaying()); assertFalse(s.decoder.calls.contains("play"));
            assertEquals(true, get(s.activity, "desiredPlaying"));
            assertEquals(false, get(s.activity, "hasFocus")); assertSameMedia(s);
        }
    }

    @Test public void errorRemainsPausedAcrossVisiblePipRecoveryCallbacks() throws Exception {
        try (Session s = new Session()) {
            call(s.activity, "onPause"); set(s.activity, "error", true); s.destroySurface(); s.decoder.calls.clear();
            pip(s); s.activity.onPictureInPictureModeChanged(true, new android.content.res.Configuration());
            s.activity.onConfigurationChanged(new android.content.res.Configuration()); call(s.activity, "onStart");
            assertFalse(s.player.isPlaying()); assertFalse(s.decoder.window.areViewsAttached());
            assertFalse(s.decoder.calls.contains("play")); assertFalse(s.decoder.calls.contains("attach"));
            assertEquals(true, get(s.activity, "error"));
        }
    }

    @Test public void inactivePollingIsCancelledAndVisiblePollingRestartsOnce() throws Exception {
        try (Session s = new Session()) {
            // Match onCreate's initial poll, without constructing a JNI decoder.
            ((android.os.Handler) get(s.activity, "main")).postDelayed((Runnable) get(s.activity, "tick"), 500);
            call(s.activity, "onResume"); call(s.activity, "onResume");
            assertEquals("Exactly one active 500ms poll", 1, pendingTicks(s));
            call(s.activity, "onPause");
            assertEquals("No dormant wakeups after pause", 0, pendingTicks(s));
            pip(s); s.activity.onPictureInPictureModeChanged(true, new android.content.res.Configuration());
            assertEquals(1, pendingTicks(s));
            s.activity.onConfigurationChanged(new android.content.res.Configuration());
            assertEquals(1, pendingTicks(s));
            call(s.activity, "onStop"); assertEquals(0, pendingTicks(s));
            ((Runnable) get(s.activity, "tick")).run();
            assertEquals("A stale runnable must not requeue itself", 0, pendingTicks(s));
            call(s.activity, "onStart"); assertEquals(1, pendingTicks(s));
        }
    }
}
