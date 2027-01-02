package io.github.cfraz89.slipstream

import android.graphics.Rect
import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import android.os.Handler
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import io.github.cfraz89.slipstream.aa.AaNight
import io.github.cfraz89.slipstream.aa.AndroidAuto
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.roundToInt

/** One CarPlay session: implements the core's callbacks. */
class Session internal constructor(
    private val context: Context,
    private val handler: Handler,
    private val channel: IapChannel,
    private val wifi: AccessoryWifi,
    private val status: (Wording) -> Unit,
    private val streaming: (Boolean) -> Unit,
    private val projection: Projection = Projection(),
    private val listener: (Session) -> Unit,
) : Native.Callbacks {
    companion object {
        private const val TAG = "slipstream"
        /** Past the launcher's opening. */
        private const val FIRST_STILL_MS = 3_000L
        private const val STILL_INTERVAL_MS = 15_000L
        /** As offline stills are kept. */
        private const val STILL_SCALE = 0.5f
        /** The core's error when the stream's socket closes, whichever end closed it. */
        private const val SOCKET_CLOSED = "Screen socket closed by accessory"
        /** What Android gives apps for the phone's WiFi address. */
        private const val HIDDEN_MAC = "02:00:00:00:00:00"

        /** Set while video is up, for settings changes. */
        @Volatile var current: Session? = null
            private set
    }

    enum class VideoState { NOT_STARTED, STREAMING, ENDED }

    /** [startVideo]'s arguments, for rebuilding the stream. */
    private data class Video(
        val width: Int, val height: Int, val fps: Int, val viewX: Int, val viewY: Int,
        val viewWidth: Int, val viewHeight: Int, val hevc: Boolean, val dpi: Float,
    )

    private val socket get() = channel.socket
    @Volatile private var handle = 0L
    private var joining: AccessoryWifi.Result? = null
    private var video: Video? = null
    private var vehicleNight: Boolean? = null
    /** [video] as the stream was opened, after [VideoInsets]. */
    private var opened: Video? = null
    private var layout: Navbar.Layout? = null
    private var stream: ScreenStream? = null
    private var audioCapture: ShellAudioCapture? = null
    private val nowPlaying = VehicleNowPlaying(context, handler) { it.publish(handle) }
    private val playback = MediaPlayback(context, handler) { Native.mediaPlaying(handle, it) }
    private val settings = Profiles.global(context)
    private val manager = context.getSystemService(AudioManager::class.java)
    private val modeListener = AudioManager.OnModeChangedListener { sendBridgeSettings() }
    private var settingsRegistered = false
    private var modeRegistered = false
    private val settingsChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        sendSoundOutput()
        sendBridgeSettings()
    }

    internal val endReason get() = projection.reason
    private var generation = 0L
    var stable = false
        private set
    private var lastRefreshMs: Long? = null
    private val screenReconnect = ScreenReconnect()
    val reconnectRequested get() = endReason == Projection.End.RECONNECT
    val canRefresh get() = streamed && isAutoKit && projection.active

    fun requestReconnect(): Boolean {
        if (!canRefresh || current !== this || handle == 0L) return false
        if (manager.mode != AudioManager.MODE_NORMAL) {
            Log.i(TAG, "Reconnect deferred while phone audio is in use")
            return false
        }
        return when (val decision = screenReconnect.request(SystemClock.elapsedRealtime())) {
            ScreenReconnect.Decision.Busy -> false
            is ScreenReconnect.Decision.Full -> {
                Log.i(TAG, "Requesting projection transport recovery request=${decision.id}")
                Native.reopenScreen(handle, decision.id, true)
                true
            }
            is ScreenReconnect.Decision.Screen -> {
                Log.i(TAG, "Reopening screen within projection request=${decision.id}")
                Native.reopenScreen(handle, decision.id, false)
                true
            }
        }
    }

    override fun screenReopened(request: Long, outcome: Int) {
        val receivedAt = SystemClock.elapsedRealtime()
        handler.post {
            val result = ScreenReconnect.Outcome.entries.getOrNull(outcome) ?: return@post
            if (current === this && projection.active) {
                finishScreenReconnect(request, screenReconnect.effectiveOutcome(result, receivedAt, SystemClock.elapsedRealtime()))
            }
        }
    }

    private fun finishScreenReconnect(request: Long, outcome: ScreenReconnect.Outcome) {
        if (!screenReconnect.finish(request, outcome, SystemClock.elapsedRealtime())) return
        Log.i(TAG, "Screen recovery request=$request outcome=$outcome presentation=unknown")
        if (outcome == ScreenReconnect.Outcome.FULL_FALLBACK && manager.mode == AudioManager.MODE_NORMAL) {
            stop(Projection.End.RECONNECT)
        } else {
            // Publish audio admission before releasing a native recovery waiting for our answer.
            sendBridgeSettings()
            Native.cancelScreenReopen(handle, request)
            status(wording(R.string.status_in_use, SlipstreamService.name(socket.remoteDevice)))
        }
    }

    private val isAutoKit get() = SlipstreamService.name(socket.remoteDevice).startsWith("AutoKit", ignoreCase = true)

    fun refreshProjection() {
        val owner = handle
        if (current !== this || !canRefresh || owner == 0L) return
        val now = SystemClock.elapsedRealtime()
        if (lastRefreshMs?.let { now - it < 5_000L } == true) return
        lastRefreshMs = now
        Log.i(TAG, "Refresh A/V requested")
        AaNight.refresh()
        if (manager.mode == AudioManager.MODE_NORMAL) AndroidAuto.refreshVideo()
        Native.refreshProjection(owner)
    }

    private fun sendBridgeSettings() {
        val step = DevicePrefs.sensitivity(context, socket.remoteDevice.address).threshold
        Native.bridgeSettings(handle, step, isAutoKit, manager.mode == AudioManager.MODE_NORMAL)
    }
    @Volatile private var touch: Touch? = null
    @Volatile private var identity: DeviceIdentity? = null
    @Volatile var videoState = VideoState.NOT_STARTED
        private set
    val streamed get() = videoState != VideoState.NOT_STARTED
    /** The core's reason it ended; null if it finished cleanly. */
    @Volatile var error: String? = null
        private set
    /** The device ended the stream, as when it's switched off, rather than its WiFi dropping. */
    var closedByDevice = false
        private set
    /** The device failed CarPlay authentication, which another try won't change. */
    @Volatile var unauthenticated = false
        private set
    /** What went wrong, in the user's terms, where known. */
    @Volatile var failure: Wording? = null
        private set

    /** RFCOMM is relayed through a socket pair: the core needs a plain fd. */
    fun start(name: String?, address: String?, codec: Int) {
        val pair = ParcelFileDescriptor.createSocketPair()
        val ours = pair[0]
        pump("slipstream-iap-rx", channel.input, FileOutputStream(ours.fileDescriptor), ours)
        pump("slipstream-iap-tx", FileInputStream(ours.fileDescriptor), socket.outputStream, ours)
        handle = Native.startSession(this, pair[1].detachFd(), name, address, codec)
        if (handle == 0L) {
            ours.close()
            throw IOException("Could not open the native session")
        }
        settings.registerOnSharedPreferenceChangeListener(settingsChanged)
        settingsRegistered = true
        manager.addOnModeChangedListener(context.mainExecutor, modeListener)
        modeRegistered = true
        sendBridgeSettings()
        sendSoundOutput()
    }

    private fun sendSoundOutput() =
        Native.soundOnPhone(handle, Devices.sound(context, socket.remoteDevice.address) == SoundOutput.PHONE)

    private fun pump(name: String, input: InputStream, out: OutputStream, ours: ParcelFileDescriptor) {
        val thread = Thread({
            val buf = ByteArray(4096)
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            } catch (ignored: IOException) {
            }
            Bluetooth.closeQuietly(socket)
            try {
                ours.close()
            } catch (ignored: IOException) {
            }
        }, name)
        thread.isDaemon = true
        thread.start()
    }

    internal fun stop(why: Projection.End = Projection.End.DISCONNECT) {
        if (projection.stop(why)) Native.stopSession(handle)
    }

    override fun identified(
        name: String, model: String?, manufacturer: String?, vehicle: String?, firmware: String?,
        hardware: String?,
    ) {
        if (!projection.active) return
        val bluetoothName = try {
            socket.remoteDevice.name
        } catch (e: SecurityException) {
            null
        }
        val device = DeviceIdentity(bluetoothName, name, model, manufacturer, vehicle, socket.remoteDevice.address)
        identity = device
        Schemes.identified(context, device)
        val address = socket.remoteDevice.address
        Devices.identified(
            context, address, bluetoothName ?: address, listOfNotNull(name, model, manufacturer, vehicle).joinToString(" "),
        )
        // Sentry's "device" is the phone.
        Reports.context(
            "connected_device",
            mapOf(
                "name" to name, "model" to model, "manufacturer" to manufacturer, "vehicle" to vehicle,
                "firmware" to firmware, "hardware" to hardware,
            ),
        )
    }

    override fun controls(codes: IntArray) {
        Schemes.declared(context, socket.remoteDevice.address, codes)
        Dash.readControls(context)
    }

    override fun takesSound(takes: Boolean) {
        if (!projection.active) return
        val address = socket.remoteDevice.address
        Devices.edit(context, address, address) { it.copy(takesSound = takes) }
    }

    /** After a mid-session profile switch. */
    fun profileChanged() {
        identity?.let { Schemes.identified(context, it) }
        layoutChanged()
    }

    override fun joinWifi(ssid: String, passphrase: String?, bssid: String?) {
        val details = WifiDetails(ssid, passphrase)
        val saved = SavedWifi(context)
        val address = socket.remoteDevice.address
        val result = object : AccessoryWifi.Result {
            override fun joined(iface: String, mac: String?) {
                if (joining !== this || !projection.advance(Projection.Phase.AIRPLAY)) return
                status(wording(R.string.status_starting_stream))
                // Some devices stream to the placeholder; others hang up, the CFMOTO doing either.
                if (mac == null) failure = wording(R.string.no_wifi_address)
                Native.wifiJoined(handle, iface, mac ?: HIDDEN_MAC)
                ServerStarter.wifiAvailable(context)
                // An early join is only ever the phone's main network.
                if (wifi.primary) saved.save(address, details)
            }

            override fun failed(reason: String) {
                if (joining !== this || projection.phase != Projection.Phase.JOINING) return
                val text = wording(R.string.status_not_joined, ssid)
                status(text)
                failure = text
                Native.wifiJoined(handle, null, reason)
                saved.forget(address)
            }

            override fun lost() {
                if (joining === this) stop(Projection.End.TRANSPORT)
            }
        }
        handler.post {
            if (!projection.advance(Projection.Phase.JOINING)) return@post
            status(wording(R.string.status_joining, ssid))
            joining = result
            wifi.join(details, bssid, result)
        }
    }

    override fun startAudio(sampleRate: Int, channels: Int) {
        val posted = handler.post {
            if (!projection.active) return@post
            if (audioCapture?.running == true) return@post
            audioCapture?.stop()
            val capture = ShellAudioCapture(handle, sampleRate, channels)
            val error = capture.start()
            audioCapture = capture.takeIf { error == null }
            Native.audioCaptureReady(handle, error == null, error)
        }
        if (!posted) Native.audioCaptureReady(handle, false, "Session handler is no longer available")
    }

    override fun stopAudio() {
        val release = Runnable {
            if (!projection.active) return@Runnable
            audioCapture?.release()
            audioCapture = null
        }
        if (!handler.post(release)) release.run()
    }

    override fun playMedia(play: Boolean) {
        if (projection.active) playback.press(play)
    }

    @Volatile var hasRotary = false
        private set

    @Volatile var navigationPad: Pair<Int, Int>? = null
        private set

    override fun rotaryController(detected: Boolean, padWidth: Int, padHeight: Int) {
        hasRotary = detected
        navigationPad = if (padWidth > 0 && padHeight > 0) padWidth to padHeight else null
        Log.i(TAG, "Accessory rotary controller detected=$detected navigationPad=$navigationPad")
    }

    override fun nightMode(night: Boolean) {
        // The initial callback precedes startVideo on this handler.
        handler.post {
            if (!projection.active) return@post
            vehicleNight = night
            if (current === this) AaNight.vehicle(night)
        }
    }

    override fun startVideo(
        width: Int, height: Int, fps: Int, viewX: Int, viewY: Int, viewWidth: Int,
        viewHeight: Int, hevc: Boolean, dpi: Float,
    ) {
        Log.i(TAG, "Encoding at ${width}x$height, ${dpi.roundToInt()} dpi")
        Reports.context(
            "display",
            mapOf(
                "width" to width, "height" to height, "fps" to fps, "view_x" to viewX, "view_y" to viewY,
                "view_width" to viewWidth, "view_height" to viewHeight, "hevc" to hevc, "dpi" to dpi,
            ),
        )
        val v = Video(width, height, fps, viewX, viewY, viewWidth, viewHeight, hevc, dpi)
        handler.post {
            if (!projection.advance(Projection.Phase.ENCODING)) return@post
            video = v
            current = this
            AaNight.vehicle(vehicleNight)
            playback.start()
            open(v)
            if (isAutoKit) nowPlaying.start()
        }
    }

    override fun relayProgress(stable: Boolean) {
        handler.post {
            if (current !== this) return@post
            val next = if (stable) Projection.Phase.STABLE else Projection.Phase.RELAYING
            if (!projection.advance(next)) return@post
            Log.i(TAG, "projection phase=$next generation=$generation presentation=unknown")
            if (stable) {
                this.stable = true
            } else {
                videoState = VideoState.STREAMING
                status(wording(R.string.status_in_use, SlipstreamService.name(socket.remoteDevice)))
                streaming(true)
            }
        }
    }

    /** [v] with the view the user's [VideoInsets] leave, if any. */
    private fun overridden(v: Video): Video {
        val i = VideoInsets.current(context) ?: return v
        val width = v.width - i.left - i.right
        val height = v.height - i.top - i.bottom
        if (width <= 0 || height <= 0) {
            Log.w(TAG, "Video insets $i leave nothing of ${v.width}x${v.height}; ignoring them")
            return v
        }
        return v.copy(viewX = i.left, viewY = i.top, viewWidth = width, viewHeight = height)
    }

    private fun open(raw: Video) {
        val v = overridden(raw)
        if (v != raw) {
            Log.i(TAG, "Video insets override the view: (${v.viewX},${v.viewY}) ${v.viewWidth}x${v.viewHeight}")
        }
        opened = v
        // For previews at its size.
        val address = socket.remoteDevice.address
        Devices.streamed(context, address, address, v.viewWidth, v.viewHeight)
        handler.removeCallbacks(still)
        handler.postDelayed(still, FIRST_STILL_MS)
        val l = barLayout(v)
        layout = l
        touch = touchFor(l)
        val owner = ++generation
        val s = ScreenStream(context, handle, owner) {
            handler.post {
                if (generation == owner && current === this) stop(Projection.End.ENCODER)
            }
        }
        stream = s
        try {
            s.start(v.width, v.height, v.fps, l, v.hevc)
        } catch (e: IOException) {
            Log.e(TAG, "Could not start the screen stream", e)
            stop(Projection.End.ENCODER)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Could not start the screen stream", e)
            stop(Projection.End.ENCODER)
        }
    }

    private fun barLayout(v: Video) =
        Navbar.layout(context, Rect(v.viewX, v.viewY, v.viewX + v.viewWidth, v.viewY + v.viewHeight))

    private fun touchFor(layout: Navbar.Layout): Touch {
        val d = layout.display
        val display = DeviceDisplay.touch(d.left, d.top, d.width(), d.height()) { current === this && projection.active }
        if (DeviceDisplay.barsInDisplay || layout.bars.isEmpty()) return display
        val strips = layout.bars.associate { it.kind to Navbar.strip(context, it) }
        // A pointer stays with whichever it went down on, null for the display.
        val on = arrayOfNulls<Navbar.Kind>(16)
        return Touch { action, pointer, x, y ->
            val slot = Math.floorMod(pointer, on.size)
            if (action == Touch.DOWN) on[slot] = strips.entries.firstOrNull { it.value.contains(x.toInt(), y.toInt()) }?.key
            val bar = on[slot]
            if (bar != null) stream?.touchBar(bar, action, pointer, x, y) == true else display.touch(action, pointer, x, y)
        }
    }

    internal fun openVehicleMic(id: Int): Long {
        if (!projection.active || current !== this || manager.mode != AudioManager.MODE_NORMAL) return 0L
        val selected = DevicePrefs.vehicleMic(context, socket.remoteDevice.address)
        val owner = handle
        Log.i(TAG, "Vehicle mic request id=$id mode=$selected")
        if (selected == VehicleMicMode.OFF || owner == 0L) return 0L
        return if (Native.openVehicleMic(owner, id, selected == VehicleMicMode.SPEECH)) owner else 0L
    }

    internal fun micSettingChanged(address: String) {
        if (current === this && address.equals(socket.remoteDevice.address, ignoreCase = true)) {
            AndroidAuto.micSettingChanged()
        }
    }

    /** Queued choices can be superseded while a previous connection is closing. */
    fun aaSettingsChanged(address: String) {
        handler.post {
            if (current !== this || !address.equals(socket.remoteDevice.address, ignoreCase = true)) return@post
            if (SlipstreamMode.isOn(context)) return@post
            val mode = DevicePrefs.resolvedAaControls(context, address, hasRotary)
            val vehicleType = DevicePrefs.resolvedAaVehicleType(context, address)
            if (AndroidAuto.needsResolution(DevicePrefs.aaResolution(context, address)) ||
                AndroidAuto.needsControls(mode, vehicleType)
            ) {
                stream?.reopen()
            }
        }
    }

    /** Rebuilds the stream if the view or the bar's layout changes, since they resize the display. */
    fun layoutChanged() {
        handler.post {
            if (!projection.active) return@post
            val raw = video ?: return@post
            val v = overridden(raw)
            val l = barLayout(v)
            if (v == opened && l == layout) {
                touch = touchFor(l)
                stream?.redrawBars()
                stream?.reopen()
                return@post
            }
            stream?.stop()
            stream = null
            open(raw)
        }
    }

    fun barsChanged() {
        handler.post {
            if (!projection.active) return@post
            val raw = video ?: return@post
            val v = overridden(raw)
            val l = barLayout(v)
            if (v == opened && l == layout) {
                touch = touchFor(l)
                stream?.redrawBars()
                return@post
            }
            stream?.stop()
            stream = null
            open(raw)
        }
    }

    /** Keeps the profile's preview still current from the device's screen. */
    private val still = object : Runnable {
        override fun run() {
            val v = opened ?: return
            val key = DisplayStills.key(context, Profiles.currentId(context), v.viewWidth to v.viewHeight)
            stream?.captureScreen(STILL_SCALE) { DisplayStills.live(context, key, it) }
            handler.postDelayed(this, STILL_INTERVAL_MS)
        }
    }

    override fun requestKeyframe() {
        if (projection.active) stream?.requestKeyframe()
    }

    override fun touch(action: Int, pointer: Int, x: Float, y: Float) {
        if (current !== this || !projection.active) return
        val from = SystemClock.uptimeMillis()
        val delivered = touch?.touch(action, pointer, x, y) == true
        stream?.stats?.touch(action, delivered, from, SystemClock.uptimeMillis())
    }

    override fun key(code: Int, down: Boolean) {
        if (current === this && projection.active) DeviceDisplay.switchgear(context, code, down) { current === this && projection.active }
    }

    override fun authenticationFailed() {
        unauthenticated = true
    }

    private val startedAt = SystemClock.elapsedRealtime()

    override fun ended(error: String?) {
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        Log.i(TAG, "AutoKit elapsedMs=$elapsed streamed=$streamed wifiConnected=${wifi.connected} shizuku=${ShizukuAccess.state}")
        Log.i(TAG, "Session ended" + if (error == null) "" else ": $error")
        val cleanup = Runnable {
            if (!projection.finish()) return@Runnable
            this.error = error
            if (streamed) videoState = VideoState.ENDED
            streaming(false)
            status(wording(R.string.status_ended))
            if (settingsRegistered) {
                settingsRegistered = false
                settings.unregisterOnSharedPreferenceChangeListener(settingsChanged)
            }
            if (modeRegistered) {
                modeRegistered = false
                manager.removeOnModeChangedListener(modeListener)
            }
            nowPlaying.stop()
            playback.stop()
            audioCapture?.stop()
            audioCapture = null
            handler.removeCallbacks(still)
            video = null
            opened = null
            stream?.stop()
            stream = null
            if (current === this) {
                current = null
                AaNight.vehicle(null)
            }
            touch = null
            closedByDevice = error == SOCKET_CLOSED && wifi.connected
            joining?.let(wifi::leave)
            Bluetooth.closeQuietly(socket)
            listener(this)
        }
        // The service's thread may already have quit.
        if (!handler.post(cleanup)) cleanup.run()
    }
}
