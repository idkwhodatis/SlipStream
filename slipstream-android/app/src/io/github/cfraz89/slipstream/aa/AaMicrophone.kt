package io.github.cfraz89.slipstream.aa

import android.os.Handler
import android.os.SystemClock
import io.github.cfraz89.slipstream.Native
import io.github.cfraz89.slipstream.Session
import io.github.cfraz89.slipstream.aa.proto.Media
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

/** A grant covers one open request shortly after a voice key or AA voice-session start. */
internal class VoiceGrant {
    private var pressed: Long? = null

    fun press(now: Long) {
        pressed = now
    }

    fun consume(now: Long): Boolean {
        val start = pressed ?: return false
        pressed = null
        return now - start in 0L..8_000L
    }

    fun clear() {
        pressed = null
    }
}

internal class MicWindow(val id: Int, requested: Int) {
    private val limit = requested.coerceIn(1, 32)
    private var pending = 0

    @Synchronized
    fun reserve(): Boolean {
        if (pending >= limit) return false
        pending++
        return true
    }

    @Synchronized
    fun ack(session: Int, count: Int) {
        if (session == id) pending -= count.coerceIn(0, pending)
    }
}

internal fun micFrame(pcm: ByteArray, length: Int, timestampUs: Long): AapMessage {
    require(length in 1..pcm.size && length <= 4096)
    val bytes = ByteArray(14 + length)
    val type = Media.MsgType.MEDIA_MESSAGE_DATA_VALUE
    ByteBuffer.wrap(bytes).put(Channel.MIC.toByte()).put(0x0b.toByte())
        .putShort((length + 10).toShort()).putShort(type.toShort()).putLong(timestampUs).put(pcm, 0, length)
    return AapMessage(Channel.MIC, 0x0b, type, 6, bytes.size, bytes)
}

/** Each reader is bound to both the AA link and the native CarPlay session that accepted it. */
internal class AaMicrophone(private val timer: Handler, private val send: (AapMessage) -> Boolean) {
    private companion object {
        val ids = AtomicInteger()
    }

    private val grant = VoiceGrant()
    private var lastId = 0
    private var ended = false
    @Volatile private var active: Capture? = null

    @Synchronized
    fun detach() {
        ended = true
        cancel("AA-disconnect")
    }

    @Synchronized
    fun voiceKey() {
        if (!ended && active == null) grant.press(SystemClock.elapsedRealtime())
    }

    @Synchronized
    fun cancel(reason: String) {
        grant.clear()
        val old = active ?: return
        finish(old, reason, !ended)
    }

    fun handle(message: AapMessage): Boolean {
        when (message.type) {
            Media.MsgType.MEDIA_MESSAGE_MICROPHONE_REQUEST_VALUE -> {
                val mic = message.parse(Media.MicrophoneRequest.newBuilder()).build()
                request(mic.open, if (mic.hasMaxUnacked()) mic.maxUnacked else 8)
            }
            Media.MsgType.MEDIA_MESSAGE_ACK_VALUE -> {
                val ack = message.parse(Media.Ack.newBuilder()).build()
                active?.window?.ack(ack.sessionId, if (ack.hasAck()) ack.ack else 1)
            }
            Media.MsgType.MEDIA_MESSAGE_STOP_VALUE -> synchronized(this) {
                active?.let { finish(it, "AA-stop", false) }
            }
            else -> return false
        }
        return true
    }

    private fun reply(id: Int, status: Int) = send(
        AapMessage(
            Channel.MIC, Media.MsgType.MEDIA_MESSAGE_MICROPHONE_RESPONSE_VALUE,
            Media.MicrophoneResponse.newBuilder().setSessionId(id).setStatus(status).build(),
        ),
    )

    @Synchronized
    private fun request(open: Boolean, limit: Int) {
        if (ended) return
        val old = active
        if (!open) {
            if (old != null) finish(old, "AA-close", false)
            reply(lastId, 0)
            return
        }
        if (old != null) {
            reply(old.window.id, 0)
            return
        }
        val id = ids.incrementAndGet()
        lastId = id
        val permitted = grant.consume(SystemClock.elapsedRealtime())
        val handle = if (permitted) Session.current?.openVehicleMic(id) ?: 0L else 0L
        if (handle == 0L) {
            AaLog.w("Vehicle mic declined id=$id voiceGrant=$permitted")
            reply(id, -1)
            return
        }
        val capture = Capture(handle, MicWindow(id, limit))
        active = capture
        val start = AapMessage(
            Channel.MIC, Media.MsgType.MEDIA_MESSAGE_START_VALUE,
            Media.Start.newBuilder().setSessionId(id).setConfigurationIndex(0).build(),
        )
        if (!reply(id, 0) || !send(start)) {
            finish(capture, "start-failed", false)
            return
        }
        AaLog.i("Vehicle mic accepted id=$id ackWindow=$limit")
        timer.postDelayed(capture.timeout, 20_000L)
        Thread(capture, "slipstream-vehicle-mic").start()
    }

    @Synchronized
    private fun finish(capture: Capture, reason: String, notify: Boolean) {
        if (active !== capture) return
        active = null
        grant.clear()
        timer.removeCallbacks(capture.timeout)
        Native.closeVehicleMic(capture.handle, capture.window.id)
        AaLog.i("Vehicle mic end id=${capture.window.id} reason=$reason sent=${capture.sent} skipped=${capture.skipped}")
        if (notify) send(AapMessage(Channel.MIC, Media.MsgType.MEDIA_MESSAGE_STOP_VALUE, Media.Stop.getDefaultInstance()))
    }

    @Synchronized
    private fun forward(capture: Capture, frame: AapMessage): Boolean =
        active === capture && send(frame)

    private inner class Capture(val handle: Long, val window: MicWindow) : Runnable {
        val timeout = Runnable { finish(this, "timeout", true) }
        @Volatile var sent = 0
        @Volatile var skipped = 0

        override fun run() {
            val samples = ShortArray(320)
            val pcm = ByteBuffer.allocate(640).order(ByteOrder.LITTLE_ENDIAN)
            val since = SystemClock.elapsedRealtime()
            var reason = "input-ended"
            var progress = since
            try {
                while (active === this) {
                    val n = Native.readVehicleMic(handle, window.id, samples)
                    if (active !== this || n < 0) break
                    val now = SystemClock.elapsedRealtime()
                    if (now - progress >= (if (sent == 0) 5000L else 2000L)) {
                        reason = if (n == 0) "no-PCM" else "ACK-stall"
                        break
                    }
                    if (n == 0) continue
                    if (!window.reserve()) {
                        skipped++
                        continue
                    }
                    pcm.asShortBuffer().put(samples, 0, n)
                    if (!forward(this, micFrame(pcm.array(), n * 2, SystemClock.elapsedRealtimeNanos() / 1000))) {
                        reason = "AA-send-failed"
                        break
                    }
                    if (sent++ == 0) AaLog.i("First vehicle PCM id=${window.id} afterMs=${now - since}")
                    progress = now
                }
            } finally {
                finish(this, reason, true)
            }
        }
    }
}
