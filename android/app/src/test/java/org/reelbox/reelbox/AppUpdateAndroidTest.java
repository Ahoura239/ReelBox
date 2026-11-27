package org.reelbox.reelbox;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.provider.Settings;
import java.io.File;
import java.nio.file.Files;
import java.security.MessageDigest;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import static org.junit.Assert.*;

/** Archive metadata/signers are fixture seams, no real APK installation claim. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
public class AppUpdateAndroidTest {
    private static final byte[] BYTES = new byte[] {1, 4, 7, 9};
    private static PackageInfo info(String name, int code, String signer) {
        PackageInfo p = new PackageInfo();
        p.packageName = name; p.versionCode = code;
        p.signingInfo = new SigningInfo();
        Shadows.shadowOf(p.signingInfo).setSignatures(new Signature[] { new Signature(signer) });
        return p;
    }
    private static String digest() throws Exception {
        StringBuilder b = new StringBuilder();
        for (byte v : MessageDigest.getInstance("SHA-256").digest(BYTES)) b.append(String.format("%02x", v));
        return b.toString();
    }
    private static File fixture(Activity a) throws Exception {
        File dir = new File(a.getCacheDir(), "updates"); dir.mkdirs();
        File apk = new File(dir, "reelbox-update-10.apk");
        Files.write(apk.toPath(), BYTES);
        Shadows.shadowOf(a.getPackageManager()).installPackage(info(a.getPackageName(), 9, "0102"));
        Shadows.shadowOf(a.getPackageManager()).setPackageArchiveInfo(apk.getCanonicalPath(), info(a.getPackageName(), 10, "0102"));
        return apk;
    }
    private static void rejected(Activity a, File apk, String hash, long size) {
        try {
            AppUpdateInstaller.verify(a, apk.getPath(), hash, 10L, size);
            fail("Unsafe update accepted");
        } catch (IllegalArgumentException expected) { }
    }
    @Test public void verifiesOwnedFileDigestPackageVersionAndInstalledSigner() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity a = controller.get(); File apk = fixture(a);
            assertEquals(apk.getCanonicalFile(), AppUpdateInstaller.verify(a, apk.getPath(), digest(), 10L, BYTES.length));
        }
    }
    @Test public void legitimateSymlinkedCacheAncestorStillVerifiesOwnedApk() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity a = controller.get(); File apk = fixture(a);
            File alias = new File(a.getCacheDir().getParentFile(), "cache-alias");
            Files.deleteIfExists(alias.toPath());
            Files.createSymbolicLink(alias.toPath(), a.getCacheDir().toPath());
            try {
                File viaAlias = new File(alias, "updates/reelbox-update-10.apk");
                assertEquals(apk.getCanonicalFile(), AppUpdateInstaller.verify(a, viaAlias.getPath(), digest(), 10L, BYTES.length));
            } finally { Files.deleteIfExists(alias.toPath()); }
        }
    }

    @Test public void rejectsTamperedSizeHashAndNonOwnedPath() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity a = controller.get(); File apk = fixture(a);
            rejected(a, apk, "0".repeat(64), BYTES.length);
            rejected(a, apk, digest(), BYTES.length + 1);
            File outside = new File(a.getCacheDir(), "not-an-update.apk"); Files.write(outside.toPath(), BYTES);
            rejected(a, outside, digest(), BYTES.length);
        }
    }
    @Test public void rejectsDifferentPackageWrongVersionAndDifferentSigner() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity a = controller.get(); File apk = fixture(a);
            for (PackageInfo wrong : new PackageInfo[] {
                info("other.app", 10, "0102"), info(a.getPackageName(), 9, "0102"),
                info(a.getPackageName(), 11, "0102"), info(a.getPackageName(), 10, "0304")
            }) {
                Shadows.shadowOf(a.getPackageManager()).setPackageArchiveInfo(apk.getCanonicalPath(), wrong);
                rejected(a, apk, digest(), BYTES.length);
            }
        }
    }
    @Test public void missingInstallPermissionOpensOnlyThisAppsSettings() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity a = controller.get(); File apk = fixture(a);
            Shadows.shadowOf(a.getPackageManager()).setCanRequestPackageInstalls(false);
            assertEquals("permission_required", AppUpdateInstaller.open(a, apk));
            Intent intent = Shadows.shadowOf(a).getNextStartedActivity();
            assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, intent.getAction());
            assertEquals("package:" + a.getPackageName(), intent.getData().toString());
        }
    }
    @Test @Config(sdk = 24)
    public void legacyAndroidVerifiesInstalledSignatures() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity a = controller.get();
            File dir = new File(a.getCacheDir(), "updates"); dir.mkdirs();
            File apk = new File(dir, "reelbox-update-10.apk"); Files.write(apk.toPath(), BYTES);
            PackageInfo installed = new PackageInfo(); installed.packageName = a.getPackageName(); installed.versionCode = 9;
            installed.signatures = new Signature[] {new Signature("0102")};
            PackageInfo candidate = new PackageInfo(); candidate.packageName = a.getPackageName(); candidate.versionCode = 10;
            candidate.signatures = new Signature[] {new Signature("0102")};
            Shadows.shadowOf(a.getPackageManager()).installPackage(installed);
            Shadows.shadowOf(a.getPackageManager()).setPackageArchiveInfo(apk.getCanonicalPath(), candidate);
            assertEquals(apk.getCanonicalFile(), AppUpdateInstaller.verify(a, apk.getPath(), digest(), 10L, BYTES.length));
            candidate.signatures = new Signature[] {new Signature("0304")};
            rejected(a, apk, digest(), BYTES.length);
        }
    }

    @Test public void installerUsesOnlyContentUriWithTemporaryReadGrant() {
        Intent intent = AppUpdateInstaller.installerIntent(Uri.parse("content://org.reelbox.app.files/app_cache/updates/reelbox-update-10.apk"));
        assertEquals(Intent.ACTION_VIEW, intent.getAction());
        assertEquals("application/vnd.android.package-archive", intent.getType());
        assertTrue((intent.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0);
        assertEquals("content", intent.getData().getScheme());
        try { AppUpdateInstaller.installerIntent(Uri.parse("file:///bad.apk")); fail(); }
        catch (IllegalArgumentException expected) { }
    }
}
