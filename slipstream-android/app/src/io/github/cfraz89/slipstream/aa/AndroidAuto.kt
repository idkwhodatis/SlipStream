package io.github.cfraz89.slipstream.aa

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.view.KeyEvent
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.cfraz89.slipstream.CapturedTouches
import io.github.cfraz89.slipstream.Touch
import io.github.cfraz89.slipstream.DevicePrefs
import io.github.cfraz89.slipstream.Input
import io.github.cfraz89.slipstream.Scheme
import io.github.cfraz89.slipstream.Schemes
import android.media.AudioManager
import io.github.cfraz89.slipstream.Session
import io.github.cfraz89.slipstream.Profiles
import io.github.cfraz89.slipstream.R
import io.github.cfraz89.slipstream.RelayInput
import io.github.cfraz89.slipstream.ScreenStream
import io.github.cfraz89.slipstream.Shell
import io.github.cfraz89.slipstream.shared
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Acts as the car to Android Auto's head unit server, decoding its video into the stream and
 * sending input back. The server must be started from AA's developer settings after each boot.
 */
object AndroidAuto {
    private const val PORT = 5277
    private const val CONNECT_TIMEOUT_MS = 800
    private const val RETRY_MS = 2_000L
    private const val HANDSHAKE_WAIT_MS = 3_000L
    /** In tries. */
    private const val LOG_EVERY = 15

    @Volatile private var projection: AaProjection? = null
    private val session get() = projection?.session
    private class Opened(val owner: AaProjection, val resources: AaOpenResources)
    private var opened: Opened? = null

    val active get() = projection != null

    fun needsResolution(choice: AaResolution) = projection?.needsResolution(choice) == true

    fun needsControls(mode: AaControls, vehicleType: AaVehicleType) =
        projection?.let { it.controls != mode || it.vehicleType != vehicleType } == true

    /** Showing Android Auto rather than a notice. */
    val streaming get() = session?.handshook == true

    const val PACKAGE = "com.google.android.projection.gearhead"

    fun settings(): Intent = Intent("$PACKAGE.SETTINGS").setPackage(PACKAGE)

    fun installed(context: Context) = try {
        // Blocking can disable it.
        context.packageManager.getPackageInfo(PACKAGE, PackageManager.MATCH_DISABLED_COMPONENTS)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    fun enabled(context: Context) = try {
        context.packageManager.getApplicationInfo(PACKAGE, 0).enabled
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    /**
     * From the socket table, else the last connection attempt. Never by connecting: an unused
     * connection jams the server until restarted.
     */
    fun serverFound(context: Context): Boolean? {
        Shell.listening(PORT)?.let { return it }
        val prefs = Profiles.global(context)
        return if (prefs.contains(SERVER_FOUND)) prefs.getBoolean(SERVER_FOUND, false) else null
    }

    /** No head unit server on the last attempt of a live session; for the phone remote. */
    var missing by shared { mutableStateOf(false) }
        private set

    private const val SERVER_FOUND = "aa_server_found"

    private fun found(context: Context, found: Boolean) {
        Profiles.global(context).edit().putBoolean(SERVER_FOUND, found).apply()
    }

    /** Reconnects whenever its session ends, until the returned Runnable runs. [crop] gets the picture's share of the frame. */
    @Synchronized
    fun open(
        context: Context, width: Int, height: Int, target: Surface,
        newInput: (Boolean) -> RelayInput?, crop: (Float, Float) -> Unit,
    ): Runnable {
        val choice = DevicePrefs.aaResolution(context)
        val app = context.applicationContext
        opened?.let { close(it.owner) }
        val vehicle = Session.current
        val detected = vehicle?.hasRotary == true
        val address = DevicePrefs.current(context)
        val controls = DevicePrefs.resolvedAaControls(context, address, detected)
        val vehicleType = DevicePrefs.resolvedAaVehicleType(context, address)
        AaLog.i("Controls=$controls rotaryDetected=$detected vehicleType=$vehicleType")
        val owner = AaProjection(
            width, height, choice, ScreenStream.density(context), controls, vehicle?.navigationPad, vehicleType,
        ) { id ->
            vehicle?.openVehicleMic(id) ?: 0L
        }
        val g = owner.geometry
        val picture = g.picture
        val resources = AaOpenResources()
        val attachment = Opened(owner, resources)
        opened = attachment
        return try {
            resources.opening {
                val wake = app.getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "slipstream:androidauto")
                resources.acquire(wake, { it.acquire() }, { if (it.isHeld) it.release() })
                resources.optional({
                    @Suppress("DEPRECATION")
                    val wifi = app.getSystemService(WifiManager::class.java)
                        .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "slipstream:androidauto")
                    resources.acquire(wifi, { it.acquire() }, { if (it.isHeld) it.release() })
                }, { AaLog.w("Optional Android Auto WiFi lock unavailable (${it.javaClass.simpleName}); continuing") })
                resources.defer {
                    try {
                        app.getSystemService(NotificationManager::class.java).cancel(STUCK_ID)
                    } catch (e: RuntimeException) {
                        AaLog.e("Couldn't clear the Android Auto notification", e)
                    } finally {
                        stuck = false
                        missing = false
                    }
                }
                resources.defer {
                    synchronized(surfaceLock) {
                        this.target = null
                        replaceInput = null
                        decoderTarget = false
                        noticeShown = false
                        noticeHeading = null
                    }
                }
                synchronized(surfaceLock) {
                    this.target = target
                    replaceInput = newInput
                    decoderTarget = false
                    noticeShown = false
                    noticeHeading = null
                }
                resources.defer {
                    // Dropped mid-handshake, the server jams until restarted.
                    owner.session?.let {
                        var interrupted = false
                        try {
                            it.awaitHandshake(HANDSHAKE_WAIT_MS)
                        } catch (ignored: InterruptedException) {
                            interrupted = true
                        }
                        try { it.stop() } finally { if (interrupted) Thread.currentThread().interrupt() }
                    }
                }
                val dial = Thread({ dial(app, owner, crop) }, "slipstream-aa-dial")
                resources.defer { dial.interrupt() }
                resources.defer {
                    try { owner.cancel() } finally { if (projection === owner) projection = null }
                }
                AaLog.i(
                    "Asking for ${g.frameWidth}x${g.frameHeight}, margins ${g.marginWidth}x${g.marginHeight}, ${g.density}dpi" +
                        " (${choice.label}, content ${picture.width}x${picture.height}, viewport ${width}x$height)",
                )
                val close = Runnable { close(owner) }
                // Publish immediately before starting the dialler; no fallible setup follows start.
                projection = owner
                dial.start()
                close
            }
        } finally {
            // A failed rollback is still owned by this attachment, not silently replaced.
            if (resources.retired && opened === attachment) opened = null
        }
    }

    @Synchronized
    private fun close(owner: AaProjection) {
        val attachment = opened?.takeIf { it.owner === owner } ?: return
        attachment.resources.close()
        if (opened === attachment) opened = null
    }

    /** Not the object's lock: close() holds that while a decoder stops. */
    private val surfaceLock = Any()
    private var target: Surface? = null
    private var replaceInput: ((Boolean) -> RelayInput?)? = null
    private var decoderTarget = false
    /** Drawing claims [target], so a decoder then needs a fresh surface. */
    private var noticeShown = false
    /** The head unit server takes connections but never answers; for the phone remote. */
    var stuck by shared { mutableStateOf(false) }
        private set
    private const val CHANNEL = "androidauto"
    private const val STUCK_ID = 7

    private fun clearWait(context: Context) {
        if (!stuck) return
        context.getSystemService(NotificationManager::class.java).cancel(STUCK_ID)
        stuck = false
    }

    private fun silent(context: Context, owner: AaProjection, silentMs: Long): Boolean {
        val blocked = context.getSystemService(KeyguardManager::class.java).isDeviceLocked ||
            !context.getSystemService(PowerManager::class.java).isInteractive
        val action = owner.startup.silence(silentMs, blocked)
        if (action == AaStartup.Action.WAIT) return true
        AaLog.w("Waiting for AA version reply after ${silentMs}ms blocked=$blocked action=$action")
        when (action) {
            AaStartup.Action.CHECK_PHONE -> {
                stuck = true
                notice("Waiting for Android Auto", "When parked, unlock the phone and check for an Android Auto prompt.")
                notifyStuck(context, "Check the phone for an Android Auto prompt")
            }
            AaStartup.Action.REDIAL -> {
                clearWait(context)
                notice("Retrying Android Auto", "Reconnecting to the head unit server")
                return false
            }
            AaStartup.Action.CHECK_SERVER -> {
                stuck = true
                notice("Still waiting for Android Auto", "When parked, check the phone. If needed, stop and start the head unit server.")
                notifyStuck(context, "Check the phone or restart the head unit server")
            }
            AaStartup.Action.WAIT -> Unit
        }
        return true
    }

    private fun dial(context: Context, owner: AaProjection, crop: (Float, Float) -> Unit) {
        var tries = 0
        try {
            while (projection === owner) {
                if (owner.session == null) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    val due = owner.redial.due
                    if (now < due) {
                        Thread.sleep(minOf(RETRY_MS, due - now))
                        continue
                    }
                    val socket = Socket()
                    try {
                        socket.connect(InetSocketAddress("127.0.0.1", PORT), CONNECT_TIMEOUT_MS)
                    } catch (e: IOException) {
                        socket.close()
                        val retry = owner.whileOpen {
                            clearWait(context)
                            unavailable(context, tries++)
                        }
                        if (!retry) return
                        Thread.sleep(RETRY_MS)
                        continue
                    }
                    // A socket connect can return after close and a subsequent open.
                    try {
                        val accepted = owner.whileOpen {
                            AaLog.i("Connected to Android Auto's head unit server")
                            tries = 0
                            found(context, true)
                            missing = false
                            clearWait(context)
                            owner.startup.connected()
                            start(context, socket, owner, crop)
                        }
                        if (!accepted) {
                            socket.close()
                            return
                        }
                    } catch (e: Exception) {
                        AaLog.e("Couldn't start a session", e)
                        socket.close()
                        owner.whileOpen { redial(owner, false) }
                    }
                } else if (stuck && owner.session?.handshook == true) {
                    owner.whileOpen {
                        clearWait(context)
                    }
                }
                Thread.sleep(RETRY_MS)
            }
        } catch (ignored: InterruptedException) {
        }
    }

    private fun redial(owner: AaProjection, stable: Boolean) {
        owner.redial.ended(android.os.SystemClock.elapsedRealtime(), stable, kotlin.random.Random.nextLong(501))
        if (owner.redial.due == Long.MAX_VALUE) {
            stuck = true
            notice("Android Auto disconnected", "When parked, check the phone and reconnect the projection.")
        }
    }

    private fun unavailable(context: Context, tries: Int) {
        found(context, false)
        missing = true
        notice(
            "Android Auto isn't ready",
            "Start Android Auto's head unit server on the phone: in Android Auto's settings, tap " +
                "Version 10 times, then ⋮ → Start head unit server.\n\nOr switch Slipstream to Slipstream mode.",
        )
        if (tries % LOG_EVERY == 0) {
            AaLog.w("No head unit server on :$PORT; in Android Auto's settings tap Version 10 times, then ⋮ → Start head unit server")
        }
    }

    /** Draws once per heading, so a retry loop doesn't redraw it every pass. */
    private var noticeHeading: String? = null

    private fun notice(heading: String, steps: String) {
        synchronized(surfaceLock) {
            if (noticeShown && noticeHeading == heading) return
            // A notice must not be submitted on a decoder-tagged surface,
            // including after a failed decoder start with no picture.
            if (decoderTarget) {
                target = replaceInput?.invoke(false)?.surface ?: return
                decoderTarget = false
            }
            val t = target ?: return
            if (showNotice(t, heading, steps)) {
                noticeShown = true
                noticeHeading = heading
            }
        }
    }

    /** Each decoder attempt gets an exclusive producer, never a notice or old decoder surface. */
    private fun decoderSurface(owner: AaProjection): RelayInput? = synchronized(surfaceLock) {
        if (projection !== owner) return@synchronized null
        val fresh = replaceInput?.invoke(true) ?: return@synchronized null
        target = fresh.surface
        decoderTarget = true
        noticeShown = false
        noticeHeading = null
        fresh
    }

    private fun notifyStuck(context: Context, text: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Android Auto", NotificationManager.IMPORTANCE_HIGH),
        )
        val open = PendingIntent.getActivity(
            context, 0, settings().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE,
        )
        manager.notify(
            STUCK_ID,
            Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_sl_notify)
                .setContentTitle("Waiting for Android Auto")
                .setContentText(text)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }

    /** Explains a missing or stuck server on the device, which would otherwise show black. */
    private fun showNotice(target: Surface, headingText: String, stepsText: String): Boolean {
        val canvas = try {
            target.lockCanvas(null)
        } catch (e: Exception) {
            AaLog.w("Couldn't show the notice: $e")
            return false
        }
        val width = canvas.width.toFloat()
        val height = canvas.height.toFloat()
        canvas.drawColor(Color.rgb(0x11, 0x13, 0x18))
        val title = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0xe2, 0xe2, 0xe9)
            textSize = minOf(width, height) * 0.065f
            typeface = Typeface.DEFAULT_BOLD
        }
        val body = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0xc3, 0xc6, 0xcf)
            textSize = minOf(width, height) * 0.042f
        }
        val margin = width * 0.1f
        val textWidth = (width - margin * 2).toInt()
        fun layout(text: String, paint: TextPaint) =
            StaticLayout.Builder.obtain(text, 0, text.length, paint, textWidth)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(0f, 1.2f)
                .build()
        val heading = layout(headingText, title)
        val steps = layout(stepsText, body)
        val gap = title.textSize
        var y = (height - heading.height - gap - steps.height) / 2
        canvas.save()
        canvas.translate(margin, y)
        heading.draw(canvas)
        canvas.restore()
        y += heading.height + gap
        canvas.save()
        canvas.translate(margin, y)
        steps.draw(canvas)
        canvas.restore()
        target.unlockCanvasAndPost(canvas)
        return true
    }

    private fun start(context: Context, socket: Socket, owner: AaProjection, crop: (Float, Float) -> Unit) {
        val g = owner.geometry
        val decoder = VideoDecoder({ decoderSurface(owner) }, g.frameWidth, g.frameHeight, keys)
        lateinit var started: AaSession
        started = AaSession(AapLink(socket, context), decoder, g, owner.controls, keys, { id ->
            if (session === started) owner.openVehicleMic(id) else 0L
        }, { emit ->
            AaNight.subscribe(context, keys) { night ->
                if (session === started) emit(night)
            }
        }, { silentMs ->
            var wait = true
            owner.whileOpen {
                if (owner.session === started) wait = silent(context, owner, silentMs)
            }
            wait
        }, vehicleType = owner.vehicleType,
            // Snapshot the selected mapping at each AAP connection. New keys require re-negotiation.
            hierarchyKeys = AaInputs.hierarchyKeys(Schemes.aaScheme(context)),
            onPhoneKey = { code, down ->
                if (session === started) onPhone(context, code, down)
            },
        ) { handshook ->
            owner.whileOpen {
                if (owner.session === started) {
                    if (handshook && decoder.stable) owner.startup.reset()
                    redial(owner, decoder.stable)
                    owner.session = null
                }
            }
        }
        crop(g.picture.width.toFloat() / g.frameWidth, g.picture.height.toFloat() / g.frameHeight)
        owner.session = started
        try {
            started.start()
        } catch (e: Exception) {
            owner.session = null
            throw e
        }
    }

    /** Bound to an open projection. A new socket may take fresh DOWNs, never old MOVE/UPs. */
    internal fun touchReceiver(viewX: Int, viewY: Int, viewWidth: Int, viewHeight: Int, current: () -> Boolean): Touch? {
        val owner = projection ?: return null
        fun owned(s: AaSession) = current() && projection === owner && owner.session === s && s.handshook && s.controls.touch
        return CapturedTouches(
            { _, _ -> owner.session?.takeIf(::owned) },
            ::owned,
        ) { s, action, pointer, panelX, panelY ->
            val picture = s.geometry.picture
            val x = picture.touchX(panelX - viewX, viewWidth)
            val y = picture.touchY(panelY - viewY, viewHeight)
            // A preview's touches come on the main thread, which may not use the network.
            keys.post { if (owned(s)) s.touch(action, pointer, x, y) }
        }
    }

    internal fun videoProgress(): String = session?.videoProgress().orEmpty()

    internal fun refreshVideo() {
        val display = projection ?: return
        val owner = display.session
        if (owner == null) {
            display.whileOpen { if (display.session == null) display.redial.resume() }
            return
        }
        keys.post {
            if (session === owner && owner.handshook) owner.refreshVideo()
        }
    }

    internal fun micSettingChanged() {
        session?.microphone?.settingsChanged()
    }

    /** Serialises keys, delayed press actions, night changes and touches. */
    private val keys = Handler(HandlerThread("slipstream-aa-keys").apply { start() }.looper)

    fun key(context: Context, code: Int, down: Boolean, current: () -> Boolean = { true }) {
        if (!current()) return
        val owner = session ?: return
        keys.post {
            if (!current() || session !== owner) return@post
            val input = Input.of(code)
            if (input == null) {
                owner.key(if (code == KeyEvent.KEYCODE_ASSIST) KeyEvent.KEYCODE_SEARCH else code, down)
            } else {
                val mapping = Schemes.aaScheme(context)
                if (input == Input.BACK || input == Input.VOICE) {
                    AaLog.i("Control source=$input down=$down single=${mapping.action(input)}")
                }
                owner.presses.press(mapping, input, down)
            }
        }
    }

    /** AA accepts only its advertised keys; other mapped media controls stay on the phone. */
    private fun onPhone(context: Context, code: Int, down: Boolean) {
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        val adjust = when (code) {
            KeyEvent.KEYCODE_VOLUME_UP -> AudioManager.ADJUST_RAISE
            KeyEvent.KEYCODE_VOLUME_DOWN -> AudioManager.ADJUST_LOWER
            KeyEvent.KEYCODE_VOLUME_MUTE -> AudioManager.ADJUST_TOGGLE_MUTE
            else -> null
        }
        when {
            adjust != null -> if (down) audio.adjustVolume(adjust, AudioManager.FLAG_SHOW_UI)
            KeyEvent.isMediaSessionKey(code) -> audio.dispatchMediaKeyEvent(KeyEvent(if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, code))
        }
    }

    /** Always [Scheme.DPAD]. */
    fun remote(code: Int, down: Boolean) {
        val owner = session ?: return
        keys.post {
            if (session !== owner) return@post
            val input = Input.of(code)
            if (input == null) owner.key(code, down, remote = true) else owner.remotePresses.press(Scheme.DPAD, input, down)
        }
    }
}
