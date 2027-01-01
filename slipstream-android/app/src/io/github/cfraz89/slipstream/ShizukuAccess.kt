package io.github.cfraz89.slipstream

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import rikka.shizuku.Shizuku

/** Optional shell backend. Bind the same AIDL service without starting or pairing adbd. */
internal object ShizukuAccess {
    private const val TAG = "slipstream"
    private const val MANAGER = "moe.shizuku.privileged.api"
    private const val PREF = "use_shizuku"
    private const val REQUEST = 502
    private const val TIMEOUT_MS = 10_000L
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val args by lazy {
        Shizuku.UserServiceArgs(ComponentName(APP_ID, DisplayService::class.java.name))
            .daemon(false).processNameSuffix("display").debuggable(false).version(Server.PROTOCOL_VERSION)
    }

    enum class State(val summary: String) {
        OFF("Use built-in ADB pairing"),
        STOPPED("Start Shizuku using wireless debugging or ADB"),
        DENIED("Allow Slipstream AutoKit in Shizuku"),
        MANUAL("Open Shizuku and authorize Slipstream AutoKit under Applications"),
        UNSUPPORTED("Start Shizuku 13 or later in ADB mode"),
        BINDING("Starting the display service"),
        READY("Connected through Shizuku"),
        FAILED("Could not start the display service. Retry on the home screen"),
    }

    var state by mutableStateOf(State.OFF)
        private set
    val selected get() = state != State.OFF
    private var connection: Connection? = null
    @Volatile private var service: IDisplayService? = null

    fun current() = service?.takeIf { selected && it.asBinder().isBinderAlive }

    private fun update(next: State) {
        if (state == next) return
        state = next
        Log.i(TAG, "Shizuku: ${next.name}")
        SetupNews.changed()
    }

    fun initialize(context: Context) {
        if (context.getSharedPreferences("adb", 0).getBoolean(PREF, false)) update(State.STOPPED)
        Shizuku.addBinderReceivedListenerSticky { if (selected) connect() }
        Shizuku.addBinderDeadListener {
            if (selected) {
                disconnect(remove = false)
                update(State.STOPPED)
            }
        }
        Shizuku.addRequestPermissionResultListener { request, result ->
            if (selected && request == REQUEST) {
                if (result == PackageManager.PERMISSION_GRANTED) connect() else update(State.DENIED)
            }
        }
    }

    @Volatile var switching = false
        private set

    /** All blocker changes share one worker. Keep the old binder visible until it is released. */
    fun requestChange(context: Context, enabled: Boolean) {
        if (switching || selected == enabled) return
        val app = context.applicationContext
        switching = true
        AndroidAutoBlocker.prepareSwitch(app) { released ->
            main.post {
                val busy = PhoneRemoteActivity.connected || Session.current != null
                if (released && !busy) {
                    choose(app, enabled)
                } else {
                    Toast.makeText(app, "Could not switch services. Disconnect and retry.", Toast.LENGTH_LONG).show()
                    if (released) Server.connected()
                }
                switching = false
                AndroidAutoBlocker.refresh(app)
            }
        }
    }

    internal fun choose(context: Context, enabled: Boolean) {
        if (enabled == selected) return
        context.getSharedPreferences("adb", 0).edit().putBoolean(PREF, enabled).apply()
        if (enabled) {
            update(State.STOPPED)
            connect(prompt = true)
        } else {
            disconnect(remove = true)
            update(State.OFF)
            if (Server.current() != null) Server.connected() else ServerStarter.ensure(context)
        }
    }

    fun refresh() {
        if (state == State.DENIED || state == State.MANUAL || state == State.STOPPED) connect()
    }

    /** Only a tap can open Shizuku or ask the user for access. */
    fun retry(context: Context) {
        if (!selected) return
        connect(prompt = true)
        if (state == State.STOPPED || state == State.UNSUPPORTED || state == State.MANUAL) {
            if (state == State.MANUAL) Toast.makeText(context, state.summary, Toast.LENGTH_LONG).show()
            val launch = context.packageManager.getLaunchIntentForPackage(MANAGER)
            if (launch != null) context.startActivity(launch) else {
                Toast.makeText(context, "Install and start Shizuku, or turn it off in General", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun connect(prompt: Boolean = false) {
        if (!selected || connection != null) return
        try {
            if (!Shizuku.pingBinder()) return update(State.STOPPED)
            if (Shizuku.getVersion() < 13) return update(State.UNSUPPORTED)
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                val manual = Shizuku.shouldShowRequestPermissionRationale()
                update(if (manual) State.MANUAL else State.DENIED)
                if (prompt && !manual) Shizuku.requestPermission(REQUEST)
                return
            }
            if (Shizuku.getUid() != ShellServer.SHELL_UID) return update(State.UNSUPPORTED)
            val next = Connection()
            connection = next
            update(State.BINDING)
            Shizuku.bindUserService(args, next)
            main.postDelayed(next.timeout, TIMEOUT_MS)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not bind through Shizuku", e)
            disconnect(remove = false)
            update(State.FAILED)
        }
    }

    private fun disconnect(remove: Boolean) {
        service = null
        val old = connection ?: return
        connection = null
        main.removeCallbacks(old.timeout)
        try {
            Shizuku.unbindUserService(args, old, remove)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Shizuku service already unavailable", e)
        }
    }

    private class Connection : ServiceConnection {
        val timeout = Runnable {
            if (connection === this && state == State.BINDING) {
                disconnect(remove = true)
                update(State.FAILED)
            }
        }

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (connection !== this || !selected || !binder.isBinderAlive) return
            main.removeCallbacks(timeout)
            service = IDisplayService.Stub.asInterface(binder)
            update(State.READY)
            Server.connected()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            if (connection !== this) return
            main.removeCallbacks(timeout)
            service = null
            connection = null
            update(State.FAILED)
        }
    }
}
