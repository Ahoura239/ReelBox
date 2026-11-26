package org.reelbox.reelbox;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import kotlin.Unit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.videolan.libvlc.MediaPlayer;
import static org.junit.Assert.*;

/** Drives the actual activity event handler and result gate, without a decoder.
 * Event/checkpoint fixtures are explicit; this is not device/network playback.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
public class NativePlayerTimingAndroidTest {
    private static Field field(String name) throws Exception {
        Field field = VlcPlayerActivity.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
    private static void set(VlcPlayerActivity activity, String name, Object value) throws Exception {
        field(name).set(activity, value);
    }
    private static Object get(VlcPlayerActivity activity, String name) throws Exception {
        return field(name).get(activity);
    }
    private static void event(VlcPlayerActivity activity, int type, long value) throws Exception {
        Constructor<MediaPlayer.Event> constructor = MediaPlayer.Event.class.getDeclaredConstructor(int.class, long.class);
        constructor.setAccessible(true);
        MediaPlayer.Event event = constructor.newInstance(type, value);
        Method handler = VlcPlayerActivity.class.getDeclaredMethod("handleEvent", MediaPlayer.class, MediaPlayer.Event.class);
        handler.setAccessible(true);
        // These timing/EOF branches use activity state, not a decoder instance.
        // Deliberately do not start LibVLC/JNI or invent a decoded frame.
        handler.invoke(activity, null, event);
    }
    private static VlcPlayerActivity checkpoint(long position, long duration, boolean opened) throws Exception {
        VlcPlayerActivity activity = Robolectric.buildActivity(VlcPlayerActivity.class).get();
        set(activity, "positionMs", position);
        set(activity, "durationMs", duration);
        set(activity, "opened", opened);
        return activity;
    }
    private static void close(VlcPlayerActivity activity) throws Exception {
        activity.finish();
        ((ExecutorService) get(activity, "teardown")).shutdownNow();
        NativePlayerRequests.INSTANCE.getResults().dispose();
    }

    @Implements(value = MediaPlayer.class, callThroughByDefault = false)
    public static class SeekDecoder {
        static long lastSeek;
        @Implementation protected boolean isSeekable() { return true; }
        @Implementation protected long getLength() { return 120_000L; }
        @Implementation protected long setTime(long value) { lastSeek = value; return 0; }
    }

    @Test
    @Config(shadows = SeekDecoder.class, instrumentedPackages = "org.videolan.libvlc")
    public void retrySeekKeepsCheckpointWhenDecoderLengthTemporarilyShrinks() throws Exception {
        VlcPlayerActivity activity = checkpoint(300_000L, 3_600_000L, true);
        MediaPlayer decoder = Shadow.newInstanceOf(MediaPlayer.class);
        set(activity, "player", decoder);
        set(activity, "pendingSeek", 300_000L);
        SeekDecoder.lastSeek = -1;
        try {
            Method seek = VlcPlayerActivity.class.getDeclaredMethod("applyPendingSeek");
            seek.setAccessible(true);
            seek.invoke(activity);
            assertEquals("Retry must not resume at a shorter, transient length", 300_000L, SeekDecoder.lastSeek);
            assertEquals(300_000L, get(activity, "positionMs"));
        } finally {
            set(activity, "player", null); // No decoder/JNI was constructed.
            close(activity);
        }
    }

    @Test public void overrunTimeSampleCannotBeClampedIntoSuccessfulCompletion() throws Exception {
        VlcPlayerActivity activity = checkpoint(180_000L, 3_600_000L, true);
        List<Map<String, ? extends Object>> results = new ArrayList<>();
        NativePlayerResultGate gate = NativePlayerRequests.INSTANCE.getResults();
        gate.dispose();
        assertTrue(gate.begin("overrun", 0L, value -> { results.add(value); return Unit.INSTANCE; }));
        set(activity, "requestId", "overrun");
        try {
            event(activity, MediaPlayer.Event.TimeChanged, 3_600_001L);
            event(activity, MediaPlayer.Event.EndReached, 0);
            assertFalse("A clamped overrun must not authorize auto-next", activity.isFinishing());
            assertEquals(3_600_001L, get(activity, "positionMs"));
            assertEquals(false, get(activity, "completed"));
            gate.finish("overrun");
            assertEquals(3_600_001L, results.get(0).get("positionMs"));
            assertEquals("Inconsistent duration is unknown, not a fake 100%", 0L, results.get(0).get("durationMs"));
        } finally { close(activity); }
    }

    @Test public void transientLengthChangesKeepKnownDurationAndActualCheckpoint() throws Exception {
        for (long reported : new long[] {120_000L, 0L, -1L}) {
            VlcPlayerActivity activity = checkpoint(300_000L, 3_600_000L, true);
            try {
                event(activity, MediaPlayer.Event.LengthChanged, reported);
                assertEquals("Transient length must not replace known episode duration", 3_600_000L, get(activity, "durationMs"));
                assertEquals("Length metadata must not move the playback checkpoint", 300_000L, get(activity, "positionMs"));
            } finally { close(activity); }
        }
    }

    @Test public void unknownDurationEndCannotClaimCompletion() throws Exception {
        VlcPlayerActivity activity = checkpoint(180_000L, 0L, true);
        try {
            event(activity, MediaPlayer.Event.EndReached, 0);
            assertFalse(activity.isFinishing());
            assertEquals(false, get(activity, "completed"));
            assertEquals(180_000L, get(activity, "positionMs"));
        } finally { close(activity); }
    }

    @Test public void pendingResumeSeekCannotClaimCompletion() throws Exception {
        VlcPlayerActivity activity = checkpoint(3_599_500L, 3_600_000L, true);
        set(activity, "pendingSeek", 3_599_500L);
        try {
            event(activity, MediaPlayer.Event.EndReached, 0);
            assertFalse(activity.isFinishing());
            assertEquals(false, get(activity, "completed"));
        } finally { close(activity); }
    }

    @Test public void neverOpenedDecoderCannotClaimCompletion() throws Exception {
        VlcPlayerActivity activity = checkpoint(3_600_000L, 3_600_000L, false);
        try {
            event(activity, MediaPlayer.Event.EndReached, 0);
            assertFalse(activity.isFinishing());
            assertEquals(false, get(activity, "completed"));
        } finally { close(activity); }
    }

    @Test public void realNearEndStillCompletesNormally() throws Exception {
        VlcPlayerActivity activity = checkpoint(3_599_500L, 3_600_000L, true);
        try {
            event(activity, MediaPlayer.Event.EndReached, 0);
            assertTrue(activity.isFinishing());
            assertEquals(true, get(activity, "completed"));
            assertEquals(3_600_000L, get(activity, "positionMs"));
        } finally { close(activity); }
    }

    @Test public void prematureEndDoesNotFinishOrManufacture100Percent() throws Exception {
        VlcPlayerActivity activity = checkpoint(180_000L, 3_600_000L, true);
        List<Map<String, ? extends Object>> results = new ArrayList<>();
        NativePlayerResultGate gate = NativePlayerRequests.INSTANCE.getResults();
        gate.dispose();
        assertTrue(gate.begin("early-eof", 0L, value -> { results.add(value); return Unit.INSTANCE; }));
        set(activity, "requestId", "early-eof");
        try {
            event(activity, MediaPlayer.Event.EndReached, 0);
            assertFalse("An early decoder EOF must not finish the activity and auto-next", activity.isFinishing());
            assertEquals("Keep the actual three-minute checkpoint", 180_000L, get(activity, "positionMs"));
            assertEquals(false, get(activity, "completed"));
            assertEquals("Show recovery instead of silently skipping the episode", true, get(activity, "error"));
            gate.finish("early-eof");
            assertEquals(1, results.size());
            assertEquals(180_000L, results.get(0).get("positionMs"));
            assertEquals(3_600_000L, results.get(0).get("durationMs"));
            assertEquals(false, results.get(0).get("completed"));
        } finally { close(activity); }
    }
}
