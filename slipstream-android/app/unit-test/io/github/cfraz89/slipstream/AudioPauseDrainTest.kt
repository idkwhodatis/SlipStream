package io.github.cfraz89.slipstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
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
        private val dispatchAction: () -> Unit = {},
        private val cancelAction: () -> Unit = {},
    ) : PreparedAudioPauseCommand {
        var cancels = 0
        var dispatches = 0
        override fun dispatch() {
            dispatches++
            dispatchAction()
        }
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
        val attempt = checkNotNull(lifetime.beginPause(clock.time))
        attempt.prepare({ clock.time }, { true }, { command })
        assertEquals(1, command.dispatches)
        val result = drainAfterAudioPause(attempt, { lifetime.running }, { clock.time }, {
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
        assertNull(lifetime.beginPause(clock.time))
        val replacement = AudioCaptureLifetime()
        assertTrue(replacement.running)
        assertTrue(replacement.beginPause(clock.time) != null)
    }

    @Test
    fun stoppedCaptureCannotDispatchPauseAfterReplacement() {
        val old = AudioCaptureLifetime()
        old.stop({}, {})
        assertNull(old.beginPause(0))
        old.whileRunning { error("stale capture lifted volume") }
    }

    @Test(timeout = 3000)
    fun stalledCreationDoesNotBlockRetirementAndLateProcessNeverDispatches() {
        val old = AudioCaptureLifetime()
        val attempt = checkNotNull(old.beginPause(0))
        val launchEntered = CountDownLatch(1)
        val finishLaunch = CountDownLatch(1)
        val command = Command(Clock())
        val workers = Executors.newFixedThreadPool(2)
        try {
            val launch = workers.submit {
                attempt.prepare({ 0 }, { true }) {
                    launchEntered.countDown()
                    check(finishLaunch.await(2, TimeUnit.SECONDS))
                    command
                }
            }
            assertTrue(launchEntered.await(1, TimeUnit.SECONDS))
            val order = mutableListOf<String>()
            val retire = workers.submit {
                old.stop({ order += "record" }, { order += "route" })
            }
            retire.get(500, TimeUnit.MILLISECONDS)
            assertEquals(listOf("record", "route"), order)
            assertFalse(old.running)
            val replacement = AudioCaptureLifetime()
            assertTrue(replacement.beginPause(0) != null)
            finishLaunch.countDown()
            launch.get(1, TimeUnit.SECONDS)
            assertEquals(0, command.dispatches)
            assertEquals(1, command.cancels)
            assertNull(old.beginPause(0))
        } finally {
            finishLaunch.countDown()
            workers.shutdownNow()
        }
    }

    @Test(timeout = 3000)
    fun stalledPlaybackQueryCannotLaunchAfterRetirement() {
        val old = AudioCaptureLifetime()
        val attempt = checkNotNull(old.beginPause(0))
        val queryEntered = CountDownLatch(1)
        val finishQuery = CountDownLatch(1)
        val launches = AtomicInteger()
        val workers = Executors.newFixedThreadPool(2)
        try {
            val prepare = workers.submit {
                attempt.prepare({ 0 }, {
                    queryEntered.countDown()
                    check(finishQuery.await(2, TimeUnit.SECONDS))
                    true
                }) {
                    launches.incrementAndGet()
                    Command(Clock())
                }
            }
            assertTrue(queryEntered.await(1, TimeUnit.SECONDS))
            workers.submit { old.stop({}, {}) }.get(500, TimeUnit.MILLISECONDS)
            finishQuery.countDown()
            prepare.get(1, TimeUnit.SECONDS)
            assertEquals(0, launches.get())
        } finally {
            finishQuery.countDown()
            workers.shutdownNow()
        }
    }

    @Test(timeout = 3000)
    fun dispatchFailureAfterPermitIsOwnedThroughConcurrentRetirement() {
        val clock = Clock()
        val capture = AudioCaptureLifetime()
        val attempt = checkNotNull(capture.beginPause(clock.time))
        val permitSent = CountDownLatch(1)
        val failDispatch = CountDownLatch(1)
        val cancelEntered = CountDownLatch(1)
        val finishCancel = CountDownLatch(1)
        val routeRestored = CountDownLatch(1)
        val order = mutableListOf<String>()
        val command = Command(clock, dispatchAction = {
            permitSent.countDown()
            check(failDispatch.await(2, TimeUnit.SECONDS))
            error("permit sent, flush failed")
        }) {
            order += "cancel"
            cancelEntered.countDown()
            check(finishCancel.await(2, TimeUnit.SECONDS))
        }
        val workers = Executors.newFixedThreadPool(2)
        try {
            val prepare = workers.submit {
                assertThrows(IllegalStateException::class.java) {
                    attempt.prepare({ clock.time }, { true }, { command })
                }
                // Production error handler must not skip a possibly delivered permit.
                attempt.skip()
            }
            assertTrue(permitSent.await(1, TimeUnit.SECONDS))
            val retire = workers.submit {
                capture.stop({ order += "record" }, {
                    order += "route"
                    routeRestored.countDown()
                })
            }
            failDispatch.countDown()
            prepare.get(1, TimeUnit.SECONDS)
            assertTrue(cancelEntered.await(1, TimeUnit.SECONDS))
            assertEquals(listOf("record", "cancel"), order)
            assertEquals(1L, routeRestored.count)
            finishCancel.countDown()
            retire.get(1, TimeUnit.SECONDS)
            assertEquals(listOf("record", "cancel", "route"), order)
            assertFalse(attempt.skipped)
            assertEquals(1, command.cancels)
        } finally {
            failDispatch.countDown()
            finishCancel.countDown()
            workers.shutdownNow()
        }
    }

    @Test(timeout = 3000)
    fun captureRemainsLiveUntilPauseGateRetires() {
        val capture = AudioCaptureLifetime()
        val attempt = checkNotNull(capture.beginPause(0))
        val stopEntered = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val stop = synchronized(attempt) {
            val worker = thread(isDaemon = true) {
                stopEntered.countDown()
                capture.stop({}, {})
                stopped.countDown()
            }
            assertTrue(stopEntered.await(1, TimeUnit.SECONDS))
            // Stop can only be blocked by the attempt gate held by this test.
            val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
            while (worker.state != Thread.State.BLOCKED && System.nanoTime() < limit) {
                Thread.yield()
            }
            assertEquals(Thread.State.BLOCKED, worker.state)
            assertTrue(capture.running)
            worker
        }
        assertTrue(stopped.await(1, TimeUnit.SECONDS))
        stop.join()
        assertFalse(capture.running)
        attempt.prepare({ 0 }, { error("retired query") }, { error("retired launch") })
    }

    @Test
    fun preparationTimeCountsAgainstAbsoluteDeadlineAndPcmIsDrained() {
        val clock = Clock()
        val capture = AudioCaptureLifetime()
        val attempt = checkNotNull(capture.beginPause(clock.time))
        // Pretend the PCM pump was scheduled late while preparation is outstanding.
        clock.time = 300
        val result = drainAfterAudioPause(
            attempt, { capture.running }, { clock.time }, clock::read, clock::idle, attempt.startedAt,
        )
        assertEquals(AudioPauseDrainResult.COMMAND_TIMEOUT, result)
        assertEquals(1000L, clock.time)
        assertEquals(70, clock.reads)
        attempt.prepare({ clock.time }, { error("late query") }, { error("late launch") })
        capture.stop({}, {})
    }

    @Test
    fun processReturnedAtDeadlineIsCancelledWithoutSendingPermit() {
        val clock = Clock()
        val attempt = AudioPauseAttempt(0)
        val command = Command(clock)
        attempt.prepare({ clock.time }, { true }) {
            clock.time = 1000
            command
        }
        assertEquals(0, command.dispatches)
        assertEquals(1, command.cancels)
        attempt.cancel()
        assertEquals(1, command.cancels)
    }

    @Test
    fun noPlaybackSkipsPauseAndGrace() {
        val clock = Clock()
        val attempt = AudioPauseAttempt(0)
        attempt.prepare({ clock.time }, { false }, { error("not playing") })
        assertEquals(AudioPauseDrainResult.SKIPPED,
            drainAfterAudioPause(attempt, { true }, { clock.time }, clock::read, clock::idle))
        assertEquals(0, clock.reads)
    }

    @Test(timeout = 3000)
    fun busyWorkerDoesNotQueueAnotherPause() {
        val worker = AudioPauseWorker()
        val entered = CountDownLatch(1)
        val done = CountDownLatch(1)
        try {
            assertTrue(worker.start {
                entered.countDown()
                check(done.await(2, TimeUnit.SECONDS))
            })
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertFalse(worker.start { error("a stale pause was queued") })
        } finally {
            done.countDown()
        }
    }

    @Test
    fun recorderStopFailureStillCancelsCommandAndCleansRoute() {
        val old = AudioCaptureLifetime()
        val order = mutableListOf<String>()
        val clock = Clock()
        val command = Command(clock) { order += "cancel" }
        checkNotNull(old.beginPause(clock.time)).prepare({ clock.time }, { true }, { command })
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
