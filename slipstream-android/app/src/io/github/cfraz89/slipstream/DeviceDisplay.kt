package io.github.cfraz89.slipstream

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.Surface
import io.github.cfraz89.slipstream.aa.AndroidAuto
import io.github.cfraz89.slipstream.launcher.HomeActivity
import io.github.cfraz89.slipstream.launcher.HomeBars
import io.github.cfraz89.slipstream.launcher.HomeDash

/** What the device shows, and its input: the shell server's display in Slipstream mode, else Android Auto. */
object DeviceDisplay {
    private const val TAG = "slipstream"
    internal val lease = DisplayLease()
    private const val PHONE_REMOTE = "$APP_ID/io.github.cfraz89.slipstream.PhoneRemoteActivity"
    private const val LAUNCHER = "$APP_ID/io.github.cfraz89.slipstream.launcher.HomeActivity"

    /** Null without the shell server in Slipstream mode. */
    fun open(context: Context, width: Int, height: Int, density: Int, target: Surface): Runnable? {
        if (!SlipstreamMode.isOn(context)) {
            val owner = ScreenStream.current ?: return null
            val close = AndroidAuto.open(context, width, height, target, owner::newInput, owner::crop)
            // AA starts its own setup activity as soon as it accepts the socket.
            // Keep an open remote live without bringing our task over that activity.
            PhoneRemoteActivity.connected = true
            Log.i(TAG, "AA: Phone remote available without taking foreground")
            return Runnable {
                close.run()
                hideRemote()
            }
        }
        // Waits on a start under way from [ServerStarter.wifiAvailable].
        if (!Shell.available()) ServerStarter.start(context.applicationContext)
        val close = Shell.open(target, width, height, density, LAUNCHER)
        if (close == null) {
            Log.e(TAG, "No display: the shell server isn't running")
            return null
        }
        showRemote(context)
        return Runnable {
            hideRemote()
            close.run()
        }
    }

    /** Long enough for a mode change to bring the display back. */
    private const val REMOTE_LINGER_MS = 500L

    /** Brings the app's task forward as it was, keeping settings open over the remote. */
    private fun showRemote(context: Context) {
        val reopened = PhoneRemoteActivity.connected
        PhoneRemoteActivity.connected = true
        // The display reopening mid-session, e.g. on a mode or scale change from settings.
        if (reopened && PhoneRemoteActivity.open) return
        if (SystemClock.uptimeMillis() - hiddenAt < REMOTE_LINGER_MS) return
        if (Shell.available()) {
            Shell.launchOnPhone(PHONE_REMOTE)
        } else {
            // Background activity starts may be refused; the notification opens it then.
            try {
                context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                    context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
                }
            } catch (e: RuntimeException) {
                Log.w(TAG, "Couldn't open the phone remote", e)
            }
        }
    }

    private var hiddenAt = Long.MIN_VALUE / 2

    private fun hideRemote() {
        hiddenAt = SystemClock.uptimeMillis()
        PhoneRemoteActivity.connected = false
        Handler(Looper.getMainLooper()).postDelayed(
            // The connection screen stays up, keeping the phone awake for the reconnect.
            { if (!PhoneRemoteActivity.connected) PhoneRemoteActivity.home() }, REMOTE_LINGER_MS,
        )
    }

    /** Into [relay], which this starts. Null without the shell server in Slipstream mode. */
    fun openPreview(context: Context, width: Int, height: Int, density: Int, relay: Relay): Runnable? {
        val target = relay.start()
        if (!SlipstreamMode.isOn(context)) return AndroidAuto.open(context, width, height, target, relay::newInput, relay::crop)
        return Shell.openPreview(target, width, height, density, LAUNCHER)
    }

    /** Created while this attachment is open. Never resolve another display or projection on a later event. */
    fun touch(viewX: Int, viewY: Int, viewWidth: Int, viewHeight: Int, current: () -> Boolean = { true }): Touch {
        AndroidAuto.touchReceiver(viewX, viewY, viewWidth, viewHeight, current)?.let { return it }
        val display = Shell.displayOwner ?: return Touch { _, _, _, _ -> false }
        fun owned() = current() && Shell.owns(display)
        return CapturedTouches(
            { _, _ -> display.takeIf { owned() } },
            { owned() },
        ) { owner, action, pointer, panelX, panelY ->
            if (!owned()) return@CapturedTouches false
            BarWindow.touched(action, pointer, panelX - viewX, panelY - viewY, owner)
            try {
                if (!owned()) return@CapturedTouches false
                owner.service.touchOwned(owner.epoch, action, pointer, panelX - viewX, panelY - viewY)
                true
            } catch (e: RemoteException) {
                Log.w(TAG, "Touch lost", e)
                false
            }
        }
    }

    fun switchgear(context: Context, code: Int, down: Boolean, current: () -> Boolean = { true }) {
        if (!current()) return
        if (AndroidAuto.active) AndroidAuto.key(context, code, down, current) else Switchgear.key(context, code, down, current)
    }

    fun remote(context: Context, code: Int, down: Boolean) {
        if (AndroidAuto.active) AndroidAuto.remote(code, down) else Switchgear.remote(context, code, down)
    }

    /** Home as a key would go to the phone's home on an undecorated display. */
    fun key(context: Context, code: Int, down: Boolean, owner: Shell.DisplayOwner? = Shell.displayOwner) {
        if (!Shell.owns(owner)) return
        when (code) {
            KeyEvent.KEYCODE_HOME -> if (down) Dash.open(context, owner)
            KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_ASSIST -> if (down) voice(owner)
            else -> inject(code, down, 0, owner)
        }
    }

    fun inject(code: Int, down: Boolean, meta: Int, owner: Shell.DisplayOwner? = Shell.displayOwner) {
        if (owner == null || !Shell.owns(owner)) return
        try {
            owner.service.keyOwned(owner.epoch, code, down, meta)
        } catch (e: RemoteException) {
            Log.w(TAG, "Key $code lost", e)
        }
    }

    fun voice(owner: Shell.DisplayOwner? = Shell.displayOwner) {
        if (owner == null || !Shell.owns(owner)) return
        try {
            owner.service.voiceOwned(owner.epoch)
        } catch (e: RemoteException) {
            Log.w(TAG, "Voice lost", e)
        }
    }

    fun key(context: Context, code: Int) {
        key(context, code, true)
        key(context, code, false)
    }

    /** From Android 14, apps take insets for bars the launcher draws over them. */
    val barsInDisplay = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    /** The dash and bars over the display just opened, until the result is run. Off the main thread. */
    fun showHome(context: Context, layout: Navbar.Layout, owner: Shell.DisplayOwner): Runnable {
        if (!Shell.owns(owner)) return Runnable {}
        HomeDash.landscape = layout.display.run { width() > height() }
        val watch = Dash.watch(context, owner)
        val bars = try {
            if (barsInDisplay) BarWindow.show(context, layout, owner) else withoutBars(context, layout, owner)
        } catch (e: RuntimeException) {
            watch.run()
            throw e
        }
        return Runnable {
            try { bars?.run() } finally { watch.run() }
        }
    }

    /** Apps fill the display, whose bars are drawn beside it. */
    private fun withoutBars(context: Context, layout: Navbar.Layout, owner: Shell.DisplayOwner): Runnable? {
        if (!Shell.owns(owner)) return null
        Shell.setApps(null, ComponentName(context, HomeActivity::class.java), owner = owner)
        val dock = HomeBars.Dock(Navbar.side(context, layout), BarWindow.tint)
        val bars = HomeBars.Bars(owner.id, Rect(), emptyList(), dock, layout.display)
        val main = Handler(Looper.getMainLooper())
        main.post { if (Shell.owns(owner)) HomeBars.current = bars }
        return Runnable { main.post { if (HomeBars.current === bars) HomeBars.current = null } }
    }

    /** [app] is a package or a component; as a launcher icon does, an open task comes to the front. */
    fun switchTo(context: Context, app: String, owner: Shell.DisplayOwner? = Shell.displayOwner) {
        if (!Shell.owns(owner)) return
        val component = ComponentName.unflattenFromString(app)
            ?: context.packageManager.getLaunchIntentForPackage(app)?.component
        component?.let { Shell.bringOver(it, owner) }
        Dash.close(owner)
    }

    /** The wallpaper to the front, its activity started if it's gone. */
    fun launchHome(owner: Shell.DisplayOwner? = Shell.displayOwner) = Shell.launch(LAUNCHER, owner)
}
