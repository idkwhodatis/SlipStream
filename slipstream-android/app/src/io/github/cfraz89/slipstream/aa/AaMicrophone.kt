package io.github.cfraz89.slipstream.aa

import android.os.Handler
import android.os.SystemClock
import io.github.cfraz89.slipstream.Native
import io.github.cfraz89.slipstream.aa.proto.Common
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

internal class MicWindow(val id: Int, private val limit: Int) {
    init {
        require(limit in 1..4096)
    }
    private var pending = 0

    @Synchronized
    fun reserve(): Boolean {
        if (pending >= limit) return false
        pending++
        return true
    }

    @Synchronized
    fun ack(session: Int, count: Int) {
        if (session == id && count in 1..pending) pending -= count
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

internal fun micResponse(id: Int, success: Boolean): AapMessage {
    val status = if (success) Common.MessageStatus.STATUS_SUCCESS_VALUE else Common.MessageStatus.STATUS_INTERNAL_ERROR_VALUE
    return AapMessage(
        Channel.MIC, Media.MsgType.MEDIA_MESSAGE_MICROPHONE_RESPONSE_VALUE,
        Media.MicrophoneResponse.newBuilder().setSessionId(id).setStatus(status).build(),
    )
}

/** Each reader belongs to the projection that accepted the request. */
internal class AaMicrophone(
    private val timer: Handler,
    private val openInput: (Int) -> Long,
    private val readPcm: (Long, Int, ShortArray) -> Int = { h, id, pcm -> Native.readVehicleMic(h, id, pcm) },
    private val closeInput: (Long, Int) -> Unit = { h, id -> Native.closeVehicleMic(h, id) },
    private val startReader: (Runnable) -> Unit = { Thread(it, "slipstream-vehicle-mic").start() },
    private val send: (AapMessage) -> Boolean,
) {
    private companion object {
        val ids = AtomicInteger()
    }

    private val grant = VoiceGrant()
    private var lastId = 0
    private var ended = false
    @Volatile private var active: Capture? = null
    @Volatile private var settingsVersion = Any()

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
    fun cancel(reason: String, notify: Boolean = true) {
        grant.clear()
        val old = active ?: return
        finish(old, reason, notify)
    }

    fun settingsChanged() {
        // The UI must not wait on a socket write. A delayed cancellation belongs to this capture only.
        settingsVersion = Any()
        timer.post {
            synchronized(this) {
                val capture = active
                if (capture != null && capture.version !== settingsVersion) cancel("settings")
            }
        }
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
                grant.clear()
                active?.let { finish(it, "AA-stop", false) }
            }
            else -> return false
        }
        return true
    }

    @Synchronized
    private fun request(open: Boolean, limit: Int) {
        if (ended) return
        val old = active
        if (!open) {
            grant.clear()
            if (old != null) finish(old, "AA-close", false)
            send(micResponse(lastId, true))
            return
        }
        if (old != null) {
            if (old.ready) send(micResponse(old.window.id, true))
            return
        }
        lastId = 0
        if (limit !in 1..4096) {
            grant.clear()
            AaLog.w("Vehicle mic rejected invalid ACK window=$limit")
            send(micResponse(0, false))
            return
        }
        val id = ids.incrementAndGet()
        val version = settingsVersion
        val permitted = grant.consume(SystemClock.elapsedRealtime())
        val handle = try {
            if (permitted) openInput(id) else 0L
        } catch (e: SecurityException) {
            AaLog.e("Vehicle microphone access lost", e)
            0L
        }
        if (handle == 0L) {
            AaLog.w("Vehicle mic declined id=$id voiceGrant=$permitted")
            send(micResponse(0, false))
            return
        }
        val capture = Capture(handle, MicWindow(id, limit), version)
        active = capture
        AaLog.i("Vehicle mic pending id=$id ackWindow=$limit")
        if (!timer.postDelayed(capture.timeout, 20_000L)) {
            finish(capture, "timer-stopped", true)
            return
        }
        try {
            startReader(capture)
        } catch (e: RuntimeException) {
            AaLog.e("Vehicle mic reader failed", e)
            finish(capture, "reader-start-failed", true)
        }
    }

    @Synchronized
    private fun finish(capture: Capture, reason: String, notify: Boolean) {
        if (active !== capture) return
        active = null
        grant.clear()
        timer.removeCallbacks(capture.timeout)
        closeInput(capture.handle, capture.window.id)
        AaLog.i("Vehicle mic end id=${capture.window.id} reason=$reason sent=${capture.sent} skipped=${capture.skipped}")
        if (!ended && (notify || !capture.ready)) {
            send(micResponse(if (capture.ready) capture.window.id else 0, false))
        }
    }

    @Synchronized
    private fun forward(capture: Capture, frame: AapMessage): Boolean {
        if (active !== capture || capture.version !== settingsVersion) return false
        // AA source channels begin with MicrophoneResponse followed by timestamped DATA.
        if (!capture.ready) {
            if (!send(micResponse(capture.window.id, true))) return false
            lastId = capture.window.id
            capture.ready = true
        }
        return send(frame)
    }

    private inner class Capture(val handle: Long, val window: MicWindow, val version: Any) : Runnable {
        var ready = false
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
                while (active === this && version === settingsVersion) {
                    val n = readPcm(handle, window.id, samples)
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
