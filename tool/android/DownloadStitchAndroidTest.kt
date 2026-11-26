package com.bbflight.background_downloader

import android.content.Context
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

/** Real Android task paths + freshly compiled production stitching, no network/scheduler. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class DownloadStitchAndroidTest {
    @Test fun firstParallelDownloadCreatesOfflineDirectory() = exercise()
    @Test fun nestedDestinationDirectoriesAreCreated() = exercise(directory = "offline/new/season-1")
    @Test fun existingDirectoryAndOutputAreSupported() = exercise(existingOutput = true)
    @Test fun blockedParentIsAFileSystemFailure() = exercise(blockedParent = true)
    @Test fun missingChunkIsNotReportedAsComplete() = exercise(missingChunk = true)

    private fun exercise(
        directory: String = "offline",
        existingOutput: Boolean = false,
        blockedParent: Boolean = false,
        missingChunk: Boolean = false
    ) {
        val app = RuntimeEnvironment.getApplication() as Context
        val parent = Task(
            taskId = "first-parallel", url = "https://example.invalid/video.mkv",
            filename = "Black Clover قسمت 48.mkv", headers = emptyMap(),
            directory = directory, baseDirectory = BaseDirectory.applicationSupport,
            group = "reelbox.downloads", updates = Updates.statusAndProgress,
            taskType = "ParallelDownloadTask"
        )
        val output = File(parent.filePath(app))
        output.parentFile!!.deleteRecursively()
        assertFalse("Fresh-install fixture must have no offline directory", output.parentFile!!.exists())
        if (existingOutput) {
            output.parentFile!!.mkdirs()
            output.writeText("old incomplete output")
        }
        if (blockedParent) output.parentFile!!.writeText("not a directory")
        // An ordinary private-file write works without any storage permissions.
        val privateProbe = File(app.filesDir, "permission-probe")
        privateProbe.writeText("private storage works")
        assertEquals("private storage works", privateProbe.readText())
        privateProbe.delete()
        val chunks = listOf(
            Chunk(parent, parent.url, "stitch-last", 4L, 7L),
            Chunk(parent, parent.url, "stitch-first", 0L, 3L)
        )
        for (chunk in chunks) {
            val file = File(chunk.task.filePath(app))
            file.parentFile!!.mkdirs()
            if (!(missingChunk && chunk.fromByte == 0L)) {
                file.writeBytes(if (chunk.fromByte == 0L) byteArrayOf(0, 1, 2, 3) else byteArrayOf(4, 5, 6, 7))
            }
            chunk.status = TaskStatus.complete
        }
        val context = Proxy.newProxyInstance(
            TaskJobContext::class.java.classLoader, arrayOf(TaskJobContext::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getAppContext" -> app
                "getTask" -> parent
                else -> error("Unexpected context method: ${method.name}")
            }
        } as TaskJobContext
        val runner = ParallelDownloadTaskRunner(context)
        val field = ParallelDownloadTaskRunner::class.java.getDeclaredField("chunks")
        field.isAccessible = true
        field.set(runner, chunks)
        val method = ParallelDownloadTaskRunner::class.java.getDeclaredMethod("stitchChunks", Continuation::class.java)
        method.isAccessible = true
        try {
            val status = runBlocking {
                suspendCoroutine<TaskStatus> { continuation ->
                    try {
                        val value = method.invoke(runner, continuation)
                        if (value !== COROUTINE_SUSPENDED) continuation.resume(value as TaskStatus)
                    } catch (error: java.lang.reflect.InvocationTargetException) {
                        continuation.resumeWithException(error.targetException)
                    }
                }
            }
            if (blockedParent || missingChunk) {
                assertEquals(TaskStatus.failed, status)
                assertEquals(ExceptionType.fileSystem, runner.taskException?.type)
                val expected = if (blockedParent) "Cannot create download directory" else "Missing chunk file"
                assertTrue(runner.taskException?.description?.contains(expected) == true)
            } else {
                assertEquals("Error stitching chunks: ${runner.taskException?.description}", TaskStatus.complete, status)
                assertTrue(output.isFile)
                assertArrayEquals(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7), output.readBytes())
            }
            assertTrue("Chunks should be cleaned up", chunks.all { !File(it.task.filePath(app)).exists() })
        } finally {
            output.parentFile!!.deleteRecursively()
            chunks.forEach { File(it.task.filePath(app)).delete() }
        }
    }
}
