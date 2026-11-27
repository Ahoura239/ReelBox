package org.reelbox.reelbox

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.security.MessageDigest

/** First-party self updates only. Verification runs off Android's main thread.
 * Android's package installer always owns final consent and signature checks. */
object AppUpdateInstaller {
    // SHA-256 of the signing certificate on the public ReelBox phone APK.
    private const val WEBSITE_SIGNER = "d684537f3637fde36c9e7b065b5acd78499c02d345c34bf87857b13ed1d8b87d"

    @JvmStatic
    fun canUseWebsiteUpdates(context: Context): Boolean = try {
        context.packageName == "org.reelbox.app" &&
            signers(context.packageManager.getPackageInfo(context.packageName, signingFlags())) == setOf(WEBSITE_SIGNER)
    } catch (_: Exception) {
        false
    }

    @Suppress("DEPRECATION")
    private fun signingFlags(): Int = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    private fun version(info: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo): Set<String> {
        val certificates = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        return certificates?.map { digest(it.toByteArray()) }?.toSet() ?: emptySet()
    }
    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @JvmStatic
    @Suppress("DEPRECATION")
    fun verify(context: Context, path: String, hash: String, expectedVersion: Long, size: Long): File {
        require(expectedVersion in 1..2100000000L && size in 1..268435456L)
        require(Regex("[0-9a-f]{64}").matches(hash))
        val expected = File(context.cacheDir, "updates/reelbox-update-$expectedVersion.apk").canonicalFile
        val supplied = File(path)
        // Android may expose the same private cache through /data/user/0 and
        // /data/data. Canonical ownership is what matters, not spelling.
        require(supplied.isAbsolute && supplied.canonicalFile == expected)
        val file = expected
        require(file.isFile && file.length() == size)
        val checksum = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { source ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = source.read(buffer)
                if (count < 0) break
                checksum.update(buffer, 0, count)
            }
        }
        val actual = checksum.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        require(MessageDigest.isEqual(actual.toByteArray(Charsets.US_ASCII), hash.toByteArray(Charsets.US_ASCII)))
        val pm = context.packageManager
        val flags = signingFlags()
        val installed = pm.getPackageInfo(context.packageName, flags)
        val candidate = pm.getPackageArchiveInfo(file.path, flags)
        require(candidate != null && candidate.packageName == context.packageName)
        require(version(candidate) == expectedVersion && version(candidate) > version(installed))
        val installedSigners = signers(installed)
        require(installedSigners.isNotEmpty() && signers(candidate) == installedSigners)
        return file.canonicalFile
    }

    @JvmStatic
    fun installerIntent(uri: Uri): Intent {
        require(uri.scheme == "content")
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    @JvmStatic
    fun open(activity: Activity, file: File): String {
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}")))
            return "permission_required"
        }
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.files", file)
        activity.startActivity(installerIntent(uri))
        return "installer_opened"
    }
}
