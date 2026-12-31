package io.github.cfraz89.slipstream.aa

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.cfraz89.slipstream.aa.proto.Media
import java.nio.ByteBuffer

/** A grant covers one open request shortly after the mapped voice key. */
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

/** Scoped to one Android Auto link. No samples are retained or logged. */
internal class AaMicrophone(private val send: (AapMessage) -> Boolean) {
    private val grant = VoiceGrant()
    private var nextId = 0
    @Volatile private var active: Capture? = null
    private var service: AssistantMicService? = null
    private var ended = false

    @Synchronized
    fun enable(owner: AssistantMicService): Boolean {
        if (ended) return false
        service = owner
        return true
    }

    @Synchronized
    fun disable(owner: AssistantMicService) {
        if (service !== owner) return
        service = null
        grant.clear()
        close()
    }

    @Synchronized
    fun detach() {
        ended = true
        service?.stopSelf()
        service = null
        grant.clear()
        close()
    }

    @Synchronized
    fun voiceKey() {
        if (service != null) grant.press(SystemClock.elapsedRealtime())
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
            Media.MsgType.MEDIA_MESSAGE_STOP_VALUE -> close()
            else -> return false
        }
        return true
    }

    @Synchronized
    private fun close() {
        val old = active ?: return
        active = null
        old.stop()
    }

    private fun reply(id: Int, status: Int) = send(
        AapMessage(
            Channel.MIC, Media.MsgType.MEDIA_MESSAGE_MICROPHONE_RESPONSE_VALUE,
            Media.MicrophoneResponse.newBuilder().setSessionId(id).setStatus(status).build(),
        ),
    )

    private fun request(open: Boolean, limit: Int) {
        AaLog.i("AA microphone requested open=$open")
        if (!open) {
            close()
            reply(nextId, 0)
            return
        }
        val capture = synchronized(this) {
            if (service == null || !grant.consume(SystemClock.elapsedRealtime())) null else {
                close()
                runCatching { Capture(MicWindow(++nextId, limit)) }
                    .onFailure { AaLog.e("Phone microphone unavailable", it) }
                    .getOrNull()?.also { active = it }
            }
        }
        if (capture == null) {
            AaLog.w("No active microphone grant or input")
            reply(nextId, -1)
            return
        }
        val start = AapMessage(
            Channel.MIC, Media.MsgType.MEDIA_MESSAGE_START_VALUE,
            Media.Start.newBuilder().setSessionId(capture.window.id).setConfigurationIndex(0).build(),
        )
        if (active !== capture || !reply(capture.window.id, 0) || !send(start)) {
            close()
            return
        }
        capture.launch()
    }

    @SuppressLint("MissingPermission")
    private inner class Capture(val window: MicWindow) {
        private val timer = Handler(Looper.getMainLooper())
        private val timeout = Runnable { finish() }
        private val recorder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(16000).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build(),
            )
            .setBufferSizeInBytes(6400).build()

        init {
            try {
                recorder.startRecording()
                check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                timer.postDelayed(timeout, 20_000L)
            } catch (e: Exception) {
                recorder.release()
                throw e
            }
        }

        fun stop() {
            timer.removeCallbacks(timeout)
            runCatching { recorder.stop() }
            recorder.release()
            AaLog.i("Phone microphone closed")
        }

        private fun finish() = synchronized(this@AaMicrophone) {
            if (active === this) close()
        }

        fun launch() {
            Thread({
                val pcm = ByteArray(640)
                try {
                    AaLog.i("Phone microphone opened for voice input")
                    while (active === this) {
                        val n = recorder.read(pcm, 0, pcm.size)
                        if (n <= 0 || active !== this) break
                        if (window.reserve() && !send(micFrame(pcm, n, SystemClock.elapsedRealtimeNanos() / 1000))) break
                    }
                } catch (e: Exception) {
                    if (active === this) AaLog.e("Phone microphone failed", e)
                } finally {
                    finish()
                }
            }, "slipstream-aa-mic").start()
        }
    }
}
