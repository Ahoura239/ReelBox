package org.reelbox.reelbox

import android.app.PictureInPictureParams
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.util.Rational
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

/** Window-scoped brightness, system stream volume, ACTION_VIEW and Android PiP.
 * No overlay, storage, write-settings or broad media permissions are requested. */
class MainActivity : FlutterActivity() {
    private lateinit var mediaChannel: MethodChannel
    private var playerActive = false
    private var nativePlayerRequestId: String? = null
    private var updateChannel: MethodChannel? = null

    private val updateExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val updateBusy = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        nativePlayerRequestId = savedInstanceState?.getString(NativePlayerRequests.REQUEST_ID)
        super.onCreate(savedInstanceState)
    }

    override fun onStart() {
        super.onStart()
        AndroidUsage.onStart(applicationContext)
    }

    override fun onSaveInstanceState(outState: android.os.Bundle) {
        nativePlayerRequestId?.let { outState.putString(NativePlayerRequests.REQUEST_ID, it) }
        super.onSaveInstanceState(outState)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != NativePlayerRequests.REQUEST_CODE) return
        val id = data?.getStringExtra(NativePlayerRequests.REQUEST_ID) ?: nativePlayerRequestId ?: return
        if (id != NativePlayerRequests.results.activeId) return
        if (data?.hasExtra("positionMs") == true) {
            NativePlayerRequests.results.update(id, data.getLongExtra("positionMs", 0),
                data.getLongExtra("durationMs", 0), data.getBooleanExtra("opened", false),
                data.getBooleanExtra("completed", false))
        }
        nativePlayerRequestId = null
        NativePlayerRequests.results.finish(id)
    }
    private var cast: ReelboxCast? = null
    private fun castBridge(): ReelboxCast = cast ?: ReelboxCast(this, mediaChannel).also { cast = it }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        updateChannel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "org.reelbox/update").also { channel ->
            channel.setMethodCallHandler { call, result ->
                if (call.method != "installUpdate") {
                    result.notImplemented()
                } else if (!updateBusy.compareAndSet(false, true)) {
                    result.error("UPDATE_BUSY", "An update is already being verified.", null)
                } else {
                    val args = call.arguments as? Map<*, *>
                    val path = args?.get("path") as? String
                    val hash = args?.get("sha256") as? String
                    val version = args?.get("versionCode")
                    val size = args?.get("sizeBytes")
                    if (path == null || hash == null || (version !is Int && version !is Long) || (size !is Int && size !is Long)) {
                        updateBusy.set(false)
                        result.error("UPDATE_INVALID", "Invalid update metadata.", null)
                    } else updateExecutor.execute {
                        val file = try {
                            AppUpdateInstaller.verify(this, path, hash, (version as Number).toLong(), (size as Number).toLong())
                        } catch (_: Exception) { null }
                        runOnUiThread {
                            try {
                                if (isFinishing || isDestroyed || file == null) {
                                    result.error("UPDATE_INVALID", "The update could not be verified.", null)
                                } else result.success(AppUpdateInstaller.open(this, file))
                            } catch (_: Exception) {
                                result.error("UPDATE_INSTALL", "Android could not open the update installer.", null)
                            } finally { updateBusy.set(false) }
                        }
                    }
                }
            }
        }
        mediaChannel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "org.reelbox/media")
        NativeMediaEvents.channel = mediaChannel
        mediaChannel.setMethodCallHandler { call, result ->
            try {
                when (call.method) {
                    "setPlayerActive" -> {
                        playerActive = call.argument<Boolean>("active") ?: false
                        result.success(null)
                    }
                    "isInPip" -> result.success(Build.VERSION.SDK_INT >= 26 && isInPictureInPictureMode)
                    "enterPip" -> result.success(enterPlayerPip())
                    "getVolume" -> {
                        val audio = getSystemService(AUDIO_SERVICE) as AudioManager
                        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        result.success(if (max > 0) audio.getStreamVolume(AudioManager.STREAM_MUSIC).toDouble() / max else 0.0)
                    }
                    "setVolume" -> {
                        val audio = getSystemService(AUDIO_SERVICE) as AudioManager
                        val value = (call.argument<Number>("value")?.toDouble() ?: 0.5).coerceIn(0.0, 1.0)
                        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, (value * max).toInt(), 0)
                        result.success(null)
                    }
                    "getBrightness" -> result.success(window.attributes.screenBrightness.toDouble())
                    "getEffectiveBrightness" -> {
                        val windowValue = window.attributes.screenBrightness
                        val value = if (windowValue >= 0) windowValue.toDouble() else
                            android.provider.Settings.System.getInt(contentResolver,
                                android.provider.Settings.System.SCREEN_BRIGHTNESS, 128) / 255.0
                        result.success(value.coerceIn(0.0, 1.0))
                    }
                    "setBrightness" -> {
                        val value = call.argument<Number>("value")?.toFloat() ?: -1f
                        val attributes = window.attributes
                        attributes.screenBrightness = if (value < 0) -1f else value.coerceIn(0.01f, 1f)
                        window.attributes = attributes
                        result.success(null)
                    }
                    "backgroundPlayback" -> {
                        if (call.argument<Boolean>("enabled") == true) {
                            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 3041)
                            }
                            BackgroundPlaybackService.start(this, call.arguments as? Map<*, *> ?: emptyMap<Any, Any>())
                        } else BackgroundPlaybackService.stop(this)
                        result.success(null)
                    }
                    "backgroundPlaybackUpdate" -> {
                        BackgroundPlaybackService.update(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>())
                        result.success(null)
                    }
                    "backgroundPlaybackStop" -> { BackgroundPlaybackService.stop(this); result.success(null) }
                    "castShowPicker" -> result.success(castBridge().showPicker())
                    "castGetState" -> result.success(castBridge().getState())
                    "castLoad" -> castBridge().load(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>(), result)
                    "castCommand" -> castBridge().command(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>(), result)
                    "castDisconnect" -> { castBridge().disconnect(); result.success(null) }
                    "openNativePlayer" -> {
                        val launch = NativePlayerLaunch.from(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>(),
                            VlcPlayerActivity.ownedRoots(this))
                        val id = java.util.UUID.randomUUID().toString()
                        if (!NativePlayerRequests.results.begin(id, launch.positionMs) { result.success(it) }) {
                            result.error("NATIVE_PLAYER_BUSY", "A native player is already open.", null)
                        } else {
                            nativePlayerRequestId = id
                            try {
                                startActivityForResult(VlcPlayerActivity.intent(this, launch, id), NativePlayerRequests.REQUEST_CODE)
                            } catch (_: Exception) {
                                NativePlayerRequests.results.finish(id)
                                nativePlayerRequestId = null
                            }
                        }
                    }
                    "openExternal" -> result.success(NativeFileIntents(this).openExternal(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>()))
                    "openDownloader" -> result.success(NativeFileIntents(this).openDownloader(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>()))
                    "revealFile" -> result.success(NativeFileIntents(this).revealFile(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>()))
                    "openEmbedded" -> {
                        val url = call.argument<String>("url").orEmpty()
                        require(NativeUrlPolicy.allowsRemote(url))
                        startActivity(Intent(this, EmbeddedVideoActivity::class.java).putExtra("url", url)
                            .putExtra("title", call.argument<String>("title").orEmpty()))
                        result.success(true)
                    }
                    else -> result.notImplemented()
                }
            } catch (error: Exception) {
                result.error("MEDIA_PLATFORM", "Android could not perform this media operation.", null)
            }
        }
    }

    override fun onDestroy() {

        updateChannel?.setMethodCallHandler(null)
        updateChannel = null
        updateExecutor.shutdownNow()
        // Keep a pending reply through host configuration changes; a permanently
        // closing host must not leak the result callback or native activity.
        if (!isChangingConfigurations && nativePlayerRequestId != null &&
            nativePlayerRequestId == NativePlayerRequests.results.activeId) {
            finishActivity(NativePlayerRequests.REQUEST_CODE)
            NativePlayerRequests.results.dispose()
            nativePlayerRequestId = null
        }
        cast?.dispose()
        cast = null
        if (::mediaChannel.isInitialized && NativeMediaEvents.channel === mediaChannel) {
            BackgroundPlaybackService.stop(this)
            NativeMediaEvents.channel = null
            mediaChannel.setMethodCallHandler(null)
        }
        super.onDestroy()
    }

    private fun enterPlayerPip(): Boolean {
        if (Build.VERSION.SDK_INT < 26 || !packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return false
        return enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build())
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (playerActive) enterPlayerPip()
    }

    override fun onPictureInPictureModeChanged(inPip: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(inPip, newConfig)
        if (::mediaChannel.isInitialized) mediaChannel.invokeMethod("pipChanged", inPip)
    }
}
