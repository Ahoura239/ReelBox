package org.reelbox.reelbox

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.provider.Settings
import java.util.concurrent.Executors

/** Process-owned phone usage reporting; independent of Flutter startup. */
internal object AndroidUsage {
    private val network = Executors.newSingleThreadExecutor()
    private val post by lazy { UsagePost(Executors.newSingleThreadScheduledExecutor()) }
    private var reporter: UsageReporter? = null

    @Suppress("DEPRECATION") // Also honor the older Android TV feature declaration.
    @Synchronized
    fun onStart(context: Context) {
        try {
            if (context.packageName != "org.reelbox.app") return
            reporter?.let { it.onLaunch(); return }
            val modes = context.getSystemService(UiModeManager::class.java)
            if (modes?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEVISION)) return
            val app = context.applicationContext
            val storage by lazy { app.getSharedPreferences("reelbox_usage", Context.MODE_PRIVATE) }
            UsageReporter(
                readAndroidId = {
                    if (Build.VERSION.SDK_INT >= 26) {
                        Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
                    } else null
                },
                readLocalId = { storage.getString("local_id", null) },
                saveLocalId = { storage.edit().putString("local_id", it).commit() },
                network = network,
                send = { post.send(it) },
            ).also { reporter = it; it.onLaunch() }
        } catch (_: Exception) {
            // Startup must never depend on reporting infrastructure.
        }
    }
}
