package io.github.cfraz89.slipstream

import java.nio.ByteBuffer

/** The Rust core. JNI symbols bind to these names and signatures. */
object Native {
    init {
        System.loadLibrary("slipstream_android")
    }

    /** Called from the core's threads; none may block for long. */
    interface Callbacks {
        /** Called before the device authenticates. */
        fun identified(
            name: String, model: String?, manufacturer: String?, vehicle: String?, firmware: String?,
            hardware: String?,
        )

        fun joinWifi(ssid: String, passphrase: String?, bssid: String?)

        /** The Android key [codes] its controls can send; none for a touchscreen alone. */
        fun controls(codes: IntArray)

        /** Whether the device can play the phone's sound. */
        fun takesSound(takes: Boolean)

        /** Capture the phone's media audio in this format, answering through [audioCaptureReady]. */
        fun startAudio(sampleRate: Int, channels: Int)

        fun stopAudio()

        /** Play or pause whichever app has the media keys. */
        fun playMedia(play: Boolean)

        /** [dpi] is 0 when the device doesn't report its size. */
        fun startVideo(
            width: Int, height: Int, fps: Int, viewX: Int, viewY: Int, viewWidth: Int,
            viewHeight: Int, hevc: Boolean, dpi: Float,
        )

        /** The accessory's initial reading, if supplied, then changes while streaming. */
        fun nightMode(night: Boolean)

        /** Reported before startVideo, for the Android Auto service announcement. */
        fun rotaryController(detected: Boolean, padWidth: Int, padHeight: Int)

        fun relayProgress(stable: Boolean)

        fun screenReopened(request: Long, outcome: Int)

        fun requestKeyframe()

        /** [action]: 0 down, 1 up, 2 move. Panel pixels. */
        fun touch(action: Int, pointer: Int, x: Float, y: Float)

        /** Android key or internal dial/swipe code as defined in Input. */
        fun key(code: Int, down: Boolean)

        /** The device couldn't prove itself a CarPlay accessory. Called just before [ended]. */
        fun authenticationFailed()

        /** [error] is null for a clean end. */
        fun ended(error: String?)
    }

    /** Called from any core thread; must not block. */
    fun interface Reporter {
        /** [priority]: logcat levels, 7 for a panic. */
        fun report(priority: Int, target: String, message: String)
    }

    const val CODEC_AUTO = 0
    const val CODEC_H264 = 1
    const val CODEC_HEVC = 2

    @JvmStatic
    external fun init(homekitPath: String, reporter: Reporter?)

    /** Takes ownership of [iapFd]. */
    @JvmStatic
    external fun startSession(
        callbacks: Callbacks, iapFd: Int, name: String?, bluetoothAddress: String?, codec: Int,
    ): Long

    @JvmStatic
    external fun refreshProjection(handle: Long)

    @JvmStatic
    external fun reopenScreen(handle: Long, request: Long, full: Boolean)

    @JvmStatic
    external fun cancelScreenReopen(handle: Long, request: Long)

    @JvmStatic
    external fun bridgeSettings(handle: Long, threshold: Int, autoKit: Boolean, idle: Boolean)

    @JvmStatic
    external fun openVehicleMic(handle: Long, id: Int, speechOnly: Boolean): Boolean

    /** 20 ms of mono PCM, a short wait (zero), or an ended request (negative). */
    @JvmStatic
    external fun readVehicleMic(handle: Long, id: Int, pcm: ShortArray): Int

    @JvmStatic
    external fun closeVehicleMic(handle: Long, id: Int)

    @JvmStatic
    external fun stopSession(handle: Long)

    /** Null [iface] means the join failed, with [detail] the reason; else [detail] is the MAC. */
    @JvmStatic
    external fun wifiJoined(handle: Long, iface: String?, detail: String?)

    @JvmStatic
    external fun nowPlaying(
        handle: Long, title: String, artist: String, album: String, app: String,
        packageName: String, durationMs: Long, elapsedMs: Long, status: Int, artwork: ByteArray,
    )

    /** Whether the phone is playing anything the device's speakers should carry. */
    @JvmStatic
    external fun mediaPlaying(handle: Long, playing: Boolean)

    /** Where the user wants the phone's sound: the device until told. */
    @JvmStatic
    external fun soundOnPhone(handle: Long, onPhone: Boolean)

    @JvmStatic
    external fun audioCaptureReady(handle: Long, started: Boolean, reason: String?)

    @JvmStatic
    external fun pushAudio(handle: Long, samples: ShortArray, length: Int)

    @JvmStatic
    external fun startEncoder(handle: Long, generation: Long)

    /** A relay producer generation begins (false) or submits its first AA picture (true). */
    @JvmStatic
    external fun aaContentState(handle: Long, generation: Long, producer: Long, ready: Boolean)

    @JvmStatic
    external fun pushFrame(
        handle: Long, generation: Long, buffer: ByteBuffer, offset: Int, size: Int, keyframe: Boolean,
        codecConfig: Boolean,
    )
}
