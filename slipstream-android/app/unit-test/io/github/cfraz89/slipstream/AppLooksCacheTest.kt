package io.github.cfraz89.slipstream

import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppLooksCacheTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val cache = LooksCache()
    private val folder get() = File(tmp.root, "looks")
    private fun write(app: String, contents: String) {
        cache.save(cache.reserve(folder, app)) {
            it.write(contents.toByteArray())
            true
        }
    }

    @Test
    fun latestCaptureWinsEvenWhenFirstCompressionFinishesLast() {
        write("music", "previous")
        val old = cache.reserve(folder, "music")
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val worker = thread {
            try {
                cache.save(old) {
                    it.write("older".toByteArray())
                    started.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    true
                }
            } catch (e: Throwable) {
                failure.set(e)
            }
        }
        try {
            assertTrue(started.await(10, TimeUnit.SECONDS))
            assertEquals("previous", cache.file(folder, "music").readText())
            write("music", "latest")
            assertEquals("latest", cache.file(folder, "music").readText())
        } finally {
            release.countDown()
            worker.join(10_000)
        }
        assertFalse(worker.isAlive)
        failure.get()?.let { throw AssertionError(it) }
        assertEquals("latest", cache.file(folder, "music").readText())
        assertEquals(listOf("music.webp"), folder.list()!!.toList())
    }

    @Test
    fun pruneInvalidatesInFlightAndQueuedCapturesWithoutTouchingKeptWrites() {
        write("removed", "previous")
        write("kept", "previous")
        val queued = cache.reserve(folder, "queued")
        val removed = cache.reserve(folder, "removed")
        cache.save(cache.reserve(folder, "kept")) { keptStream ->
            keptStream.write("new".toByteArray())
            cache.save(removed) { removedStream ->
                removedStream.write("obsolete".toByteArray())
                File(folder, "orphan.part").writeText("crashed")
                cache.retain(folder, setOf("kept"))
                assertFalse(cache.file(folder, "removed").exists())
                assertEquals(2, folder.listFiles()!!.count { it.extension == "part" })
                true
            }
            true
        }
        cache.save(queued) { error("Pruned queued work must not encode") }
        assertEquals(listOf("kept.webp"), folder.list()!!.toList())
        assertEquals("new", cache.file(folder, "kept").readText())

        // Apps visited after retention can be admitted normally.
        write("removed", "new visit")
        assertEquals("new visit", cache.file(folder, "removed").readText())
    }

    @Test
    fun compressionFailurePreservesLastPublishedImageAndCleansTempFile() {
        write("music", "previous")
        try {
            cache.save(cache.reserve(folder, "music")) {
                it.write("incomplete".toByteArray())
                false
            }
            throw AssertionError("Expected compression failure")
        } catch (_: IOException) {
            assertEquals("previous", cache.file(folder, "music").readText())
            assertEquals(listOf("music.webp"), folder.list()!!.toList())
        }
    }

    @Test
    fun publicationFailureCleansTempFile() {
        val destination = cache.file(folder, "music")
        assertTrue(destination.mkdirs())
        File(destination, "sentinel").writeText("untouched")
        try {
            write("music", "new")
            throw AssertionError("Expected publication failure")
        } catch (_: IOException) {
            assertEquals("untouched", File(destination, "sentinel").readText())
            assertEquals(listOf("music.webp"), folder.list()!!.toList())
        }
    }
}
