package io.github.cfraz89.slipstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class LogRetentionTest {
    @get:Rule val folder = TemporaryFolder()
    private fun base() = File(folder.root, "system.log")

    private class Writer(var canRetire: Boolean = true) : Process() {
        private var alive = true
        override fun isAlive() = alive
        override fun destroy() {
            if (canRetire) alive = false
        }
        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
        override fun waitFor(timeout: Long, unit: TimeUnit) = !alive
        override fun waitFor() = exitValue()
        override fun exitValue(): Int {
            check(!alive)
            return 0
        }
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
    }

    @Test fun retainsLegacyPartNumbersAndUsesTheSameBudget() {
        val base = base()
        assertEquals(listOf("system.log", "system.log.1", "system.log.2", "system.log.3"),
            LogRetention.systemParts(base).take(4).map { it.name })
        assertEquals(listOf("system.log.critical", "system.log.critical.1", "system.log.critical.2", "system.log.critical.3"),
            LogRetention.systemParts(base).drop(4).map { it.name })
        assertEquals("slipstream-system.log", LogRetention.zipNames[0])
        assertEquals("slipstream-system-critical.log", LogRetention.zipNames[4])
        assertEquals(8, LogRetention.zipNames.toSet().size)
        for (legacyKb in listOf(1, 2, 3, 5, 1280, 3200, 6400, 12800)) {
            val rings = LogRetention.rings(base, legacyKb)
            assertEquals(4 * legacyKb, rings.sumOf { it.fileKb * it.files.size })
            for (ring in rings) {
                assertTrue(ring.fileKb > 0)
                val command = ring.command()
                assertEquals("main,system,crash", command[command.indexOf("-b") + 1])
                assertEquals(ring.base.path, command[command.indexOf("-f") + 1])
                assertEquals(ring.fileKb.toString(), command[command.indexOf("-r") + 1])
                assertEquals("3", command[command.indexOf("-n") + 1])
            }
        }
        assertTrue(LogRetention.rings(base, 0).isEmpty())
    }

    @Test fun filtersDoNotLetGenericWarnFloodRotateCriticalHistory() {
        val rings = LogRetention.rings(base(), 6400)
        assertEquals(listOf("*:W"), rings[0].filters)
        val filters = rings[1].filters
        assertEquals("*:S", filters.first())
        assertTrue(filters.containsAll(listOf("slipstream:I", "MediaCodec:I", "WifiNative:I",
            "ConnectivityService:I", "AndroidRuntime:W", "GH.MediaBCConnection:I", "CAR.PROJECTION.PRES:I")))
        assertFalse(filters.any { it.startsWith("*:") && it != "*:S" })
        assertFalse(filters.any { it.startsWith("GH.MsgNotifParser:") || it.startsWith("SurfaceFlinger:") })
    }

    @Test fun resizeRetainsCompleteTailAndOpenReportStillReadsOriginal() {
        val file = base()
        val original = "a".repeat(2048) + "\n" + "older line\nrecent line\n" + "partial trailing line"
        file.writeText(original)
        file.inputStream().use { report ->
            LogRetention.trim(listOf(file), 1)
            assertEquals("older line\nrecent line\n", file.readText())
            assertEquals(original, report.bufferedReader().readText())
        }
        assertTrue(file.length() <= 1024)
        // Do not rewrite files already within their allowance.
        val small = File(folder.root, "small.log").apply { writeText("history\n") }
        LogRetention.trim(listOf(small), 1)
        assertEquals("history\n", small.readText())
    }

    @Test fun resizeKeepsBoundaryLineAndDropsAnUnterminatedOversizeRecord() {
        val file = base()
        val line = "b".repeat(1023) + "\n"
        file.writeText("older\n" + line)
        LogRetention.trim(listOf(file), 1)
        assertEquals(line, file.readText())
        file.writeText("a".repeat(2048))
        LogRetention.trim(listOf(file), 1)
        assertEquals("", file.readText())
    }

    @Test fun configureBothRingsOnceResizeAndClearWithoutOverlappingWriters() {
        val base = base()
        val started = mutableListOf<Writer>()
        var orphanChecks = 0
        val capture = SystemLogCapture(base, launch = {
            Writer().also { started += it }
        }, retireOrphans = { orphanChecks++; true }, warning = { _, _ -> })
        capture.files.forEach { it.writeText("old\n" + "x".repeat(2048) + "\nnew\n") }
        capture.configure(true, 4)
        assertEquals(2, started.size)
        assertTrue(started.all { it.isAlive })
        assertTrue(capture.files.sumOf { it.length() } <= 4L * 4 * 1024)
        assertTrue(capture.files.all { it.readText().endsWith("new\n") })
        capture.configure(true, 4)
        assertEquals(2, started.size)
        assertEquals(1, orphanChecks)
        capture.configure(true, 2)
        assertEquals(4, started.size)
        assertTrue(started.take(2).none { it.isAlive })
        capture.clear()
        assertEquals(6, started.size)
        assertTrue(started.take(4).none { it.isAlive })
        assertTrue(capture.files.none { it.exists() })
        capture.configure(false, 0)
        assertTrue(started.none { it.isAlive })
        capture.files.forEach { it.writeText("kept") }
        capture.configure(false, 0)
        assertTrue(capture.files.all { it.exists() })
        capture.clear()
        assertTrue(capture.files.none { it.exists() })
        assertEquals(6, started.size)
    }

    @Test fun tinyLegacyBudgetRetiresPreviouslyAllocatedCriticalFiles() {
        val capture = SystemLogCapture(base(), { Writer() }, { true }, { _, _ -> })
        capture.files.forEach { it.writeText("history\n") }
        capture.configure(true, 1)
        assertTrue(capture.files.take(4).all { it.exists() })
        assertTrue(capture.files.drop(4).none { it.exists() })
        capture.shutdown()
    }

    @Test fun failedSecondLaunchRetiresTheFirstAndCanRetry() {
        val started = mutableListOf<Writer>()
        val messages = mutableListOf<String>()
        var calls = 0
        val capture = SystemLogCapture(base(), launch = {
            if (++calls == 2) throw IOException("injected launch error")
            Writer().also { started += it }
        }, retireOrphans = { true }, warning = { message, _ -> messages += message })
        capture.configure(true, 4)
        assertEquals(1, started.size)
        assertFalse(started.single().isAlive)
        assertTrue(messages.contains("No system log"))
        capture.configure(true, 4)
        assertEquals(3, started.size)
        assertTrue(started.drop(1).all { it.isAlive })
        capture.shutdown()
        assertTrue(started.none { it.isAlive })
    }

    @Test fun stuckWriterOrOrphanPreventsDuplicateStartAndShutdownDoesNotKillReplacement() {
        val started = mutableListOf<Writer>()
        var orphanRetired = false
        var orphanChecks = 0
        val capture = SystemLogCapture(base(), launch = {
            Writer(false).also { started += it }
        }, retireOrphans = { orphanChecks++; orphanRetired }, warning = { _, _ -> })
        capture.configure(true, 4)
        assertTrue(started.isEmpty())
        orphanRetired = true
        capture.configure(true, 4)
        assertEquals(2, started.size)
        capture.configure(true, 2)
        assertEquals(2, started.size)
        started.forEach { it.canRetire = true }
        capture.configure(true, 2)
        assertEquals(4, started.size)
        assertTrue(started.take(2).none { it.isAlive })
        val checksBeforeShutdown = orphanChecks
        started.forEach { it.canRetire = true }
        capture.shutdown()
        assertEquals(checksBeforeShutdown, orphanChecks)
        assertTrue(started.none { it.isAlive })
    }
    @Test fun staleServiceCannotRetireOrClearAnotherOwnersLiveRing() {
        val base = base()
        val startedOld = mutableListOf<Writer>()
        val startedNew = mutableListOf<Writer>()
        var oldOrphans = 0
        var newOrphans = 0
        val old = SystemLogCapture(base, { Writer().also(startedOld::add) },
            { oldOrphans++; true }, { _, _ -> })
        val next = SystemLogCapture(base, { Writer().also(startedNew::add) },
            { newOrphans++; true }, { _, _ -> })

        old.configure(true, 4)
        base.writeText("old writer still owns\n")
        next.configure(true, 4)
        next.clear()
        assertEquals(0, newOrphans)
        assertTrue(startedNew.isEmpty())
        assertEquals("old writer still owns\n", base.readText())

        old.configure(false, 0)
        assertTrue(startedOld.none { it.isAlive })
        next.configure(true, 4)
        assertEquals(2, startedNew.size)
        base.writeText("new owner history\n")
        val previous = oldOrphans
        old.configure(false, 0)
        old.clear()
        old.configure(true, 4)
        old.shutdown()
        assertEquals(previous, oldOrphans)
        assertEquals("new owner history\n", base.readText())
        assertTrue(startedNew.all { it.isAlive })
        // Delayed method calls to a terminated service must never restart it.
        next.shutdown()
        old.configure(true, 4)
        assertEquals(2, startedOld.size)
    }

    @Test fun stoppedCaptureReclaimsOnlyItsAbandonedTrimFiles() {
        val base = base()
        val capture = SystemLogCapture(base, { Writer() }, { true }, { _, _ -> })
        val rawTemp = File(folder.root, ".system.log-trim-crash.tmp").apply { writeText("raw") }
        val criticalTemp = File(folder.root, ".system.log.critical.3-trim-crash.tmp").apply { writeText("critical") }
        val other = File(folder.root, ".different.log-trim-crash.tmp").apply { writeText("another capture") }
        capture.configure(true, 4)
        assertFalse(rawTemp.exists())
        assertFalse(criticalTemp.exists())
        assertTrue(other.exists())
        rawTemp.writeText("abandoned after previous clear")
        capture.clear()
        assertFalse(rawTemp.exists())
        assertTrue(other.exists())
        capture.shutdown()
    }

    @Test fun appResizeAndClearRequireOldWriterToRetire() {
        val started = mutableListOf<Writer>()
        val commands = mutableListOf<List<String>>()
        val capture = AppLogCapture(base(), 10, launch = { command ->
            commands += command
            Writer(false).also(started::add)
        }, warning = { _, _ -> })
        capture.configure(4)
        capture.files.forEach { it.writeText("x".repeat(2048) + "\nnew history\n") }
        capture.configure(1)
        assertEquals(1, started.size)
        assertTrue(started.single().isAlive)
        assertTrue(capture.files.all { it.length() > 1024L })
        assertFalse(capture.clear())
        assertTrue(capture.files.all { it.exists() })
        started.single().canRetire = true
        capture.configure(1)
        assertEquals(2, started.size)
        assertFalse(started.first().isAlive)
        assertTrue(capture.files.all { it.readText() == "new history\n" })
        assertEquals("9", commands.last()[commands.last().indexOf("-n") + 1])
        capture.configure(1)
        assertEquals(2, started.size)
        started.last().canRetire = true
        assertTrue(capture.clear())
        assertTrue(capture.files.none { it.exists() })
    }

    @Test fun reportOpensBeforeRotationAndSkipsAlreadyMissingEntries() {
        val old = File(folder.root, "app.log.1").apply { writeText("old rotation") }
        val current = File(folder.root, "app.log").apply { writeText("current rotation") }
        val absent = File(folder.root, "app.log.2")
        var snapshot: List<Pair<String, java.io.InputStream>> = emptyList()
        withReportInputs(listOf(absent, old, current)) { inputs ->
            snapshot = inputs
            // Simulate logcat moving the existing file after the report opens it.
            assertTrue(old.delete())
            assertTrue(current.renameTo(old))
            current.writeText("new current")
            assertEquals(listOf("app.log.1", "app.log"), inputs.map { it.first })
            assertEquals(listOf("old rotation", "current rotation"),
                inputs.map { (_, input) -> input.bufferedReader().readText() })
        }
        for ((_, input) in snapshot) {
            assertTrue(runCatching { input.read() }.exceptionOrNull() is IOException)
        }
    }

}
