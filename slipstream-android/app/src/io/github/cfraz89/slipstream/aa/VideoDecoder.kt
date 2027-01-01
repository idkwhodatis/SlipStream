// Adapted from OpenCfMoto and headunit-revived (AGPL-3.0): decoder/VideoDecoder.kt, aap/AapVideo.kt.
package io.github.cfraz89.slipstream.aa

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.SystemClock
import io.github.cfraz89.slipstream.RelayInput
import io.github.cfraz89.slipstream.StageDurations
import java.util.concurrent.atomic.AtomicLong

/** Reassembles Android Auto's H.264 fragments and decodes onto [surface], asked for at the first frame. */
class VideoDecoder(
    private val surface: () -> RelayInput?,
    private val width: Int,
    private val height: Int,
    private val handler: android.os.Handler,
) {
    private companion object {
        const val TIMEOUT_US = 10_000L
        const val MAX_ACCESS_UNIT = 2 * 1024 * 1024
        const val STALL_MS = 3_000L
    }

    private val assembly = AaVideoAssembler(MAX_ACCESS_UNIT)
    private val reference = AaVideoReference()
    private val choices by lazy {
        AaCodecChoices(runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } }
                .sortedBy { if (it.isHardwareAccelerated) 0 else 1 }
                .distinctBy { it.canonicalName }
                .map { it.name }
        }.getOrElse { emptyList() })
    }
    private var activeCandidate: String? = null
    private val queued = AtomicLong()
    private val queuedPictures = AtomicLong()
    private val outputPictures = AtomicLong()
    private val cadence = AaCadence()
    private val decoderEpoch = AtomicLong()
    private val dropped = AtomicLong()
    private val dequeueTime = StageDurations()
    @Volatile private var codecDescription = "none"
    private class DecodeProgress(val epoch: Long = 0) {
        val demand = AaDecoderDemand(STALL_MS)
        @Volatile var lastOutputPts = Long.MIN_VALUE
        @Volatile var firstRenderedMs = 0L
        @Volatile var lastRenderedMs = 0L
        @Volatile var rendered = 0L

        val stable get() = rendered >= 30 && lastRenderedMs - firstRenderedMs >= 30_000L
    }

    @Volatile private var progress = DecodeProgress()
    private var syncPts: Long? = null
    private var closed = false
    private var exhausted = false
    @Volatile private var codec: MediaCodec? = null
    private var output: Thread? = null
    private var producer: RelayInput? = null
    @Volatile private var running = false
    @Volatile private var lastInputMs = 0L
    private var startNs = 0L
    private var restarts = 0
    private var deadline: Runnable? = null
    var onFailure: (() -> Unit)? = null
    val stable get() = progress.stable

    internal fun progress(): String {
        val now = SystemClock.elapsedRealtime()
        fun age(at: Long) = if (at == 0L) "none" else (now - at).coerceAtLeast(0L).toString()
        val p = progress
        val source = cadence.take()
        return "AA decoded=${p.rendered} inputAgeMs=${age(lastInputMs)} outputAgeMs=${age(p.lastRenderedMs)} " +
            "aaQueued=${queued.get()} aaDropEvents=${dropped.get()} aaCodec=$codecDescription " +
            "aaPictureAU=${source.pictures} aaQueuedPictures=${queuedPictures.get()} " +
            "aaOutputPictures=${outputPictures.get()} decoderEpoch=${p.epoch} " +
            "aaTimestamped=${source.timed} aaSourceEpoch=${source.epoch} aaSourceRawDelta(min/max/n)=" +
            "${source.min}/${source.max}/${source.deltas} aaSourceDuplicates=${source.duplicates} " +
            "aaSourceMissing=${source.missing} aaDequeueMs(avg/max/n)=${dequeueTime.take()}"
    }

    /** After a lost fragment or a stall. */
    var onNeedKeyframe: (() -> Unit)? = null

    /** False if not video data. */
    @Synchronized
    fun process(message: AapMessage): Boolean {
        val result = assembly.accept(message.flags.toInt(), message.type, message.data, message.size, message.totalPlaintextSize)
        if (result == AaVideoAssembler.Result.Other) return false
        if (closed || exhausted) {
            assembly.reset()
            return true
        }
        when (result) {
            is AaVideoAssembler.Result.Invalid -> loseReference(result.why)
            is AaVideoAssembler.Result.Partial -> if (result.replaced) loseReference("unfinished access unit")
            is AaVideoAssembler.Result.Complete -> {
                if (result.replaced) loseReference("unfinished access unit")
                decode(result.unit)
            }
            AaVideoAssembler.Result.Other -> Unit
        }
        return true
    }

    private fun decode(unit: AaVideoUnit) {
        // Input activity includes pictures dropped during recovery or pressure.
        if (unit.hasPicture) cadence.picture(unit.sourceTimestamp)
        val pictureAt = if (unit.hasPicture) SystemClock.elapsedRealtime().also { lastInputMs = it } else null
        val beforeStart = progress
        pictureAt?.let(beforeStart.demand::input)
        if (!reference.maySubmit(unit)) {
            if (unit.hasPicture) loseReference("waiting for configured IDR")
            return
        }
        val c = codec ?: start() ?: run {
            loseReference("decoder unavailable")
            return
        }
        if (progress !== beforeStart) pictureAt?.let(progress.demand::input)
        try {
            val before = System.nanoTime()
            val index = try {
                c.dequeueInputBuffer(TIMEOUT_US)
            } finally {
                dequeueTime.add(System.nanoTime() - before)
            }
            if (index < 0) {
                loseReference("decoder input full", configurationLost = unit.parameters != 0)
                return
            }
            val input = c.getInputBuffer(index)
            if (input == null || unit.size > input.capacity()) {
                // A dequeued slot belongs to this codec until it is queued or the codec retires.
                choices.reject(activeCandidate)
                restart(c, "decoder input unavailable or too small for ${unit.size} bytes")
                return
            }
            input.clear()
            input.put(unit.bytes, unit.offset, unit.size)
            val pts = (System.nanoTime() - startNs) / 1_000
            c.queueInputBuffer(
                index, 0, unit.size, pts,
                if (unit.configOnly) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0,
            )
            queued.incrementAndGet()
            if (unit.hasPicture) queuedPictures.incrementAndGet()
            if (!reference.synced && unit.hasIdr) syncPts = pts
            reference.submitted(unit)
        } catch (e: IllegalStateException) {
            AaLog.e("Decoder input failed", e)
            restart(c, "decoder input failed")
        } catch (e: IllegalArgumentException) {
            AaLog.e("Decoder rejected access unit", e)
            restart(c, "decoder rejected access unit")
        }
    }

    private fun start(): MediaCodec? {
        val producer = runCatching { surface() }.getOrElse {
            AaLog.e("Could not obtain decoder surface", it)
            null
        } ?: return null
        this.producer = producer
        if (!producer.surface.isValid) {
            retireProducer()
            return null
        }
        val c = firstConfiguredAaCodec(
            choices.available(),
            { name ->
                val candidate = if (name == null) MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                else MediaCodec.createByCodecName(name)
                activeCandidate = name
                candidate
            },
            { candidate ->
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_ACCESS_UNIT)
                // The stream doesn't bound reordering, so decoders buffer a dozen frames without this.
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                format.setInteger(MediaFormat.KEY_PRIORITY, 0)
                candidate.configure(format, producer.surface, null, 0)
                candidate.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT)
                candidate.start()
            },
            { it.release() },
            { name, e -> AaLog.e("Could not start decoder ${name ?: "default"}", e) },
        ) ?: run {
            retireProducer()
            return null
        }
        codecDescription = runCatching {
            "${c.name}(hw=${c.codecInfo.isHardwareAccelerated},sw=${c.codecInfo.isSoftwareOnly})"
        }.getOrDefault("unknown")
        AaLog.i("Decoder configured for ${width}x$height with $codecDescription")
        val p = DecodeProgress(decoderEpoch.incrementAndGet())
        progress = p
        codec = c
        startNs = System.nanoTime()
        running = true
        return try {
            output = Thread({ drain(c, p) }, "slipstream-aa-decoder").apply { start() }
            c
        } catch (e: RuntimeException) {
            AaLog.e("Could not start decoder drain", e)
            retireCodec()
            null
        }
    }

    /** Restarts a decoder that takes input but outputs nothing. */
    private fun drain(c: MediaCodec, p: DecodeProgress) {
        val info = MediaCodec.BufferInfo()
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
                    // Surface-output codecs need not report a byte size for a rendered picture.
                    val picture = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 &&
                        (info.size > 0 || info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0)
                    if (picture) c.releaseOutputBuffer(index, System.nanoTime()) else c.releaseOutputBuffer(index, false)
                    if (!running || codec !== c) return
                    if (picture) {
                        val lastOutputMs = SystemClock.elapsedRealtime()
                        p.demand.output()
                        p.lastOutputPts = maxOf(p.lastOutputPts, info.presentationTimeUs)
                        if (p.rendered == 0L) p.firstRenderedMs = lastOutputMs
                        p.lastRenderedMs = lastOutputMs
                        p.rendered++
                        outputPictures.incrementAndGet()
                    }
                }
            } catch (e: IllegalStateException) {
                if (running && codec === c) {
                    AaLog.w("Decoder output failed: ${e.message}")
                    Thread { restart(c, "decoder output failed") }.start()
                }
                break
            }
            val now = SystemClock.elapsedRealtime()
            if (p.demand.stalled(now)) {
                AaLog.w("Decoder stalled; restarting")
                Thread { restart(c, "decoder stalled") }.start()
                break
            }
        }
    }

    @Synchronized
    private fun restart(owner: MediaCodec, why: String) {
        if (codec !== owner || !running || closed) return
        loseReference(why, retire = true)
    }

    private fun syncOutputArrived(): Boolean =
        reference.synced && syncPts?.let { progress.lastOutputPts >= it } == true

    private fun loseReference(why: String, configurationLost: Boolean = false, retire: Boolean = false) {
        dropped.incrementAndGet()
        val alreadyWaiting = deadline != null && !syncOutputArrived()
        if (retire) retireCodec()
        else if (configurationLost) reference.reset()
        else reference.lose()
        syncPts = null
        if (alreadyWaiting || exhausted || closed) return
        cancelDeadline()
        if (stable) restarts = 0
        val p = progress
        p.firstRenderedMs = 0
        p.lastRenderedMs = 0
        p.rendered = 0
        AaLog.w("AA video reference lost: $why")
        requestRecovery()
    }

    private fun cancelDeadline() {
        deadline?.let(handler::removeCallbacks)
        deadline = null
    }

    private fun requestRecovery() {
        if (closed || exhausted || deadline != null) return
        if (++restarts > 2) {
            exhausted = true
            onFailure?.invoke()
            return
        }
        // A rejected focus request may leave no decoder thread to observe a stall.
        val wait = object : Runnable {
            override fun run(): Unit = synchronized(this@VideoDecoder) {
                if (deadline !== this || closed) return@synchronized
                deadline = null
                if (!syncOutputArrived()) {
                    retireCodec()
                    requestRecovery()
                }
            }
        }
        deadline = wait
        handler.postDelayed(wait, STALL_MS)
        onNeedKeyframe?.invoke()
    }

    private fun retireProducer() {
        producer?.retire()
        producer = null
    }

    private fun retireCodec() {
        // Revoke producer readiness before waiting for decoder drain/stop, even when
        // the relay intentionally holds its previous image during an AA-only retry.
        running = false
        retireProducer()
        val t = output
        output = null
        val c = codec
        codec = null
        codecDescription = "none"
        reference.reset()
        assembly.reset()
        syncPts = null
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(500)
            } catch (ignored: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        if (c != null) {
            try {
                c.stop()
            } catch (e: RuntimeException) {
                AaLog.w("Decoder stop failed: ${e.message}")
            } finally {
                try {
                    c.release()
                } catch (e: RuntimeException) {
                    AaLog.w("Decoder release failed: ${e.message}")
                }
            }
        }
    }

    /** Close producer readiness before potentially slow microphone/codec teardown. */
    @Synchronized
    internal fun closeInput() {
        closed = true
        cancelDeadline()
        retireProducer()
    }

    @Synchronized
    fun stop() {
        closeInput()
        retireCodec()
    }
}
