package io.github.cfraz89.slipstream

import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamSampleTest {
    private class Sink(private val fail: Boolean = false) : OutputStream() {
        var closes = 0
        var writes = 0
        override fun write(b: Int) {
            if (fail) throw IOException("full")
            writes++
        }
        override fun close() { closes++ }
    }

    @Test fun earlyDisconnectClosesPartialSampleAndLateCallbackCannotReopen() {
        val sink = Sink()
        val sample = StreamSample(60) { throw AssertionError(it) }
        sample.append({ sink }) { byteArrayOf(1) }
        sample.close()
        sample.close()
        sample.append({ error("late open") }) { error("late read") }
        assertFalse(sample.active)
        assertEquals(1, sink.closes)
        assertEquals(1, sink.writes)
    }

    @Test fun failedWriteClosesSampleAndDoesNotRestart() {
        val sink = Sink(fail = true)
        val errors = mutableListOf<IOException>()
        val sample = StreamSample(60) { errors += it }
        sample.append({ sink }) { byteArrayOf(1) }
        sample.append({ error("retry") }) { error("late read") }
        assertEquals(1, errors.size)
        assertEquals(1, sink.closes)
        assertFalse(sample.active)
    }

    @Test fun limitClosesExactlyOnce() {
        val sink = Sink()
        val sample = StreamSample(2) { throw AssertionError(it) }
        repeat(3) { sample.append({ sink }) { byteArrayOf(1) } }
        sample.close()
        assertEquals(2, sink.writes)
        assertEquals(1, sink.closes)
    }
    @Test fun retirementDoesNotWaitForDiagnosticWrite() {
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val sink = object : OutputStream() {
            override fun write(b: Int) {
                writing.countDown()
                release.await()
            }
            override fun close() { closed.countDown() }
        }
        val sample = StreamSample(60) { throw AssertionError(it) }
        val writer = thread(isDaemon = true) { sample.append({ sink }) { byteArrayOf(1) } }
        try {
            assertTrue(writing.await(1, TimeUnit.SECONDS))
            sample.retire()
            assertFalse(sample.active)
            assertFalse(closed.await(10, TimeUnit.MILLISECONDS))
        } finally {
            release.countDown()
            writer.join(1000)
        }
        assertTrue(closed.await(1, TimeUnit.SECONDS))
    }
}
