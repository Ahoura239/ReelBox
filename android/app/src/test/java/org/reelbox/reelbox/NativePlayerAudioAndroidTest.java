package org.reelbox.reelbox;

import android.content.Context;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Looper;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadow.api.Shadow;
import org.videolan.libvlc.AWindow;
import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.interfaces.IVLCVout;
import org.videolan.libvlc.util.DisplayManager;
import org.videolan.libvlc.util.VLCVideoLayout;
import static org.junit.Assert.*;

/** Real activity configuration/focus policy; explicit decoder/view seams, no decoded audio.
 * The real pinned LibVLC constructor runs through option normalization up to nativeNew.
 * These tests cannot establish audibility, route behavior or physical-device quality.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, shadows = {
    NativePlayerAudioAndroidTest.OptionsBoundary.class,
    NativePlayerAudioAndroidTest.DecoderBoundary.class
}, instrumentedPackages = "org.videolan.libvlc")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
public class NativePlayerAudioAndroidTest {
    private static Field field(String name) throws Exception {
        Field f = VlcPlayerActivity.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }
    private static void set(VlcPlayerActivity a, String name, Object value) throws Exception { field(name).set(a, value); }
    private static Object get(VlcPlayerActivity a, String name) throws Exception { return field(name).get(a); }
    private static Object call(VlcPlayerActivity a, String name) throws Exception {
        Method m = VlcPlayerActivity.class.getDeclaredMethod(name);
        m.setAccessible(true);
        return m.invoke(a);
    }

    /** Abort exactly at the engine's JNI boundary, after real constructor defaults run. */
    @Implements(value = LibVLC.class, callThroughByDefault = true)
    public static class OptionsBoundary {
        static List<String> options;
        @Implementation protected static void loadLibraries() { /* no host native decoder */ }
        @Implementation protected void nativeNew(String[] values, String home) {
            options = new ArrayList<>(Arrays.asList(values));
            throw new IllegalStateException("Intentional test stop at nativeNew, after option capture");
        }
    }
    @Implements(value = MediaPlayer.class, callThroughByDefault = false)
    public static class DecoderBoundary {
        int volume = 100;
        int volumeAtLastPlay = -1;
        boolean playing = true;
        final AWindow window = new AWindow(null);
        @Implementation protected int setVolume(int value) { volume = value; return 0; }
        @Implementation protected void setRate(float value) {}
        @Implementation protected void pause() { playing = false; }
        @Implementation protected void play() { volumeAtLastPlay = volume; playing = true; }
        @Implementation protected boolean isPlaying() { return playing; }
        // Audio policy only. Real view attachment is covered by the lifecycle suite.
        @Implementation protected IVLCVout getVLCVout() { return window; }
        @Implementation protected void attachViews(VLCVideoLayout layout, DisplayManager dm, boolean subtitles, boolean texture) {}
        @Implementation protected boolean isSeekable() { return true; }
        @Implementation protected long getTime() { return 12_000L; }
        @Implementation protected long getLength() { return 60_000L; }
    }
    private static class Session implements AutoCloseable {
        final VlcPlayerActivity activity = Robolectric.buildActivity(VlcPlayerActivity.class).get();
        MediaPlayer player = Shadow.newInstanceOf(MediaPlayer.class);
        DecoderBoundary decoder = Shadow.extract(player);
        Session() throws Exception {
            set(activity, "launch", NativePlayerLaunch.Companion.from(Map.of(
                "url", "https://example.invalid/audio-fixture.mp4", "title", "Audio fixture"), List.of()));
            set(activity, "player", player);
            set(activity, "started", true);
            set(activity, "foreground", true);
            set(activity, "desiredPlaying", true);
            set(activity, "hasFocus", true);
            set(activity, "audio", (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE));
            set(activity, "focusRequest", new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).build());
            set(activity, "surface", Shadow.newInstanceOf(VLCVideoLayout.class));
        }
        void replaceDecoder() throws Exception {
            player = Shadow.newInstanceOf(MediaPlayer.class);
            decoder = Shadow.extract(player);
            set(activity, "player", player);
        }
        void focus(int change) throws Exception {
            ((AudioManager.OnAudioFocusChangeListener) get(activity, "focusListener")).onAudioFocusChange(change);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
        }
        void playing() throws Exception {
            Constructor<MediaPlayer.Event> c = MediaPlayer.Event.class.getDeclaredConstructor(int.class, long.class);
            c.setAccessible(true);
            MediaPlayer.Event event = c.newInstance(MediaPlayer.Event.Playing, 0L);
            Method m = VlcPlayerActivity.class.getDeclaredMethod("handleEvent", MediaPlayer.class, MediaPlayer.Event.class);
            m.setAccessible(true);
            m.invoke(activity, player, event);
        }
        @Override public void close() throws Exception {
            set(activity, "player", null);
            activity.finish();
            ((ExecutorService) get(activity, "teardown")).shutdownNow();
            NativePlayerRequests.INSTANCE.getResults().dispose();
        }
    }
    private static List<String> launchOptions() throws Exception {
        OptionsBoundary.options = null;
        try (Session s = new Session()) {
            Method load = VlcPlayerActivity.class.getDeclaredMethod("load");
            load.setAccessible(true);
            load.invoke(s.activity);
            assertNotNull("The real activity must reach the real pinned LibVLC constructor's native boundary",
                OptionsBoundary.options);
            return List.copyOf(OptionsBoundary.options);
        }
    }
    private static String option(List<String> values, String name) {
        for (int i = 0; i < values.size(); i++) {
            String value = values.get(i);
            if (value.startsWith(name + "=")) return value.substring(name.length() + 1);
            if (value.equals(name) && i + 1 < values.size()) return values.get(i + 1);
        }
        return null;
    }
    @Test public void nativeLaunchExplicitlySelectsHighQualityResampler() throws Exception {
        List<String> options = launchOptions();
        // Pinned VLC core gives soxr score 0 (explicit-only), ugly score 2.
        // The pinned external VLC Android application's VLCOptions selects soxr.
        assertEquals("Do not silently use the pinned nearest-neighbor fallback: " + options,
            "soxr", option(options, "--audio-resampler"));
    }
    @Test public void nativeLaunchDoesNotEnableAudioBoost() throws Exception {
        List<String> options = launchOptions();
        String gain = option(options, "--gain");
        assertTrue("Unity is the pinned default; no undocumented preamp: " + options,
            gain == null || Double.parseDouble(gain) == 1.0);
        assertNull(option(options, "--audio-filter"));
    }
    @Test public void nativeLaunchPreservesPinnedBackendAndChannelDefaults() throws Exception {
        List<String> options = launchOptions();
        // SDK28 fixture has no device-specific OpenSL ES override. No forced downmix.
        assertEquals("android_audiotrack", option(options, "--aout"));
        assertNull(option(options, "--stereo-mode"));
        assertNull(option(options, "--force-dolby-surround"));
        assertNull(option(options, "--audio-channels"));
    }
    @Test public void playingEventMustNotCancelTransientAudioDucking() throws Exception {
        try (Session s = new Session()) {
            s.focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK);
            assertEquals(25, s.decoder.volume);
            s.playing();
            assertEquals("Buffering/resume Playing before AUDIOFOCUS_GAIN must retain attenuation", 25, s.decoder.volume);
        }
    }
    @Test public void focusGainRestoresUnityAfterDucking() throws Exception {
        try (Session s = new Session()) {
            s.focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK);
            s.focus(AudioManager.AUDIOFOCUS_GAIN);
            assertEquals(100, s.decoder.volume);
        }
    }
    @Test public void duckedUserPauseAndResumeStayDuckedUntilGain() throws Exception {
        try (Session s = new Session()) {
            s.focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK);
            call(s.activity, "pauseByUser");
            s.playing(); // A queued native event must not unmute a user pause.
            assertEquals(0, s.decoder.volume);
            assertFalse(s.decoder.playing);
            call(s.activity, "togglePlay");
            assertEquals("Restore the ducked level BEFORE play, not at a later Playing event", 25, s.decoder.volumeAtLastPlay);
            s.playing();
            assertEquals(25, s.decoder.volume);
            s.focus(AudioManager.AUDIOFOCUS_GAIN);
            assertEquals(100, s.decoder.volume);
        }
    }
    @Test public void gainCannotUnmuteUserPausedPreroll() throws Exception {
        try (Session s = new Session()) {
            set(s.activity, "desiredPlaying", false);
            s.player.setVolume(0);
            s.playing();
            assertEquals(0, s.decoder.volume);
            s.focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK);
            assertEquals(0, s.decoder.volume);
            s.focus(AudioManager.AUDIOFOCUS_GAIN);
            assertEquals(0, s.decoder.volume);
            assertFalse(s.decoder.playing);
            call(s.activity, "togglePlay");
            assertEquals(100, s.decoder.volumeAtLastPlay);
        }
    }
    @Test public void transientLossKeepsLatePlayingMutedUntilGainResumesAtUnity() throws Exception {
        try (Session s = new Session()) {
            s.focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK);
            s.focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT);
            s.playing();
            assertEquals(0, s.decoder.volume);
            assertFalse(s.decoder.playing);
            assertEquals(true, get(s.activity, "desiredPlaying"));
            s.focus(AudioManager.AUDIOFOCUS_GAIN);
            assertEquals(100, s.decoder.volumeAtLastPlay);
            assertTrue(s.decoder.playing);
        }
    }
    @Test public void permanentLossAndLateGainDoNotUnmuteOrResume() throws Exception {
        try (Session s = new Session()) {
            s.focus(AudioManager.AUDIOFOCUS_LOSS);
            s.playing();
            assertEquals(0, s.decoder.volume);
            s.focus(AudioManager.AUDIOFOCUS_GAIN);
            assertEquals(0, s.decoder.volume);
            assertFalse(s.decoder.playing);
            assertEquals(false, get(s.activity, "desiredPlaying"));
        }
    }
    @Test public void replacementDecoderPreservesDuckingForTheSameFocusLease() throws Exception {
        try (Session s = new Session()) {
            s.focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK);
            // Decoder replacement seam, not a native retry/release execution claim.
            s.replaceDecoder();
            s.playing();
            assertEquals(25, s.decoder.volume);
            s.focus(AudioManager.AUDIOFOCUS_GAIN);
            assertEquals(100, s.decoder.volume);
        }
    }
    @Test public void stoppedSessionRejectsLateGainThenFreshFocusRestoresUnity() throws Exception {
        try (Session s = new Session()) {
            s.focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK);
            call(s.activity, "onStop");
            s.playing();
            assertEquals(0, s.decoder.volume);
            s.focus(AudioManager.AUDIOFOCUS_GAIN);
            assertEquals(0, s.decoder.volume);
            assertEquals(false, get(s.activity, "hasFocus"));
            call(s.activity, "onStart");
            call(s.activity, "onResume");
            assertEquals(100, s.decoder.volumeAtLastPlay);
            assertTrue(s.decoder.playing);
        }
    }
    @Test public void deniedFreshFocusDoesNotUnmuteAfterBackgroundDucking() throws Exception {
        try (Session s = new Session()) {
            s.focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK);
            call(s.activity, "onPause");
            Shadows.shadowOf((AudioManager) get(s.activity, "audio"))
                .setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED);
            call(s.activity, "onResume");
            s.playing();
            assertEquals(0, s.decoder.volume);
            assertFalse(s.decoder.playing);
            assertEquals(false, get(s.activity, "hasFocus"));
        }
    }
    @Test public void freshFocusReappliesVolumeEvenIfDecoderStillReportsPlaying() throws Exception {
        try (Session s = new Session()) {
            s.focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK);
            call(s.activity, "onPause");
            // Native pause is asynchronous; recovery must not depend on a new
            // Playing event or play() call to remove the suspension mute.
            s.decoder.playing = true;
            call(s.activity, "onResume");
            assertEquals(100, s.decoder.volume);
            assertEquals("Already-playing recovery needs no extra play", -1, s.decoder.volumeAtLastPlay);
        }
    }
    @Test public void gainCannotUnmuteFailedPlayback() throws Exception {
        try (Session s = new Session()) {
            s.focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK);
            // fail() dismisses the optional error dialog then pauses the decoder.
            Method fail = VlcPlayerActivity.class.getDeclaredMethod("fail", boolean.class);
            fail.setAccessible(true);
            fail.invoke(s.activity, false);
            s.focus(AudioManager.AUDIOFOCUS_GAIN);
            s.playing();
            assertEquals(0, s.decoder.volume);
            assertFalse(s.decoder.playing);
            assertEquals(true, get(s.activity, "error"));
        }
    }
}
