package io.github.cfraz89.slipstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AudioPauseDrainTest {
    private class Clock {
        var time = 0L
        var reads = 0
        var waits = 0

        fun read(): Int {
            reads++
            time += 10
            return 1920
        }

        fun idle() {
            waits++
            time += 5
        }
    }

    private class Command(
        private val clock: Clock,
        private val completesAt: Long = Long.MAX_VALUE,
        private val cancelAction: () -> Unit = {},
    ) : AudioPauseCommand {
        var cancels = 0
        override fun exitCode(): Int? = if (clock.time >= completesAt) 0 else null
        override fun cancel() {
            cancels++
            cancelAction()
        }
    }

    @Test
    fun commandAndFullPostCommandGraceAreDrained() {
        val clock = Clock()
        val command = Command(clock, completesAt = 400)
        val result = drainAfterAudioPause(command, { true }, { clock.time }, clock::read, clock::idle)
        assertEquals(AudioPauseDrainResult.COMPLETE, result)
        assertEquals(1400L, clock.time)
        assertEquals(140, clock.reads)
        assertEquals(0, clock.waits)
    }

    @Test
    fun stalledCommandIsBoundedAndEmptyRecorderDoesNotBusyLoop() {
        val clock = Clock()
        val command = Command(clock)
        val result = drainAfterAudioPause(command, { true }, { clock.time }, { 0 }, clock::idle)
        assertEquals(AudioPauseDrainResult.COMMAND_TIMEOUT, result)
        assertEquals(1000L, clock.time)
        assertEquals(200, clock.waits)
    }

    @Test
    fun lateSchedulingCannotExtendTheAbsoluteDeadline() {
        val clock = Clock()
        val command = Command(clock, completesAt = 500)
        val result = drainAfterAudioPause(command, { true }, { clock.time }, {
            clock.time += 2500L
            1920
        }, clock::idle)
        assertEquals(AudioPauseDrainResult.COMPLETE, result)
        assertEquals(2500L, clock.time)
    }

    @Test
    fun replacementStopsRecorderCancelsPauseThenRestoresRouteExactlyOnce() {
        val clock = Clock()
        val order = mutableListOf<String>()
        val lifetime = AudioCaptureLifetime()
        val command = Command(clock) { order += "cancel" }
        assertSame(command, lifetime.beginPause { command })
        val result = drainAfterAudioPause(command, { lifetime.running }, { clock.time }, {
            clock.read()
            if (clock.time == 50L) lifetime.stop(
                stopReading = { order += "record" }, cleanup = { order += "route" },
            )
            1920
        }, clock::idle)
        assertEquals(AudioPauseDrainResult.STOPPED, result)
        assertEquals(50L, clock.time)
        assertFalse(lifetime.running)
        assertEquals(listOf("record", "cancel", "route"), order)
        assertEquals(1, command.cancels)
        lifetime.stop({ error("old recorder already stopped") }, { error("old route already closed") })
        assertNull(lifetime.beginPause { error("old capture must not launch a new pause") })
        val replacement = AudioCaptureLifetime()
        assertTrue(replacement.running)
        assertSame(command, replacement.beginPause { command })
    }

    @Test
    fun stoppedCaptureCannotDispatchPauseAfterReplacement() {
        val old = AudioCaptureLifetime()
        old.stop({}, {})
        assertNull(old.beginPause { error("stale pipe failure dispatched media pause") })
        old.whileRunning { error("stale capture lifted volume") }
    }

    @Test(timeout = 3000)
    fun simultaneousPauseLaunchAndReleaseRetireBeforeHandoff() {
        val old = AudioCaptureLifetime()
        val launched = CountDownLatch(1)
        val finishLaunch = CountDownLatch(1)
        val releaseStarted = CountDownLatch(1)
        val releaseFinished = CountDownLatch(1)
        val order = mutableListOf<String>()
        val command = Command(Clock()) { order += "cancel" }
        val workers = Executors.newFixedThreadPool(2)
        try {
            val launch = workers.submit<AudioPauseCommand?> {
                old.beginPause {
                    launched.countDown()
                    check(finishLaunch.await(1, TimeUnit.SECONDS))
                    command
                }
            }
            assertTrue(launched.await(1, TimeUnit.SECONDS))
            val retire = workers.submit {
                releaseStarted.countDown()
                old.stop({ order += "record" }, { order += "route" })
                releaseFinished.countDown()
            }
            assertTrue(releaseStarted.await(1, TimeUnit.SECONDS))
            assertFalse(releaseFinished.await(10, TimeUnit.MILLISECONDS))
            finishLaunch.countDown()
            assertSame(command, launch.get(1, TimeUnit.SECONDS))
            retire.get(1, TimeUnit.SECONDS)
            assertEquals(listOf("record", "cancel", "route"), order)
            assertEquals(1, command.cancels)
            assertNull(old.beginPause { error("retired owner dispatched pause") })
        } finally {
            finishLaunch.countDown()
            workers.shutdownNow()
        }
    }

    @Test
    fun recorderStopFailureStillCancelsCommandAndCleansRoute() {
        val old = AudioCaptureLifetime()
        val order = mutableListOf<String>()
        val command = Command(Clock()) { order += "cancel" }
        old.beginPause { command }
        assertThrows(IllegalStateException::class.java) {
            old.stop({ error("record stop failed") }, { order += "route" })
        }
        assertEquals(listOf("cancel", "route"), order)
        assertFalse(old.running)
        old.stop({ error("stopped already") }, { error("closed already") })
    }

    @Test
    fun readErrorRetiresInsteadOfSpinning() {
        val clock = Clock()
        val result = drainAfterAudioPause(Command(clock), { true }, { clock.time }, { -3 }, clock::idle)
        assertEquals(AudioPauseDrainResult.READ_FAILED, result)
        assertEquals(0, clock.waits)
    }
}
