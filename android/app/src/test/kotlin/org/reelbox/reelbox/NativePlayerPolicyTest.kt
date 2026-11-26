package org.reelbox.reelbox.tests

import org.reelbox.reelbox.NativePlayerLaunch

/** JVM-only tests, run without an Android runtime or network. */
fun main() {
    val source = "https://media.example.org/a%2Fb.m3u8?sig=abc%2Bz&x=1"
    val launch = NativePlayerLaunch.from(mapOf("url" to source, "positionMs" to 12345L,
        "autoplay" to false, "title" to "عنوان"), emptyList())
    check(launch.url == source)
    check(launch.positionMs == 12345L)
    check(!launch.autoplay)
    check(launch.title == "عنوان")
    val root = java.nio.file.Files.createTempDirectory("native-player-policy").toFile()
    try {
        val local = java.io.File(root, "episode.mkv").apply { writeText("fixture") }
        check(NativePlayerLaunch.from(mapOf("url" to local.path), listOf(root)).url == local.canonicalPath)
        check(NativePlayerLaunch.from(mapOf("url" to local.toURI().toString()), listOf(root)).url == local.canonicalPath)
        val loopback = "http://127.0.0.1:49321/media/version/a.m3u8?token=opaque"
        check(!org.reelbox.reelbox.NativeUrlPolicy.allowsRemote(loopback))
        check(NativePlayerLaunch.from(mapOf("url" to loopback), emptyList()).url == loopback)
        val invalid = listOf("content://foreign/provider", "/etc/passwd", "file:///etc/passwd",
            "https://u:p@example.org/media.mp4", "javascript:alert(1)",
            java.io.File(root, "../outside.mp4").path, "file://evil.example${local.path}",
            "https://t.me/channel", java.io.File(root, "video.apk").apply { writeText("fixture") }.path)
        for (url in invalid) {
            check(runCatching { NativePlayerLaunch.from(mapOf("url" to url), listOf(root)) }.isFailure)
        }
        val outside = java.io.File(root.parentFile, "outside-native-test.mkv").apply { writeText("fixture") }
        try {
            val link = java.io.File(root, "link.mkv")
            java.nio.file.Files.createSymbolicLink(link.toPath(), outside.toPath())
            check(runCatching { NativePlayerLaunch.from(mapOf("url" to link.path), listOf(root)) }.isFailure)
        } finally { outside.delete() }
        val options = NativePlayerLaunch.from(mapOf("url" to source, "speed" to 1.25,
            "orientation" to "landscape", "videoFit" to "cover", "externalPackage" to "vlc",
            "subtitleEnabled" to false, "subtitleUrl" to local.path, "pipEnabled" to false,
            "hardwareAcceleration" to false, "positionMs" to -3), listOf(root))
        check(options.speed == 1.25f && options.orientation == "landscape" && options.videoFit == "cover")
        check(options.externalPackage == "vlc" && !options.subtitleEnabled && options.subtitleUrl == local.canonicalPath)
        check(!options.pipEnabled && !options.hardwareAcceleration && options.positionMs == 0L)
        check(runCatching { NativePlayerLaunch.from(mapOf("url" to source, "speed" to Double.NaN), emptyList()) }.isFailure)
        check(runCatching { NativePlayerLaunch.from(mapOf("url" to source, "externalPackage" to "a;b"), emptyList()) }.isFailure)
    } finally { root.deleteRecursively() }
    val gate = org.reelbox.reelbox.NativePlayerResultGate()
    val delivered = mutableListOf<Map<String, Any>>()
    check(gate.begin("title:007/source:a%2Fb", 12000L) { delivered.add(it) })
    check(!gate.begin("other", 0L) { error("Busy request replaced") })
    check(!gate.update("wrong", 1L, 2L, true, true))
    check(!gate.finish("wrong"))
    check(delivered.isEmpty())
    check(gate.update("title:007/source:a%2Fb", 32000L, 90000L, true, false))
    check(gate.finish("title:007/source:a%2Fb"))
    check(!gate.finish("title:007/source:a%2Fb"))
    check(delivered.single() == mapOf("positionMs" to 32000L, "durationMs" to 90000L,
        "opened" to true, "completed" to false))
    check(gate.begin("retry", -7L) { delivered.add(it) })
    gate.update("retry", Long.MAX_VALUE, 123L, true, true)
    gate.finish("retry")
    check(delivered.last()["positionMs"] == 123L && delivered.last()["completed"] == true)
    check(gate.begin("destroy", 42L) { delivered.add(it) })
    gate.dispose()
    gate.dispose()
    check(delivered.size == 3 && delivered.last()["positionMs"] == 42L && delivered.last()["opened"] == false)
    check(gate.begin("reentrant", 0L) { check(gate.begin("next", 0L) {}) })
    check(gate.finish("reentrant"))
    check(gate.activeId == "next")
    gate.dispose()
    check(gate.begin("detached-engine", 9L) { throw IllegalStateException("Flutter engine detached") })
    check(runCatching { gate.finish("detached-engine") }.getOrDefault(false))
    check(gate.activeId == null)
    check(!gate.finish("detached-engine"))
    check(gate.begin("oversized-metadata", Long.MAX_VALUE) { delivered.add(it) })
    gate.update("oversized-metadata", Long.MAX_VALUE, Long.MAX_VALUE, true, false)
    gate.finish("oversized-metadata")
    check(delivered.last()["durationMs"] == Long.MAX_VALUE / 1000L)
    check(delivered.last()["positionMs"] == Long.MAX_VALUE / 1000L)
    println("Native player launch/policy and exactly-once result regression cases passed")
}
