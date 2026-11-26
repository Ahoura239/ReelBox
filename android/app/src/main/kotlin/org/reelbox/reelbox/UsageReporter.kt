package org.reelbox.reelbox

import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

/** One best-effort launch report per process. No UI or library access. */
internal class UsageReporter(
    private val readAndroidId: () -> String?,
    private val readLocalId: () -> String?,
    private val saveLocalId: (String) -> Boolean,
    private val network: Executor,
    private val send: (String) -> Unit,
    private val newLocalId: () -> String = { UUID.randomUUID().toString() },
) {
    private val started = AtomicBoolean(false)

    fun onLaunch() {
        if (!started.compareAndSet(false, true)) return
        try {
            network.execute {
                try {
                    pseudonym()?.let(send)
                } catch (_: Exception) {
                    // Reporting is best-effort, including socket cleanup failures.
                }
            }
        } catch (_: Exception) {
            // Optional reporting must never delay startup or surface an error.
        }
    }

    private fun pseudonym(): String? {
        val androidId = try { readAndroidId() } catch (_: Exception) { null }
        val input = if (androidId != null && ANDROID_ID.matches(androidId) && androidId.any { it != '0' }) {
            "ssaid:${androidId.lowercase(Locale.ROOT).padStart(16, '0')}"
        } else {
            val localId = readLocalId()?.takeIf { LOCAL_ID.matches(it) } ?: newLocalId().also {
                if (!saveLocalId(it)) return null
            }
            "installation:$localId"
        }
        val hash = MessageDigest.getInstance("SHA-256").digest("reelbox:android-usage:v1:$input".toByteArray())
        return buildString(64) {
            for (byte in hash) {
                append(HEX[(byte.toInt() ushr 4) and 15])
                append(HEX[byte.toInt() and 15])
            }
        }
    }

    private companion object {
        val ANDROID_ID = Regex("[0-9a-fA-F]{1,16}")
        val LOCAL_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
        const val HEX = "0123456789abcdef"
    }
}

/** Fixed-origin, single-attempt transport. No response body, redirects, or retries. */
internal class UsagePost(
    private val timer: ScheduledExecutorService,
    private val open: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
) {
    private val active = AtomicReference<HttpsURLConnection?>(null)

    fun send(deviceId: String): Boolean {
        if (!DEVICE_ID.matches(deviceId)) return false
        val expiresAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        fun stopped() = System.nanoTime() - expiresAt >= 0
        val deadline = timer.schedule({
            active.get()?.disconnect()
        }, 6, TimeUnit.SECONDS)
        var opened: HttpsURLConnection? = null
        try {
            val connection = open(ENDPOINT)
            opened = connection
            active.set(connection)
            if (stopped()) return false
            val body = "{\"device_id\":\"$deviceId\"}".toByteArray()
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 3_000
            connection.readTimeout = 3_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            // Android's default User-Agent may contain OS/build/model details.
            connection.setRequestProperty("User-Agent", "Reelbox-Android-Usage/1")
            connection.setFixedLengthStreamingMode(body.size)
            if (stopped()) return false
            connection.outputStream.use {
                if (stopped()) return false
                it.write(body)
            }
            return !stopped() && connection.responseCode == 204 && !stopped()
        } catch (_: Exception) {
            return false
        } finally {
            deadline.cancel(false)
            active.compareAndSet(opened, null)
            opened?.disconnect()
        }
    }

    private companion object {
        val ENDPOINT = URL("https://reelbox.dartty.top/api/android-usage")
        val DEVICE_ID = Regex("[0-9a-f]{64}")
    }
}
