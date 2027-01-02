package io.github.cfraz89.slipstream

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel as PL
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import io.github.cfraz89.slipstream.aa.AndroidAuto
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/** Encodes [DeviceDisplay] for the core. */
class ScreenStream(
    private val context: Context,
    private val session: Long,
    private val generation: Long,
    private val onError: Runnable,
) {
    companion object {
        @Volatile var current: ScreenStream? = null
            private set

        private const val TAG = "slipstream"
        private val encoderLease = EncoderLease()
        private const val PREVIEW_RETIRE_WAIT_MS = 8_000L
        private const val DISPLAY_STOP_GRACE_MS = 4_000L
        private const val RETIRE_WAIT_MS = 8_000L
        private const val RELAY_REQUEST_MS = 4_000L
        /** Every device's at scale 1; reported physical sizes are too often wrong to go by. */
        const val DENSITY = 240
        /** Android Auto's at scale 1, which suits its larger UI, where that leaves it a keyboard. */
        const val AA_DENSITY = 200
        const val STILL_REDRAW_MS = 100L
        const val DEFAULT_BITRATE = 8_000_000
        const val QP_MIN = 26
        /** Matches what the Linux build sends the CFMOTO. */
        const val HEVC_BITRATE = 3_000_000
        const val STALL_MS = 10_000L
        const val WATCHDOG_INTERVAL_MS = 2_000L
        const val STATS_INTERVAL_MS = 5_000L
        /** Of the view's height. */
        const val CUE_FRACTION = 0.14f
        /** So a quick tap still shows. */
        /** Encoder buffers saved from each session's start: the config and ~6 s. */
        const val SAMPLE_BUFFERS = 60
        const val KEPT_SAMPLES = 6
        const val SAMPLE_PREFIX = "stream-"

        /** The session's stream is on a software encoder because the hardware ones refused it. */
        var softwareFallback by shared { mutableStateOf(false) }
            private set

        /** Percent of the automatic density. */
        const val KEY_SCALE = "scale"
        /** Legacy absolute density, overridden by [KEY_SCALE]. */
        const val KEY_DENSITY = "density"

        /** [address]'s [KEY_SCALE], ignoring the legacy density. */
        fun scale(context: Context, address: String? = DevicePrefs.current(context)): Int =
            DevicePrefs.get(context, address, KEY_SCALE, "").toIntOrNull() ?: 100

        /** [scale] overrides [address]'s setting. */
        fun density(context: Context, address: String? = DevicePrefs.current(context), scale: Int? = null): Int {
            (scale ?: DevicePrefs.get(context, address, KEY_SCALE, "").toIntOrNull())?.let { return DENSITY * it / 100 }
            return DevicePrefs.get(context, address, KEY_DENSITY, "").toIntOrNull() ?: DENSITY
        }

        /**
         * HEVC Main VBR, or H.264 Constrained Baseline CBR. Phone encoders default to High, which
         * devices stop reading.
         */
        fun applyProfile(
            format: MediaFormat, caps: MediaCodecInfo.CodecCapabilities, hevc: Boolean,
        ) {
            val wanted = if (hevc) {
                listOf(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
            } else {
                listOf(
                    MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                )
            }
            wanted.firstOrNull { profile -> caps.profileLevels.any { it.profile == profile } }?.let { profile ->
                format.setInteger(MediaFormat.KEY_PROFILE, profile)
                // OMX encoders refuse a profile without a level.
                val most = caps.profileLevels.filter { it.profile == profile }.maxOf { it.level }
                val needed = level(
                    hevc, format.getInteger(MediaFormat.KEY_WIDTH), format.getInteger(MediaFormat.KEY_HEIGHT),
                    format.getInteger(MediaFormat.KEY_FRAME_RATE), format.getInteger(MediaFormat.KEY_BIT_RATE),
                )
                format.setInteger(MediaFormat.KEY_LEVEL, minOf(needed, most))
            }
            val mode = if (hevc) {
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            } else {
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            }
            if (caps.encoderCapabilities?.isBitrateModeSupported(mode) == true) {
                format.setInteger(MediaFormat.KEY_BITRATE_MODE, mode)
            }
        }

        /** The lowest level whose limits fit; devices may not read higher. */
        fun level(hevc: Boolean, width: Int, height: Int, fps: Int, bitrate: Int): Int {
            val (size, levels) = if (hevc) {
                width.toLong() * height to HEVC_LEVELS
            } else {
                ((width + 15) / 16).toLong() * ((height + 15) / 16) to AVC_LEVELS
            }
            val kbps = bitrate / 1000
            return (levels.firstOrNull { size <= it.frame && size * fps <= it.rate && kbps <= it.kbps } ?: levels.last()).level
        }

        /** [frame] and [rate] in macroblocks for H.264, luma samples for HEVC. */
        private class Level(val level: Int, val frame: Long, val rate: Long, val kbps: Int)

        /** Baseline bitrates. */
        private val AVC_LEVELS = listOf(
            Level(PL.AVCLevel1, 99, 1_485, 64), Level(PL.AVCLevel11, 396, 3_000, 192),
            Level(PL.AVCLevel12, 396, 6_000, 384), Level(PL.AVCLevel13, 396, 11_880, 768),
            Level(PL.AVCLevel2, 396, 11_880, 2_000), Level(PL.AVCLevel21, 792, 19_800, 4_000),
            Level(PL.AVCLevel22, 1_620, 20_250, 4_000), Level(PL.AVCLevel3, 1_620, 40_500, 10_000),
            Level(PL.AVCLevel31, 3_600, 108_000, 14_000), Level(PL.AVCLevel32, 5_120, 216_000, 20_000),
            Level(PL.AVCLevel4, 8_192, 245_760, 20_000), Level(PL.AVCLevel41, 8_192, 245_760, 50_000),
            Level(PL.AVCLevel42, 8_704, 522_240, 50_000), Level(PL.AVCLevel5, 22_080, 589_824, 135_000),
            Level(PL.AVCLevel51, 36_864, 983_040, 240_000), Level(PL.AVCLevel52, 36_864, 2_073_600, 240_000),
        )

        /** Main tier. */
        private val HEVC_LEVELS = listOf(
            Level(PL.HEVCMainTierLevel1, 36_864, 552_960, 128),
            Level(PL.HEVCMainTierLevel2, 122_880, 3_686_400, 1_500),
            Level(PL.HEVCMainTierLevel21, 245_760, 7_372_800, 3_000),
            Level(PL.HEVCMainTierLevel3, 552_960, 16_588_800, 6_000),
            Level(PL.HEVCMainTierLevel31, 983_040, 33_177_600, 10_000),
            Level(PL.HEVCMainTierLevel4, 2_228_224, 66_846_720, 12_000),
            Level(PL.HEVCMainTierLevel41, 2_228_224, 133_693_440, 20_000),
            Level(PL.HEVCMainTierLevel5, 8_912_896, 267_386_880, 25_000),
            Level(PL.HEVCMainTierLevel51, 8_912_896, 534_773_760, 40_000),
            Level(PL.HEVCMainTierLevel52, 8_912_896, 1_069_547_520, 60_000),
        )

        /** Some encoders reject sizes that aren't 16-aligned, like 1080x600. Hardware first. */
        fun encoders(mime: String, width: Int, height: Int): List<String> {
            val sized = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
                info.isEncoder && info.supportedTypes.any { type ->
                    type.equals(mime, ignoreCase = true) &&
                        info.getCapabilitiesForType(type).videoCapabilities?.isSizeSupported(width, height) == true
                }
            }
            if (sized.isEmpty()) Log.w(TAG, "No $mime encoder claims ${width}x$height")
            return sized.sortedBy { if (it.isHardwareAccelerated) 0 else 1 }.map { it.name }
        }

        /** Tuning some encoders refuse; the profile devices need stays. */
        internal val OPTIONAL_KEYS = listOf(
            MediaFormat.KEY_VIDEO_QP_I_MIN, MediaFormat.KEY_VIDEO_QP_P_MIN, MediaFormat.KEY_MAX_FPS_TO_ENCODER,
            MediaFormat.KEY_PRIORITY, MediaFormat.KEY_BITRATE_MODE,
        )

        fun format(mime: String, width: Int, height: Int, fps: Int, bitrate: Int): MediaFormat =
            MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
                // The accessory requests keyframes; at ~250 KB each, frequent ones swamp the link.
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                // Caps a frame's size, whose bursts back up the link.
                setInteger(MediaFormat.KEY_VIDEO_QP_I_MIN, QP_MIN)
                setInteger(MediaFormat.KEY_VIDEO_QP_P_MIN, QP_MIN)
            }

        /**
         * Configured with as much of [format]'s tuning as an encoder takes: on a refusal, drops
         * [OPTIONAL_KEYS] one at a time, then moves to the next encoder.
         */
        internal fun configured(
            format: MediaFormat, mime: String, width: Int, height: Int, hevc: Boolean,
            callback: MediaCodec.Callback, handler: Handler, own: (MediaCodec?) -> Unit = {},
        ): MediaCodec {
            val names = encoders(mime, width, height).ifEmpty { listOf(null) }
            val refused = mutableListOf<String>()
            val candidates = object : EncoderCandidates<MediaCodec, MediaFormat> {
                private var refuser: String? = null
                override fun format() = MediaFormat(format)
                override fun create(name: String?): MediaCodec {
                    refuser = name ?: refuser
                    return if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createEncoderByType(mime)
                }
                override fun own(codec: MediaCodec?) = own.invoke(codec)
                override fun prepare(codec: MediaCodec, format: MediaFormat) =
                    applyProfile(format, codec.codecInfo.getCapabilitiesForType(mime), hevc)
                override fun configure(codec: MediaCodec, format: MediaFormat) {
                    codec.setCallback(callback, handler)
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
                override fun release(codec: MediaCodec) = codec.release()
                override fun refused(
                    name: String?, codec: MediaCodec?, format: MediaFormat, failure: Exception, first: Boolean,
                ) {
                    if (!first) return
                    val error = (failure as? MediaCodec.CodecException)
                        ?.let { "${it.diagnosticInfo} (${it.errorCode})" } ?: failure.message
                    try {
                        val info = codec?.codecInfo
                        val label = codec?.name ?: name ?: mime
                        refuser = label
                        if (info?.isHardwareAccelerated == true) refused += label
                        val detail = info?.let { describe(it, mime, width, height) } ?: "creation failed"
                        Log.w(TAG, "$label refused $format: $error; $detail")
                    } catch (e: RuntimeException) {
                        Log.w(TAG, "${name ?: mime} refused $format: $error; capabilities unavailable", e)
                    }
                }
                override fun drop(format: MediaFormat, key: String) = format.removeKey(key)
                override fun retry(name: String?, key: String) {
                    Log.w(TAG, "${refuser ?: name ?: mime} refused the format; trying without $key")
                }
            }
            val c = candidates.select(names, OPTIONAL_KEYS)
            // A diagnostic query must not leak a successfully configured native resource.
            try {
                val hardware = c.codecInfo.isHardwareAccelerated
                softwareFallback = !hardware && refused.isNotEmpty()
                Reports.context(
                    "encoder",
                    mapOf("name" to c.name, "hardware" to hardware, "refused" to refused.joinToString().ifEmpty { null }),
                )
            } catch (e: RuntimeException) {
                Log.w(TAG, "Encoder configured; capabilities unavailable", e)
            }
            return c
        }

        /** What [info] claims to support, for diagnosing a refusal. */
        internal fun describe(info: MediaCodecInfo, mime: String, width: Int, height: Int): String {
            val caps = info.getCapabilitiesForType(mime)
            val video = caps.videoCapabilities
            val encoder = caps.encoderCapabilities
            val modes = mapOf(
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ to "CQ",
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR to "VBR",
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR to "CBR",
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR_FD to "CBR_FD",
            ).filterKeys { encoder?.isBitrateModeSupported(it) == true }.values
            val rates = try {
                "${video?.getSupportedFrameRatesFor(width, height)}, achievable ${video?.getAchievableFrameRatesFor(width, height)}"
            } catch (e: IllegalArgumentException) {
                "size unsupported"
            }
            return "hardware=${info.isHardwareAccelerated} " +
                "profiles=${caps.profileLevels.joinToString { "%x/%x".format(it.profile, it.level) }} " +
                "modes=$modes widths=${video?.supportedWidths} heights=${video?.supportedHeights} " +
                "align=${video?.widthAlignment}x${video?.heightAlignment} bitrates=${video?.bitrateRange} " +
                "fps@${width}x$height=$rates colors=${caps.colorFormats.joinToString { "%x".format(it) }}"
        }
    }

    private val thread = HandlerThread("slipstream-encoder").apply { isDaemon = true }
    private val stopping = AtomicBoolean()
    @Volatile private var codec: MediaCodec? = null
    private var configuringCodec: MediaCodec? = null
    private var closeDisplay: Runnable? = null
    @Volatile private var touches: Touch? = null
    @Volatile private var touchOwner: Any? = null
    private var closeBars: Runnable? = null
    private var closingDisplay: ProducerClose? = null
    private var reopenFailed = false
    @Volatile private var relay: Relay? = null
    private var encoderInput: Surface? = null
    private var encoderStarted = false
    /** Off the encoder thread, which it watches. */
    private val watchdogHandler = Handler(Looper.getMainLooper())
    private val displayPower = DisplayPowerDiagnostics(context, watchdogHandler, session, generation) { Log.i(TAG, it) }
    @Volatile private var lastOutput = 0L
    val stats = StreamStats(SystemClock.uptimeMillis())
    private val statsLog = Executors.newSingleThreadScheduledExecutor()
    private val cpuShare = ProcessCpuShare(Process.getElapsedCpuTime(), SystemClock.elapsedRealtime())
    private var backCue: Bitmap? = null
    private var selectCue: Bitmap? = null
    private val sample = StreamSample(SAMPLE_BUFFERS) { e -> Log.w(TAG, "No stream sample", e) }

    /** The display and the system bar share the view rectangle of the panel as [layout] splits it. */
    fun start(width: Int, height: Int, fps: Int, layout: Navbar.Layout, hevc: Boolean) {
        check(!stopping.get())
        check(DeviceDisplay.lease.acquireLive(this, PREVIEW_RETIRE_WAIT_MS, PreviewDisplay::retireForLive)) {
            "The previous display is still retiring; retry when its cleanup finishes"
        }
        if (!encoderLease.acquire(this)) {
            DeviceDisplay.lease.releaseLive(this)
            error("The previous video encoder is still retiring; retry when its cleanup finishes")
        }
        val density = density(context)
        val viewX = layout.display.left
        val viewY = layout.display.top
        val viewWidth = layout.display.width()
        val viewHeight = layout.display.height()

        val mime = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val bitrate = intSetting("bitrate", if (hevc) HEVC_BITRATE else DEFAULT_BITRATE)
        val format = format(mime, width, height, fps, bitrate)

        Native.startEncoder(session, generation)
        thread.start()
        val c = configured(format, mime, width, height, hevc, callback, Handler(thread.looper)) { configuringCodec = it }
        codec = c
        configuringCodec = null
        Log.i(
            TAG,
            "Encoding ${width}x$height@$fps with ${c.name} hardware=${c.codecInfo.isHardwareAccelerated} " +
                "softwareOnly=${c.codecInfo.isSoftwareOnly}; display ${viewWidth}x$viewHeight at " +
                "($viewX,$viewY), ${density}dpi",
        )
        val input = c.createInputSurface()
        encoderInput = input
        c.start()
        encoderStarted = true

        // The relay also keeps a still screen sending.
        val bars = if (DeviceDisplay.barsInDisplay) emptyList() else layout.bars.map { it to Navbar.strip(context, it) }
        val overlays = bars.map { (_, strip) ->
            Relay.Overlay(strip, Bitmap.createBitmap(strip.width(), strip.height(), Bitmap.Config.ARGB_8888))
        }
        val r = Relay(input, width, height, layout.display, overlays, fps, STILL_REDRAW_MS, stats, RELAY_REQUEST_MS,
            onContent = { source, ready ->
                if (!stopping.get()) {
                    Native.aaContentState(session, generation, source, ready)
                    if (ready) Log.i(TAG, "AA content ready encoder=$generation producer=$source (relay submitted; presentation unknown)")
                }
            },
        ) {
            stats.drawn(SystemClock.uptimeMillis())
        }
        relay = r
        r.start()
        showBars = {
            bars.withIndex().associate { (i, bar) -> bar.first.kind to PresentedBar(context, bar.second, bar.first) { r.overlay(i, it) } }
        }
        relayBars = showBars()
        val cueSize = (viewHeight * CUE_FRACTION).roundToInt()
        backCue = Cues.back(cueSize)
        selectCue = Cues.select(cueSize)
        reopen = reopen@{
            if (stopping.get() || reopenFailed) return@reopen
            val previous = retireDisplay()
            if (previous != null && !previous.await(DISPLAY_STOP_GRACE_MS)) {
                reopenFailed = true
                Log.w(TAG, "Display close stalled during reopen; ending the session")
                onError.run()
                return@reopen
            }
            closingDisplay = null
            r.crop(1f, 1f)
            // A fresh surface: Android Auto's decoder may still hold the last one.
            // Fresh, for a scale changed since.
            val now = density(context)
            val target = newInputSurface() ?: return@reopen
            closeDisplay = DeviceDisplay.open(context, viewWidth, viewHeight, now, target)
            if (closeDisplay == null) {
                reopenFailed = true
                Log.w(TAG, "No display producer attached; ending the session")
                onError.run()
                return@reopen
            }
            displayPower.attached()
            if (SlipstreamMode.isOn(context)) {
                val owner = checkNotNull(Shell.displayOwner)
                closeBars = DeviceDisplay.showHome(context, layout, owner)
            }
            val owner = Any()
            touchOwner = owner
            touches = touchFor(layout, owner)
        }
        // Set before opening: Android Auto crops through it on connect.
        current = this
        reopen?.invoke()
        displayPower.start()
        lastOutput = SystemClock.uptimeMillis()
        watchdogHandler.postDelayed(watchdog, WATCHDOG_INTERVAL_MS)
        statsLog.scheduleWithFixedDelay(::logStats, STATS_INTERVAL_MS, STATS_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    /** Asks the shell server, which may be slow. */
    private fun logStats() {
        val memory = ActivityManager.MemoryInfo().also(context.getSystemService(ActivityManager::class.java)::getMemoryInfo)
        val power = context.getSystemService(PowerManager::class.java)
        val thermal = power.currentThermalStatus
        val display = displayPower.sample()
        val cpu = cpuShare.take(Process.getElapsedCpuTime(), display.elapsedRealtimeMs)
        val cpuText = cpu?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "n/a"
        val frames = stats.take(SystemClock.uptimeMillis())
        val stages = stats.stages.take()
        val decoder = AndroidAuto.videoProgress()
        Reports.log(
            "Stream: $frames; ${Shell.workload() ?: "no shell display"}; " +
                "$decoder thermal status $thermal, ${memory.availMem shr 20} of ${memory.totalMem shr 20} MB free" +
                (if (memory.lowMemory) ", low" else "") +
                "; $display; appCpuCorePct=$cpuText; $stages",
        )
    }

    private var reopen: (() -> Unit)? = null

    /** Called on Session's handler alongside start and stop, so the relay cannot close mid-reopen. */
    fun reopen() {
        reopen?.invoke()
    }


    fun newInputSurface(): Surface? = newInput(false)?.surface

    fun newInput(aaContent: Boolean): RelayInput? {
        val r = relay ?: return null
        val input = try {
            r.newInput(aaContent)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Relay input failed", e)
            null
        }
        if (input == null && !stopping.get() && relay === r) onError.run()
        return input
    }

    fun crop(width: Float, height: Float) {
        relay?.crop(width, height)
    }

    /** Badges the picture for switchgear back and select; see [Cues]. */
    fun cue(back: Boolean) {
        val badge = (if (back) backCue else selectCue) ?: return
        relay?.cue(badge)
    }

    private val barsLock = Any()
    private var showBars: () -> Map<Navbar.Kind, PresentedBar> = { emptyMap() }
    /** Empty with the bars in the display. */
    @Volatile private var relayBars = emptyMap<Navbar.Kind, PresentedBar>()

    /** Rebuilt, for their parts. */
    fun redrawBars() {
        watchdogHandler.post {
            val (create, previous) = synchronized(barsLock) {
                if (stopping.get()) return@post
                val previous = relayBars
                relayBars = emptyMap()
                showBars to previous
            }
            previous.values.forEach { it.close() }
            if (stopping.get()) return@post
            val replacement = create()
            val retained = synchronized(barsLock) {
                if (stopping.get()) false else {
                    relayBars = replacement
                    true
                }
            }
            if (!retained) replacement.values.forEach { it.close() }
        }
    }

    private fun touchFor(layout: Navbar.Layout, owner: Any): Touch {
        fun current() = touchOwner === owner && !stopping.get() && DeviceDisplay.lease.ownsLive(this)
        val d = layout.display
        val display = DeviceDisplay.touch(d.left, d.top, d.width(), d.height(), ::current)
        if (DeviceDisplay.barsInDisplay || layout.bars.isEmpty()) return display
        val strips = layout.bars.associate { it.kind to Navbar.strip(context, it) }
        // A pointer's bar is fixed at DOWN, even if redrawBars replaces the bar.
        return CapturedTouches(
            { x, y ->
                if (!current()) null else {
                    val kind = strips.entries.firstOrNull { it.value.contains(x.toInt(), y.toInt()) }?.key
                    if (kind == null) display else relayBars[kind]?.let { bar ->
                        fun ownsBar() = current() && relayBars[kind] === bar
                        Touch { action, pointer, panelX, panelY ->
                            if (!ownsBar()) false else {
                                bar.touch(action, pointer, panelX, panelY, ::ownsBar)
                                true
                            }
                        }
                    }
                }
            },
            { current() },
        ) { target, action, pointer, x, y -> target.touch(action, pointer, x, y) }
    }

    fun touch(action: Int, pointer: Int, x: Float, y: Float): Boolean =
        touches?.touch(action, pointer, x, y) == true

    private fun intSetting(key: String, fallback: Int): Int =
        Profiles.setting(context, key, fallback.toString()).toIntOrNull() ?: fallback

    /** A still screen produces frames too, so silence means the pipeline is wedged. */
    private val watchdog = object : Runnable {
        override fun run() {
            if (stopping.get()) return
            val silent = SystemClock.uptimeMillis() - lastOutput
            if (silent >= STALL_MS) {
                Log.w(TAG, "No frames from the encoder for ${silent}ms; ending the session")
                onError.run()
                return
            }
            watchdogHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    /** The view and bar as the device shows them, scaled by [scale]. On the relay's thread. */
    fun captureScreen(scale: Float, sink: (Bitmap) -> Unit) {
        relay?.captureScreen(scale, sink)
    }

    fun requestKeyframe() {
        if (stopping.get()) return
        val c = codec ?: return
        try {
            c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            relay?.redraw()
        } catch (ignored: IllegalStateException) {
        }
    }

    /** Called on the session handler; the same worker owns the close through reopen and stop. */
    private fun retireDisplay(before: (() -> Unit)? = null): ProducerClose? {
        touchOwner = null
        touches = null
        relayBars.values.forEach(PresentedBar::cancelTouches)
        closingDisplay?.let { return it }
        val barDisplay = closeBars
        closeBars = null
        val display = closeDisplay
        closeDisplay = null
        if (before == null && barDisplay == null && display == null) return null
        return ProducerClose {
            try {
                before?.invoke()
                cleanup("display bars") { barDisplay?.run() }
            } finally {
                try {
                    display?.run()
                } catch (e: Exception) {
                    Log.w(TAG, "Display producer close failed; retaining lease", e)
                    throw e
                }
            }
        }.also { closingDisplay = it }
    }

    fun stop() {
        if (!stopping.compareAndSet(false, true)) return
        Native.aaContentState(session, generation, Long.MAX_VALUE, false)
        if (current === this) current = null
        watchdogHandler.removeCallbacks(watchdog)
        displayPower.stop()
        statsLog.shutdownNow()
        val bars = synchronized(barsLock) {
            showBars = { emptyMap() }
            relayBars.also { relayBars = emptyMap() }
        }
        reopen = null
        val r = relay
        relay = null
        val c = codec ?: configuringCodec
        val input = encoderInput
        encoderInput = null
        val started = encoderStarted
        encoderStarted = false
        r?.quiesce()
        val closeRelayBars = { bars.values.forEach { cleanup("bar") { it.close() } } }
        val previousClose = closingDisplay
        val producersClosed = if (previousClose == null) checkNotNull(retireDisplay(closeRelayBars)) else ProducerClose {
            closeRelayBars()
            check(previousClose.await(null)) { "Display retirement failed" }
        }
        sample.retire()
        val retirement = Thread({
            val retired = try {
                EncoderTeardown(
                    awaitProducers = { producersClosed.await(DISPLAY_STOP_GRACE_MS) },
                    awaitRelay = { timeout -> r?.awaitStopped(timeout) ?: true },
                    retireCodec = {
                        if (c != null && started) cleanup("encoder stop") { c.stop() }
                        val released = if (c == null) true else try {
                            c.release()
                            true
                        } catch (e: RuntimeException) {
                            Log.w(TAG, "Could not release encoder; preventing an overlapping encoder", e)
                            false
                        }
                        codec = null
                        configuringCodec = null
                        thread.quitSafely()
                        released
                    },
                    releaseSurface = { cleanup("encoder input surface") { input?.release() } },
                    warning = { Log.w(TAG, it) },
                ).finish()
            } catch (e: RuntimeException) {
                Log.e(TAG, "Video retirement failed; preventing an overlapping encoder", e)
                false
            }
            if (retired) {
                // Forced disconnection may finish the codec before the producer's close returns.
                if (!producersClosed.await(null)) {
                    Log.w(TAG, "Display retirement failed; preventing an overlapping producer")
                    return@Thread
                }
                if (encoderLease.release(this)) {
                    DeviceDisplay.lease.releaseLive(this)
                    Log.i(TAG, "Video pipeline retired")
                }
            } else Log.w(TAG, "Video retirement incomplete; reconnect cannot replace this encoder")
        }, "slipstream-video-retire").apply { isDaemon = true; start() }
        // A vendor stop/release may itself hang; the retirement worker retains exclusive ownership.
        if (!awaitThreadExit(retirement, RETIRE_WAIT_MS)) {
            Log.w(TAG, "Video cleanup still outstanding; postponing replacement encoder")
        }
    }

    private inline fun cleanup(resource: String, release: () -> Unit) {
        try {
            release()
        } catch (e: Exception) {
            Log.w(TAG, "Could not close $resource", e)
        }
    }

    /** Saves the stream's start as a playable file beside the log, for debugging black screens. */
    private fun sample(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        sample.append(open = ::openSample) {
            val bytes = ByteArray(info.size)
            buffer.position(info.offset)
            buffer.get(bytes)
            bytes
        }
    }

    private fun openSample(): FileOutputStream? {
        val dir = context.getExternalFilesDir(null)
        if (dir == null || !Logging.on(context)) return null
        val name = SAMPLE_PREFIX + SimpleDateFormat("HHmmss", Locale.ROOT).format(Date()) +
            if (codec?.name?.contains("hevc") == true) ".hevc" else ".h264"
        val old = dir.listFiles { _, n -> n.startsWith(SAMPLE_PREFIX) }
        if (old != null && old.size >= KEPT_SAMPLES) {
            old.sortBy { it.lastModified() }
            for (i in 0..old.size - KEPT_SAMPLES) old[i].delete()
        }
        return FileOutputStream(File(dir, name))
    }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(c: MediaCodec, index: Int) {}

        override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            val callbackAt = System.nanoTime()
            try {
                // Retiring still returns every output index so EGL can finish its last swap.
                consumeEncoderOutput(
                    active = { c === codec && !stopping.get() },
                    release = { c.releaseOutputBuffer(index, false) },
                ) {
                    lastOutput = SystemClock.uptimeMillis()
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!config && info.size > 0) {
                        stats.encoded(lastOutput)
                        stats.stages.output(info.presentationTimeUs, callbackAt)
                    }
                    val keyframe = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    if (keyframe) Log.i(TAG, "Keyframe of ${info.size} bytes")
                    if (info.size > 0 && sample.active) {
                        c.getOutputBuffer(index)?.let { sample(it, info) }
                    }
                    if (info.size > 0 && !stopping.get() && c === codec) {
                        c.getOutputBuffer(index)?.let {
                            Native.pushFrame(
                                session, generation, it, info.offset, info.size, keyframe,
                                config,
                            )
                        }
                    }
                }
            } catch (ignored: IllegalStateException) {
            } finally {
                stats.stages.handled(System.nanoTime() - callbackAt)
            }
        }

        override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
            if (c !== codec || stopping.get()) return
            Log.e(TAG, "Encoder error", e)
            onError.run()
        }

        override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {
            Log.i(TAG, "Encoder output $format")
        }
    }
}
