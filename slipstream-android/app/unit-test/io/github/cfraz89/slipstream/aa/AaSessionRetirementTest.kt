package io.github.cfraz89.slipstream.aa

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AaSessionRetirementTest {
    @Test
    fun explicitStopWaitsForReadEndToRetireProducer() {
        val retirement = AaSessionRetirement()
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val enteringStop = CountDownLatch(1)
        val ended = AtomicInteger()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val readEnd = pool.submit {
                retirement.retire {
                    inside.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                    ended.incrementAndGet()
                }
            }
            assertTrue(inside.await(1, TimeUnit.SECONDS))
            val stop = pool.submit {
                enteringStop.countDown()
                retirement.retire { error("Retirement cannot run twice") }
            }
            assertTrue(enteringStop.await(1, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { stop.get(100, TimeUnit.MILLISECONDS) }
            assertEquals(0, ended.get())
            release.countDown()
            readEnd.get(1, TimeUnit.SECONDS)
            stop.get(1, TimeUnit.SECONDS)
            assertEquals(1, ended.get())
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun unsuccessfulRetirementAttemptsEveryReleaseAndNeverReportsCompletion() {
        val retirement = AaSessionRetirement()
        val failed = IllegalStateException("codec stop")
        val secondary = IllegalArgumentException("mic close")
        val released = mutableListOf<String>()
        assertSame(failed, assertThrows(IllegalStateException::class.java) {
            retirement.retire {
                retireAaResources(
                    { released += "decoder"; throw failed },
                    { released += "mic"; throw secondary },
                    { released += "night" },
                )
                released += "ended"
            }
        })
        assertEquals(listOf("decoder", "mic", "night"), released)
        assertSame(secondary, failed.suppressed.single())
        assertSame(failed, assertThrows(IllegalStateException::class.java) {
            retirement.retire { error("Unconfirmed retirement must remain a failure") }
        })
    }
}
