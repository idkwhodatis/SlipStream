// Adapted from OpenCfMoto and headunit-revived (AGPL-3.0): aap/AapTransport.kt, aap/AapControl.kt,
// aap/AapMessageHandlerType.kt, protocol/messages/ServiceDiscoveryResponse.kt, aa/AaInput.kt.
package io.github.cfraz89.slipstream.aa

import android.view.KeyEvent
import android.os.Handler
import android.os.SystemClock
import io.github.cfraz89.slipstream.Action
import io.github.cfraz89.slipstream.ActionEdges
import io.github.cfraz89.slipstream.KeyEdges
import io.github.cfraz89.slipstream.Presses
import android.util.SparseIntArray
import io.github.cfraz89.slipstream.aa.proto.Common
import io.github.cfraz89.slipstream.aa.proto.Control
import io.github.cfraz89.slipstream.aa.proto.Input
import io.github.cfraz89.slipstream.aa.proto.Media
import io.github.cfraz89.slipstream.aa.proto.Sensors
import io.github.cfraz89.slipstream.aa.proto.Control.Service.MediaSinkService.VideoConfiguration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The coded frame requested from Android Auto; the picture is its centre inside the margins. */
class AaGeometry(val picture: AaPicture, val density: Int, val navigationPad: Pair<Int, Int>? = null) {
    val resolution get() = picture.codecResolution
    val frameWidth get() = picture.frameWidth
    val frameHeight get() = picture.frameHeight
    val marginWidth get() = frameWidth - picture.width
    val marginHeight get() = frameHeight - picture.height
}

/**
 * One Android Auto connection with Slipstream as the head unit. Offers audio and a microphone,
 * which AA requires, but audio actually plays on the phone.
 */
class AaSession(
    private val link: AapLink,
    private val decoder: VideoDecoder,
    val geometry: AaGeometry,
    val controls: AaControls,
    keyHandler: Handler,
    openVehicleMic: (Int) -> Long,
    private val watchNight: ((Boolean) -> Unit) -> Runnable,
    /** Asked through each silence before the version reply; false gives up. */
    private val onSilent: (silentMs: Long) -> Boolean,
    private val vehicleType: AaVehicleType = AaVehicleType.MOTORCYCLE,
    private val onPhoneKey: (Int, Boolean) -> Unit = { _, _ -> },
    private val hierarchyKeys: Set<Int> = emptySet(),
    /** Whether the handshake completed. */
    private val onEnded: (handshook: Boolean) -> Unit,
) {
    // Independent press timers, but the wire receiver has only one hold per keycode.
    // Relative detents have no keycode and retain every down step.
    private val edges = ActionEdges(key = { AaInputs.keyCode(controls, it) ?: it }, emit = ::perform)
    val presses = Presses(keyHandler, edges)
    internal val remotePresses = Presses(keyHandler, edges)
    private data class RawOwner(val code: Int, val remote: Boolean)
    private val raw = KeyEdges<Int> { code, down -> AaInputs.button(code, down, hierarchyKeys)?.let { sendControl(it) } }

    private val sessionIds = SparseIntArray()
    private var stopNight: Runnable? = null
    @Volatile private var running = false
    @Volatile var handshook = false
        private set

    internal val microphone = AaMicrophone(keyHandler, openVehicleMic) { running && handshook && link.sendEncrypted(it) }

    private val retirement = AaSessionRetirement()

    /** Open until the handshake completes or the session ends. */
    private val handshake = CountDownLatch(1)

    fun awaitHandshake(timeoutMs: Long) {
        handshake.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    /** In press order, with last positions. */
    private val pointers = LinkedHashMap<Int, Pair<Int, Int>>()

    fun start() {
        running = true
        decoder.onNeedKeyframe = ::refocus
        decoder.onFailure = { if (running) link.close() }
        Thread({
            // Always ends, or the dialler waits on this session forever.
            try {
                val since = SystemClock.elapsedRealtime()
                if (link.handshake { running && onSilent(SystemClock.elapsedRealtime() - since) }) {
                    handshook = true
                    handshake.countDown()
                    link.onQuiet = { running && link.sendEncrypted(ping()) }
                    while (running) {
                        val message = link.read() ?: break
                        try {
                            handle(message)
                        } catch (e: Exception) {
                            AaLog.e("Couldn't handle a message on channel ${message.channel}", e)
                        }
                    }
                }
            } catch (e: Exception) {
                AaLog.e("Session failed", e)
            } finally {
                try {
                    end()
                } catch (e: Exception) {
                    // Keep the owner intact: close() can report the same unconfirmed retirement.
                    AaLog.e("Android Auto retirement failed; refusing replacement", e)
                }
            }
        }, "slipstream-aa").start()
    }

    fun stop() {
        if (running && handshook) {
            // A stalled PCM writer can own the link monitor. Keep the goodbye grace period bounded.
            Thread({ link.sendEncrypted(byebye()) }, "slipstream-aa-goodbye").start()
            SystemClock.sleep(150)
        }
        end()
    }

    private fun end() {
        // A send can hold either the input or the microphone lock.
        link.close()
        finishSession()
    }

    @Synchronized
    private fun finishSession() = retirement.retire {
        running = false
        // The CarPlay relay may stay alive and draw its held picture during this AA-only end.
        // Close the decoder input before other teardown, without waiting on its GL thread.
        retireAaResources(
            { decoder.closeInput() },
            { microphone.detach() },
            { try { stopNight?.run() } finally { stopNight = null } },
            { handshake.countDown() },
            { decoder.stop() },
        )
        AaLog.i("Session ended")
        onEnded(handshook)
    }

    private fun send(message: AapMessage): Boolean = running && handshook && link.sendEncrypted(message)

    internal fun videoProgress() = decoder.progress()

    internal fun refreshVideo() {
        AaLog.i("Requesting Android Auto video refresh")
        refocus()
    }

    /** Toggling video focus makes Android Auto send a keyframe. */
    private val refocusing = java.util.concurrent.atomic.AtomicBoolean()

    private fun refocus() {
        if (!running || !handshook || !refocusing.compareAndSet(false, true)) return
        if (!send(videoFocus(gain = false, unsolicited = false))) {
            refocusing.set(false)
            return
        }
        Thread {
            SystemClock.sleep(100)
            send(videoFocus(gain = true, unsolicited = true))
            SystemClock.sleep(400)
            refocusing.set(false)
        }.start()
    }

    private fun handle(message: AapMessage) {
        val type = message.type
        if (message.channel == Channel.VIDEO && decoder.process(message)) {
            if (message.isMediaStart) {
                send(mediaAck(message.channel, sessionIds.get(message.channel)))
            }
            return
        }
        // Acked so the window never fills, then dropped.
        if (Channel.isAudio(message.channel) && message.isMediaStart) {
            send(mediaAck(message.channel, sessionIds.get(message.channel)))
            return
        }
        if (message.isContinuation || type == AapMessage.UNTYPED) return
        if (type == Control.ControlMsgType.MESSAGE_CHANNEL_OPEN_REQUEST_VALUE) {
            send(
                AapMessage(
                    message.channel, Control.ControlMsgType.MESSAGE_CHANNEL_OPEN_RESPONSE_VALUE,
                    Control.ChannelOpenResponse.newBuilder().setStatus(Common.MessageStatus.STATUS_SUCCESS).build(),
                ),
            )
            if (message.channel == Channel.SENSOR) {
                send(drivingStatus(Sensors.SensorBatch.DrivingStatusData.Status.UNRESTRICTED))
            }
            return
        }
        when (message.channel) {
            Channel.CONTROL -> control(message)
            Channel.SENSOR -> sensor(message)
            Channel.INPUT -> if (type == Input.MsgType.BINDINGREQUEST_VALUE) {
                val requested = runCatching { message.parse(Input.KeyBindingRequest.newBuilder()).build().keycodesList }.getOrNull()
                if (requested != null) {
                    AaLog.i(
                        "Input binding rotary=${AaInputs.ROTARY in requested} back=${4 in requested} " +
                            "voice=${84 in requested} arrows=${(19..23).all { it in requested }} " +
                            "hierarchy=${hierarchyKeys.filter { it in requested }}",
                    )
                }
                send(
                    AapMessage(
                        message.channel, Input.MsgType.BINDINGRESPONSE_VALUE,
                        Input.BindingResponse.newBuilder().setStatus(Common.MessageStatus.STATUS_SUCCESS).build(),
                    ),
                )
            }
            else -> if (message.channel == Channel.VIDEO || message.channel == Channel.MIC || Channel.isAudio(message.channel)) {
                media(message)
            }
        }
    }

    private fun control(message: AapMessage) {
        when (message.type) {
            Control.ControlMsgType.MESSAGE_SERVICE_DISCOVERY_REQUEST_VALUE -> {
                val request = message.parse(Control.ServiceDiscoveryRequest.newBuilder()).build()
                AaLog.i("Service discovery from ${request.phoneName}")
                send(discovery())
            }
            Control.ControlMsgType.MESSAGE_PING_REQUEST_VALUE -> send(
                AapMessage(
                    message.channel, Control.ControlMsgType.MESSAGE_PING_RESPONSE_VALUE,
                    Control.PingResponse.newBuilder().setTimestamp(System.nanoTime()).build(),
                ),
            )
            Control.ControlMsgType.MESSAGE_NAV_FOCUS_REQUEST_VALUE -> send(
                AapMessage(
                    message.channel, Control.ControlMsgType.MESSAGE_NAV_FOCUS_NOTIFICATION_VALUE,
                    Control.NavFocusNotification.newBuilder().setFocusType(Control.NavFocusType.NAV_FOCUS_PROJECTED).build(),
                ),
            )
            Control.ControlMsgType.MESSAGE_BYEBYE_REQUEST_VALUE -> {
                AaLog.i("Android Auto said goodbye")
                send(
                    AapMessage(
                        message.channel, Control.ControlMsgType.MESSAGE_BYEBYE_RESPONSE_VALUE,
                        Control.ByeByeResponse.newBuilder().build(),
                    ),
                )
                end()
            }
            Control.ControlMsgType.MESSAGE_BYEBYE_RESPONSE_VALUE -> end()
            Control.ControlMsgType.MESSAGE_VOICE_SESSION_NOTIFICATION_VALUE -> {
                val status = message.parse(Control.VoiceSessionNotification.newBuilder()).build().status
                AaLog.i("Voice session $status")
                when (status) {
                    Control.VoiceSessionNotification.Status.START -> microphone.voiceKey()
                    Control.VoiceSessionNotification.Status.END -> microphone.cancel("voice-end", notify = false)
                    else -> Unit
                }
            }
            Control.ControlMsgType.MESSAGE_AUDIO_FOCUS_REQUEST_VALUE -> {
                // Always granted; the phone plays it regardless.
                val request = message.parse(Control.AudioFocusRequestNotification.newBuilder()).build()
                AaLog.i("Audio focus ${request.request}")
                val state = when (request.request) {
                    Control.AudioFocusRequestNotification.AudioFocusRequestType.GAIN ->
                        Control.AudioFocusNotification.AudioFocusStateType.STATE_GAIN
                    Control.AudioFocusRequestNotification.AudioFocusRequestType.GAIN_TRANSIENT ->
                        Control.AudioFocusNotification.AudioFocusStateType.STATE_GAIN_TRANSIENT
                    Control.AudioFocusRequestNotification.AudioFocusRequestType.GAIN_TRANSIENT_MAY_DUCK ->
                        Control.AudioFocusNotification.AudioFocusStateType.STATE_GAIN_TRANSIENT_GUIDANCE_ONLY
                    else -> Control.AudioFocusNotification.AudioFocusStateType.STATE_LOSS
                }
                send(
                    AapMessage(
                        message.channel, Control.ControlMsgType.MESSAGE_AUDIO_FOCUS_NOTIFICATION_VALUE,
                        Control.AudioFocusNotification.newBuilder().setFocusState(state).build(),
                    ),
                )
            }
        }
    }

    @Synchronized
    private fun sensor(message: AapMessage) {
        if (!running || message.type != Sensors.SensorsMsgType.SENSOR_STARTREQUEST_VALUE) return
        val request = message.parse(Sensors.SensorRequest.newBuilder()).build()
        send(
            AapMessage(
                message.channel, Sensors.SensorsMsgType.SENSOR_STARTRESPONSE_VALUE,
                Sensors.SensorResponse.newBuilder().setStatus(Common.MessageStatus.STATUS_SUCCESS).build(),
            ),
        )
        if (request.type == Sensors.SensorType.NIGHT) {
            stopNight?.run()
            stopNight = watchNight { night ->
                val sent = send(nightMode(night))
                AaLog.i("Night mode: $night sent=$sent")
            }
        }
    }

    private fun media(message: AapMessage) {
        if (message.channel == Channel.MIC && microphone.handle(message)) return
        when (message.type) {
            Media.MsgType.MEDIA_MESSAGE_SETUP_VALUE -> {
                send(
                    AapMessage(
                        message.channel, Media.MsgType.MEDIA_MESSAGE_CONFIG_VALUE,
                        Media.Config.newBuilder()
                            .setStatus(Media.Config.ConfigStatus.STATUS_READY)
                            .setMaxUnacked(if (message.channel == Channel.VIDEO) 12 else 16)
                            .addConfigurationIndices(0)
                            .build(),
                    ),
                )
                // The encoder's surface is always ready.
                if (message.channel == Channel.VIDEO) send(videoFocus(gain = true, unsolicited = true))
            }
            Media.MsgType.MEDIA_MESSAGE_START_VALUE -> {
                val start = message.parse(Media.Start.newBuilder()).build()
                sessionIds.put(message.channel, start.sessionId)
            }
            Media.MsgType.MEDIA_MESSAGE_VIDEO_FOCUS_REQUEST_VALUE -> {
                val request = message.parse(Media.VideoFocusRequestNotification.newBuilder()).build()
                when (request.mode) {
                    // Android Auto's Exit.
                    Media.VideoFocusMode.VIDEO_FOCUS_NATIVE -> {
                        AaLog.i("Android Auto exited")
                        stop()
                    }
                    Media.VideoFocusMode.VIDEO_FOCUS_PROJECTED -> send(videoFocus(gain = true, unsolicited = false))
                    else -> {}
                }
            }
        }
    }

    private fun discovery(): AapMessage {
        val pcm16k = Media.AudioConfiguration.newBuilder()
            .setSampleRate(16000).setNumberOfBits(16).setNumberOfChannels(1).build()
        val inputSource = AaInputs.source(controls, geometry, hierarchyKeys)
        AaLog.i(
            "Input capability mode=$controls touchscreen=${inputSource.hasTouchscreen()} " +
                "touchpad=${inputSource.hasTouchpad()} vehicleType=$vehicleType hierarchy=$hierarchyKeys",
        )
        val services = listOf(
            Control.Service.newBuilder().setId(Channel.SENSOR).setSensorSourceService(
                Control.Service.SensorSourceService.newBuilder()
                    .addSensors(Control.Service.SensorSourceService.Sensor.newBuilder().setType(Sensors.SensorType.DRIVING_STATUS))
                    .addSensors(Control.Service.SensorSourceService.Sensor.newBuilder().setType(Sensors.SensorType.NIGHT)),
            ).build(),
            Control.Service.newBuilder().setId(Channel.VIDEO).setMediaSinkService(
                Control.Service.MediaSinkService.newBuilder()
                    .setAvailableType(Media.MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP)
                    .setAudioType(Media.AudioStreamType.NONE)
                    .setAvailableWhileInCall(true)
                    .addVideoConfigs(
                        VideoConfiguration.newBuilder()
                            .setCodecResolution(geometry.resolution)
                            .setFrameRate(VideoConfiguration.VideoFrameRateType._30)
                            .setMarginWidth(geometry.marginWidth)
                            .setMarginHeight(geometry.marginHeight)
                            .setDensity(geometry.density)
                            .setVideoCodecType(Media.MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP),
                    ),
            ).build(),
            Control.Service.newBuilder().setId(Channel.INPUT).setInputSourceService(
                inputSource,
            ).build(),
            // Android Auto drops a head unit with no audio sink or microphone.
            Control.Service.newBuilder().setId(Channel.AUDIO2).setMediaSinkService(
                Control.Service.MediaSinkService.newBuilder()
                    .setAvailableType(Media.MediaCodecType.MEDIA_CODEC_AUDIO_PCM)
                    .setAudioType(Media.AudioStreamType.SYSTEM)
                    .addAudioConfigs(pcm16k),
            ).build(),
            Control.Service.newBuilder().setId(Channel.MIC).setMediaSourceService(
                Control.Service.MediaSourceService.newBuilder()
                    .setType(Media.MediaCodecType.MEDIA_CODEC_AUDIO_PCM)
                    .setAudioConfig(pcm16k),
            ).build(),
        )
        val info = Common.HeadUnitInfo.newBuilder()
            .setMake("Slipstream").setModel("Slipstream").setYear("2026").setVehicleId("slipstream")
            .setHeadUnitMake("Slipstream").setHeadUnitModel("Slipstream")
            .setHeadUnitSoftwareBuild("1").setHeadUnitSoftwareVersion("1")
            .setVehicleType(vehicleType.wireValue)
            .build()
        return AapMessage(
            Channel.CONTROL, Control.ControlMsgType.MESSAGE_SERVICE_DISCOVERY_RESPONSE_VALUE,
            Control.ServiceDiscoveryResponse.newBuilder()
                .addAllServices(services)
                .setMake(info.make).setModel(info.model).setYear(info.year).setVehicleId(info.vehicleId)
                .setDriverPosition(Control.DriverPosition.DRIVER_POSITION_LEFT)
                .setHeadUnitMake(info.headUnitMake).setHeadUnitModel(info.headUnitModel)
                .setHeadUnitSoftwareBuild(info.headUnitSoftwareBuild)
                .setHeadUnitSoftwareVersion(info.headUnitSoftwareVersion)
                .setCanPlayNativeMediaDuringVr(false)
                .setHideProjectedClock(false)
                .setDisplayName("Slipstream")
                .setHeadunitInfo(info)
                .build(),
        )
    }

    fun key(code: Int, down: Boolean, remote: Boolean = false) {
        if (!running || !handshook || !AaInputs.supports(code, hierarchyKeys)) return
        // Raw keys may be aliases of an existing mapped action (e.g. SEARCH and VOICE).
        val alias = Action.entries.firstOrNull { AaInputs.keyCode(controls, it) == code }
        val owner = RawOwner(code, remote)
        if (alias != null) edges.press(owner, alias, down)
        else raw.press(owner, code, down)
    }

    private fun perform(action: Action, down: Boolean) {
        if (!running || !handshook) return
        val report = AaInputs.report(controls, action, down, hierarchyKeys)
        if (report != null) sendControl(report)
        else action.key?.takeIf { it !in AaInputs.keys && it !in AaInputs.hierarchyKeys }?.let { onPhoneKey(it, down) }
    }

    private var navDiagnostics = 100

    private fun sendControl(report: Input.InputReport.Builder) {
        val key = report.keyEvent.keysList.firstOrNull()
        if (key?.keycode == KeyEvent.KEYCODE_SEARCH && key.down) microphone.voiceKey()
        val sent = running && handshook && link.sendEncrypted(input(report))
        val code = key?.keycode ?: -1
        val navigation = report.hasRelativeEvent() || code in 19..23 || code in 85..88 ||
            code in 126..127 || code in AaInputs.hierarchyKeys
        if (navDiagnostics > 0 && navigation) {
            navDiagnostics--
            val relative = report.relativeEvent.dataList.firstOrNull()
            AaLog.i("Control mode=$controls key=${key?.keycode} down=${key?.down} rotary=${relative?.delta} sent=$sent")
        }
        if (key == null) return
        if (key.keycode == KeyEvent.KEYCODE_BACK || key.keycode == KeyEvent.KEYCODE_SEARCH) {
            AaLog.i("Control key=${key.keycode} down=${key.down} sent=$sent")
        }
    }

    /** In content pixels, excluding the margins. Every event carries all pointers, so Maps can pinch. */
    @Synchronized
    fun touch(action: Int, pointer: Int, x: Int, y: Int) {
        if (!running || !handshook || !controls.touch) return
        val pointerAction = when (action) {
            io.github.cfraz89.slipstream.Touch.DOWN, io.github.cfraz89.slipstream.Touch.MOVE -> {
                val isNew = !pointers.containsKey(pointer)
                pointers[pointer] = x to y
                when {
                    !isNew -> Input.TouchEvent.PointerAction.TOUCH_ACTION_MOVE
                    pointers.size == 1 -> Input.TouchEvent.PointerAction.TOUCH_ACTION_DOWN
                    else -> Input.TouchEvent.PointerAction.TOUCH_ACTION_POINTER_DOWN
                }
            }
            io.github.cfraz89.slipstream.Touch.UP -> {
                if (!pointers.containsKey(pointer)) return
                pointers[pointer] = x to y
                if (pointers.size == 1) {
                    Input.TouchEvent.PointerAction.TOUCH_ACTION_UP
                } else {
                    Input.TouchEvent.PointerAction.TOUCH_ACTION_POINTER_UP
                }
            }
            else -> return
        }
        val event = Input.TouchEvent.newBuilder()
            .setAction(pointerAction)
            .setActionIndex(pointers.keys.indexOf(pointer).coerceAtLeast(0))
        for ((id, pos) in pointers) {
            event.addPointerData(Input.TouchEvent.Pointer.newBuilder().setX(pos.first).setY(pos.second).setPointerId(id))
        }
        if (action == io.github.cfraz89.slipstream.Touch.UP) pointers.remove(pointer)
        send(input(Input.InputReport.newBuilder().setTouchEvent(event)))
    }

    /** Nanoseconds since boot; microseconds look stale to AA. */
    private fun input(report: Input.InputReport.Builder) = AapMessage(
        Channel.INPUT, Input.MsgType.EVENT_VALUE,
        report.setTimestamp(SystemClock.elapsedRealtimeNanos()).build(),
    )
}
