package io.github.cfraz89.slipstream

import android.app.Application
import android.os.Handler
import android.os.Looper
import io.github.cfraz89.slipstream.aa.AapMessage
import io.github.cfraz89.slipstream.aa.Channel
import io.github.cfraz89.slipstream.aa.VideoDecoder
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ProjectionActionTest {
    @Test
    fun lostAaReferenceTimesOutWithoutMoreInputAndStopCancelsTheDeadline() {
        val looper = Looper.getMainLooper()
        var requests = 0
        var closed = 0
        val delta = byteArrayOf(0, 0, 0, 0, 0, 1, 0x41, 1)
        val message = AapMessage(Channel.VIDEO, 11, 0, 0, delta.size, delta)
        fun decoder() = VideoDecoder({ null }, 800, 480, Handler(looper)).apply {
            onNeedKeyframe = { requests++ }
            onFailure = { closed++ }
        }
        val old = decoder()
        assertTrue(old.process(message))
        old.stop()
        val active = decoder()
        repeat(5) { assertTrue(active.process(message)) }
        assertEquals(2, requests)
        shadowOf(looper).idleFor(3, TimeUnit.SECONDS)
        assertEquals(3, requests)
        assertEquals(0, closed)
        shadowOf(looper).idleFor(3, TimeUnit.SECONDS)
        assertEquals(1, closed)
        active.stop()
    }

    @Test
    fun notificationDeliversTheExactTargetAndNeverReusesAnOldCommand() {
        val app = RuntimeEnvironment.getApplication()
        val recovery = Recovery()
        fun reconnect(target: String, epoch: Long) = SlipstreamService.projectionAction(
            app, SlipstreamService.ACTION_RECONNECT, 6, target, epoch,
        )
        val old = reconnect("A", 1)
        val current = reconnect("B", 2)
        for (action in listOf(old, current)) {
            action.send()
            val intent = shadowOf(app).nextStartedService
            assertEquals(SlipstreamService::class.java.name, intent.component?.className)
            assertEquals(SlipstreamService.ACTION_RECONNECT, intent.action)
            val address = intent.getStringExtra(SlipstreamService.EXTRA_ADDRESS)
            val accepted = recovery.acceptsAction(address, intent.identifier, 2, "B")
            if (action === old) assertFalse(accepted) else assertTrue(accepted)
        }
    }
}
