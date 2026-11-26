package org.reelbox.reelbox

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.security.cert.Certificate
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

private const val SSAID_HASH = "68cf7e729f6be2085d3110c2943f188cf58914cacbbc098bfbac1ca5a41692aa"
private const val LOCAL_ID = "12345678-1234-4321-9234-123456789abc"
private const val LOCAL_HASH = "07d3adefb39ee3c1af3c0f5a8f55e1935fbb1a64ff28c234252ac4373a2edbb0"

private class Fixture {
    var androidId: String? = "0123456789ABCDEF"
    var idReads = 0
    var localId: String? = null
    var idSavesWork = true
    val jobs = ArrayDeque<Runnable>()
    val posts = mutableListOf<String>()

    fun reporter() = UsageReporter(

        readAndroidId = { idReads++; androidId },
        readLocalId = { localId },
        saveLocalId = { if (idSavesWork) { localId = it; true } else false },
        network = Executor { jobs.addLast(it) },
        send = { posts.add(it) },
        newLocalId = { LOCAL_ID },
    )

    fun drain() { while (jobs.isNotEmpty()) jobs.removeFirst().run() }
}

private class Connection(
    url: URL,
    private val status: Int,
    private val offline: Boolean,

) : HttpsURLConnection(url) {
    val written = ByteArrayOutputStream()
    var responseChecks = 0
    var disconnected = false
    var length = 0
    override fun setFixedLengthStreamingMode(length: Int) { this.length = length }
    override fun getOutputStream(): ByteArrayOutputStream {

        if (offline) throw IOException("offline")
        return written
    }
    override fun getResponseCode(): Int { responseChecks++; return status }
    override fun getInputStream() = error("The reporter must not read response bodies")
    override fun disconnect() { disconnected = true }
    override fun usingProxy() = false
    override fun connect() = Unit
    override fun getCipherSuite() = "fixture"
    override fun getLocalCertificates(): Array<Certificate>? = null
    override fun getServerCertificates(): Array<Certificate>? = null
}

// Standalone JVM test, matching the repository's native policy test harness.
fun main() {
    Fixture().apply {
        val reporter = reporter()
        reporter.onLaunch()
        reporter.onLaunch() // Two onStart callbacks, one process.
        check(idReads == 0 && posts.isEmpty() && jobs.size == 1)
        drain()
        check(idReads == 1 && localId == null && posts == listOf(SSAID_HASH)) {
            "A fresh phone app launch must report automatically without preferences or UI"
        }
        val newProcess = reporter()
        newProcess.onLaunch()
        newProcess.onLaunch()
        drain()
        check(idReads == 2 && posts == listOf(SSAID_HASH, SSAID_HASH) && localId == null)
    }
    for (badId in listOf(null, "", "0000000000000000", "not an Android ID")) {
        Fixture().apply {

            androidId = badId
            reporter().onLaunch()
            drain()
            check(posts == listOf(LOCAL_HASH) && localId == LOCAL_ID)
            reporter().onLaunch()
            drain()
            check(posts == listOf(LOCAL_HASH, LOCAL_HASH))
        }
    }
    Fixture().apply {
        androidId = null
        idSavesWork = false
        reporter().onLaunch()
        drain()
        check(posts.isEmpty())
    }

    val deadlines = Executors.newSingleThreadScheduledExecutor()
    try {
        for ((status, offline) in listOf(204 to false, 200 to false, 307 to false, 503 to false, 0 to true)) {
            var opened = 0
            lateinit var connection: Connection
            val reporter = UsagePost(deadlines) { url ->
                opened++
                check(url.toString() == "https://reelbox.dartty.top/api/android-usage")
                Connection(url, status, offline).also { connection = it }
            }
            check(!reporter.send("invalid"))
            check(opened == 0)
            check(reporter.send(SSAID_HASH) == (status == 204))
            check(opened == 1 && connection.disconnected)
            check(connection.requestMethod == "POST" && !connection.instanceFollowRedirects)
            check(connection.connectTimeout in 1..5000 && connection.readTimeout in 1..5000)
            check(connection.getRequestProperty("Content-Type") == "application/json")
            check(connection.getRequestProperty("User-Agent") == "Reelbox-Android-Usage/1")
            if (!offline) {
                check(connection.written.toString("UTF-8") == "{\"device_id\":\"$SSAID_HASH\"}")
                check(connection.length == connection.written.size() && connection.responseChecks == 1)
            }
        }

    } finally {
        deadlines.shutdownNow()
    }
    println("UsageReporterTest passed: automatic cold launch, single dispatch, identity fallback, and fixed HTTPS POST")
}
