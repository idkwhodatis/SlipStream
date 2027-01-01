// Adapted from OpenCfMoto and headunit-revived (AGPL-3.0): decoder/VideoDecoder.kt, aap/AapVideo.kt.
package io.github.cfraz89.slipstream.aa

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.SystemClock
import android.view.Surface
import java.nio.ByteBuffer

/** Reassembles Android Auto's H.264 fragments and decodes onto [surface], asked for at the first frame. */
class VideoDecoder(
    private val surface: () -> Surface?,
    private val width: Int,
    private val height: Int,
    private val handler: android.os.Handler,
) {
    private companion object {
        const val TIMEOUT_US = 10_000L
        /** Fragment flags, including the encrypted bit. */
        const val ONLY = 11
        const val FIRST = 9
        const val MIDDLE = 8
        const val LAST = 10
        const val STALL_MS = 3_000L
    }

    private val assembly = ByteBuffer.allocate(AapMessage.BUFFER_LENGTH * 16)
    private var corrupt = false
    @Volatile private var codec: MediaCodec? = null
    private var output: Thread? = null
    @Volatile private var running = false
    @Volatile private var lastInputMs = 0L
    @Volatile private var lastRenderedMs = 0L
    @Volatile private var rendered = 0L
    private var startNs = 0L
    private var restarts = 0
    private var deadline: Runnable? = null
    private var firstRenderedMs = 0L
    var onFailure: (() -> Unit)? = null
    val stable get() = rendered >= 30 && lastRenderedMs - firstRenderedMs >= 30_000L

    internal fun progress(): String {
        val now = SystemClock.elapsedRealtime()
        fun age(at: Long) = if (at == 0L) "none" else (now - at).coerceAtLeast(0L).toString()
        return "AA decoded=$rendered inputAgeMs=${age(lastInputMs)} outputAgeMs=${age(lastRenderedMs)}"
    }

    /** After a lost fragment or a stall. */
    var onNeedKeyframe: (() -> Unit)? = null

    /** False if not video data. */
    fun process(message: AapMessage): Boolean {
        val buf = message.data
        val len = message.size
        when (message.flags.toInt()) {
            ONLY -> {
                corrupt = false
                assembly.clear()
                val start = payloadStart(buf, len) ?: return false
                decode(buf, start, len - start)
            }
            FIRST -> {
                corrupt = false
                assembly.clear()
                val start = payloadStart(buf, len) ?: return false
                assembly.put(buf, start, len - start)
            }
            MIDDLE, LAST -> {
                if (corrupt) return true
                if (assembly.remaining() < len) {
                    AaLog.w("Video fragment overflow; waiting for a keyframe")
                    corrupt = true
                    assembly.clear()
                    onNeedKeyframe?.invoke()
                    return true
                }
                assembly.put(buf, 0, len)
                if (message.flags.toInt() == LAST) {
                    decode(assembly.array(), 0, assembly.position())
                    assembly.clear()
                }
            }
            else -> return false
        }
        return true
    }

    /** Skips type and timestamp (10 bytes) for data, type only (2) for config. */
    private fun payloadStart(buf: ByteArray, len: Int): Int? {
        for (start in intArrayOf(10, 2)) {
            if (len > start + 4 && buf[start].toInt() == 0 && buf[start + 1].toInt() == 0 &&
                (buf[start + 2].toInt() == 1 || (buf[start + 2].toInt() == 0 && buf[start + 3].toInt() == 1))
            ) {
                return start
            }
        }
        return null
    }

    @Synchronized
    private fun decode(buf: ByteArray, offset: Int, size: Int) {
        val types = nalTypes(buf, offset, size)
        if (codec == null && types.none { it == 5 || it == 7 }) {
            if (1 in types && deadline == null) failed()
            return
        }
        // A full input queue can itself be the symptom of a wedged decoder.
        if (types.any { it == 1 || it == 5 }) lastInputMs = SystemClock.elapsedRealtime()
        val c = codec ?: start() ?: run {
            failed()
            return
        }
        try {
            val index = c.dequeueInputBuffer(TIMEOUT_US * 30)
            if (index < 0) {
                AaLog.w("Decoder input full; frame dropped")
                return
            }
            val input = c.getInputBuffer(index) ?: return
            input.clear()
            val n = minOf(size, input.capacity())
            input.put(buf, offset, n)
            val config = isConfig(buf, offset, size)
            c.queueInputBuffer(
                index, 0, n, (System.nanoTime() - startNs) / 1000,
                if (config) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0,
            )
        } catch (e: IllegalStateException) {
            AaLog.e("Decoder input failed", e)
            restart(c)
        }
    }

    /** NAL unit types in Annex B data. */
    private fun nalTypes(buf: ByteArray, offset: Int, size: Int): List<Int> {
        val types = mutableListOf<Int>()
        val end = offset + size
        var i = offset
        while (i + 3 < end) {
            if (buf[i].toInt() == 0 && buf[i + 1].toInt() == 0 && buf[i + 2].toInt() == 1) {
                types += buf[i + 3].toInt() and 0x1F
                i += 3
            } else {
                i++
            }
        }
        return types
    }

    /** Starts with SPS or PPS. */
    private fun isConfig(buf: ByteArray, offset: Int, size: Int): Boolean {
        val nal = if (size > 4 && buf[offset + 2].toInt() == 1) offset + 3 else offset + 4
        if (nal >= offset + size) return false
        val type = buf[nal].toInt() and 0x1F
        return type == 7 || type == 8
    }

    private fun start(): MediaCodec? {
        val surface = surface()?.takeIf { it.isValid } ?: return null
        val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } }
            .sortedBy { if (it.isHardwareAccelerated) 0 else 1 }
            .firstOrNull()?.name
        return try {
            val c = if (name != null) {
                MediaCodec.createByCodecName(name)
            } else {
                MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            }
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
            // The stream doesn't bound reordering, so decoders buffer a dozen frames without this.
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            c.configure(format, surface, null, 0)
            c.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT)
            c.start()
            AaLog.i("Decoder configured for ${width}x$height with ${c.name}")
            codec = c
            startNs = System.nanoTime()
            running = true
            output = Thread({ drain(c) }, "slipstream-aa-decoder").apply { start() }
            c
        } catch (e: Exception) {
            AaLog.e("Could not start the decoder", e)
            null
        }
    }

    /** Restarts a decoder that takes input but outputs nothing. */
    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var lastOutputMs = SystemClock.elapsedRealtime()
        while (running && codec === c) {
            try {
                val index = c.dequeueOutputBuffer(info, TIMEOUT_US)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val format = c.outputFormat
                    val w = format.getInteger(MediaFormat.KEY_WIDTH, 0)
                    val h = format.getInteger(MediaFormat.KEY_HEIGHT, 0)
                    val left = format.getInteger("crop-left", 0)
                    val top = format.getInteger("crop-top", 0)
                    val right = format.getInteger("crop-right", w - 1)
                    val bottom = format.getInteger("crop-bottom", h - 1)
                    AaLog.i("Decoder output ${w}x$h, crop ($left,$top)–($right,$bottom), requested ${width}x$height")
                } else if (index >= 0) {
                    // On the relay's clock, or the encoder drops it as older than the redraws.
                    c.releaseOutputBuffer(index, System.nanoTime())
                    lastOutputMs = SystemClock.elapsedRealtime()
                    if (codec !== c) return
                    if (rendered == 0L) firstRenderedMs = lastOutputMs
                    lastRenderedMs = lastOutputMs
                    rendered++
                }
            } catch (e: IllegalStateException) {
                if (running && codec === c) {
                    AaLog.w("Decoder output failed: ${e.message}")
                    Thread { restart(c) }.start()
                }
                break
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastOutputMs > STALL_MS && now - lastInputMs < 1000) {
                AaLog.w("Decoder stalled; restarting")
                Thread { restart(c) }.start()
                break
            }
        }
    }

    @Synchronized
    private fun restart(owner: MediaCodec) {
        if (codec !== owner || !running) return
        stop()
        failed()
    }

    private fun failed() {
        if (stable) restarts = 0
        firstRenderedMs = 0
        lastRenderedMs = 0
        rendered = 0
        if (deadline != null) return
        if (++restarts > 2) {
            onFailure?.invoke()
            return
        }
        // An ignored focus request leaves no decoder thread to observe a stall.
        val wait = object : Runnable {
            override fun run(): Unit = synchronized(this@VideoDecoder) {
                if (deadline !== this) return@synchronized
                deadline = null
                if (rendered == 0L) {
                    stop()
                    failed()
                }
            }
        }
        deadline = wait
        handler.postDelayed(wait, STALL_MS)
        onNeedKeyframe?.invoke()
    }

    @Synchronized
    fun stop() {
        deadline?.let(handler::removeCallbacks)
        deadline = null
        running = false
        val t = output
        output = null
        if (t != null && t !== Thread.currentThread()) t.join(500)
        codec?.let {
            try {
                it.stop()
            } catch (ignored: IllegalStateException) {
            }
            it.release()
        }
        codec = null
    }
}
