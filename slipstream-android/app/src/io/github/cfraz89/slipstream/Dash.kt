package io.github.cfraz89.slipstream

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import io.github.cfraz89.slipstream.launcher.AppHistory
import io.github.cfraz89.slipstream.launcher.HomeDash
import io.github.cfraz89.slipstream.launcher.LauncherPreview
import io.github.cfraz89.slipstream.launcher.DashApp
import io.github.cfraz89.slipstream.launcher.DashButton
import io.github.cfraz89.slipstream.launcher.DashKey
import io.github.cfraz89.slipstream.launcher.DashMode
import io.github.cfraz89.slipstream.launcher.DashNavigation
import io.github.cfraz89.slipstream.launcher.DashPad
import io.github.cfraz89.slipstream.launcher.DashState
import io.github.cfraz89.slipstream.launcher.Place
import io.github.cfraz89.slipstream.launcher.ShortcutStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.thread

/** Feeds [HomeDash] what's on the device's display, and the keys meant for it. */
object Dash {
    private const val TAG = "slipstream"
    /** For the server's first word of the display. */
    private const val SEEN_WAIT_MS = 3_000L
    /** As Android repeats a held key, but slower, for a list. */
    private const val REPEAT_AFTER_MS = 400L
    private const val REPEAT_MS = 110L
    /** After [SLOW_REPEATS], for a long list. */
    private const val FAST_REPEAT_MS = 45L
    private const val SLOW_REPEATS = 8
    private const val PREF_HISTORY = "app_history"

    /** [Shell.seen], once the apps in it are loaded. */
    var seen by shared { mutableStateOf(Seen()) }
        private set

    var favourites by shared { mutableStateOf(emptyList<ComponentName>()) }
        private set

    /** Besides [favourites], open or from earlier sessions, latest first. */
    var recents by shared { mutableStateOf(emptyList<String>()) }
        private set

    val front get() = seen.front
    val isOpen get() = HomeDash.isOpen

    private val main = Handler(Looper.getMainLooper())
    /** Keys the dash took, whose releases are its too. */
    private val held = mutableSetOf<Action>()
    private val repeats = RepeatLoop<Action>(
        this, { task, delay -> main.postDelayed(task, delay) }, main::removeCallbacks, REPEAT_AFTER_MS,
        { if (it < SLOW_REPEATS) REPEAT_MS else FAST_REPEAT_MS },
    )

    internal class Run(val display: Shell.DisplayOwner) { val id = SystemClock.elapsedRealtimeNanos() }
    internal const val EXTRA_OWNER = "dash_owner"
    internal fun ownsId(id: Long): Boolean = owner?.let { it.id == id && owns(it) } == true
    @Volatile internal var owner: Run? = null
        private set

    internal fun owns(run: Run?) = run != null && owner === run && Shell.owns(run.display)

    /** Short UI state commits only; never hold this monitor over shell I/O. */
    private inline fun owned(run: Run, action: () -> Unit) = synchronized(this) {
        if (owns(run)) action()
    }

    @Synchronized
    private fun begin(display: Shell.DisplayOwner): Run? {
        if (!Shell.owns(display)) return null
        return Run(display).also {
            owner?.let(Switchgear::retired)
            repeats.stop()
            held.clear()
            owner = it
            HomeDash.actionOwner = it
        }
    }

    @Synchronized
    private fun retire(run: Run): Boolean {
        if (owner !== run) return false
        owner = null
        HomeDash.actionOwner = null
        repeats.stop()
        held.clear()
        HomeDash.close()
        Switchgear.retired(run)
        return true
    }

    @Synchronized
    internal fun close(display: Shell.DisplayOwner?) {
        if (owner?.display === display && Shell.owns(display)) HomeDash.close()
    }
    private var history: List<String>? = null
    /** As [Taskbar.arrange] gives them. */
    private var entries = emptyList<String>()

    /** Follows the display, just opened, until the result is run. Blocks. */
    fun watch(context: Context, shell: Shell.DisplayOwner): Runnable {
        val run = begin(shell) ?: return Runnable {}
        var scope: CoroutineScope? = null
        var theme: Any? = null
        try {
            // Over apps, with the phone locked too.
            Shell.setAppOp(APP_ID, "SYSTEM_ALERT_WINDOW", true)
            Shell.setAppOp(APP_ID, "SYSTEM_APPLICATION_OVERLAY", true)
            val app = context.applicationContext
            owned(run) {
                HomeDash.launch = { entry -> if (owns(run)) thread(name = "slipstream-switch") { if (owns(run)) DeviceDisplay.switchTo(context, entry, shell) } }
                HomeDash.changeMode = { mode -> owned(run) { front?.let { Modes.choose(app, it, mode) } } }
                HomeDash.chosen = { owned(run) { Modes.used(app, front) } }
                HomeDash.snapshot = { entry -> if (owns(run)) AppLooks.of(app, Taskbar.appOf(entry), shell) else null }
            }
            val live = LauncherPreview.profile == null
            val settings = QuickSettings.read(app, Profiles.currentId(context))
            owned(run) {
                HomeDash.settings = settings
                if (live) QuickSettings.connect(app, run)
                readControls(context)
            }
            val display = snapshotFlow { Shell.seen?.takeIf { Shell.owns(shell) } }.filterNotNull()
            val now = runBlocking { withTimeoutOrNull(SEEN_WAIT_MS) { display.first() } } ?: Seen()
            update(run, context, Seen(), now)
            // An app left on the display carries on, but one started again may come up blank.
            val carriesOn = now.covered && owns(run) && !Shell.appEnded(shell)
            owned(run) { synchronized(HomeDash) {
                // Home may be up already, and worked.
                val worked = HomeDash.state as? DashState.Open
                HomeDash.state = if (carriesOn) DashState.Closed(SystemClock.uptimeMillis()) else worked ?: DashState.Open()
            } }
            val watching = CoroutineScope(Dispatchers.Default.limitedParallelism(1)).also { scope = it }
            val themeOwner = synchronized(this) { if (live && owns(run)) PhoneTheme.acquire() else null }.also { theme = it }
            watching.launch { QuickSettings.follow(context).collect { value -> owned(run) { HomeDash.settings = value } } }
            watching.launch {
                // Not its items, which may be private.
                snapshotFlow { HomeDash.place?.let { "${it::class.simpleName} ${it.section}" } ?: "closed" }
                    .collect { Log.i(TAG, "Dash: $it") }
            }
            // Apart, as it blocks.
            if (themeOwner != null) watching.launch(Dispatchers.IO) {
                PhoneTheme.show(app, themeOwner, settings.theme)
                QuickSettings.follow(context).map { it.theme }.distinctUntilChanged().collect { PhoneTheme.show(app, themeOwner, it) }
            }
            if (live) watching.launch(Dispatchers.IO) {
                val retained = (history(app) + ShortcutStore.all(app).map { it.packageName }).toSet()
                AppLooks.retain(app, retained) { owns(run) }
                var last: String? = null
                // As the dash covers an app, or another replaces it.
                snapshotFlow { front to isOpen }.collect { (front, open) ->
                    fun keep(name: String) {
                        if (!owns(run)) return
                        val look = Shell.snapshot(name, shell) ?: return
                        AppLooks.save(app, name, look) { owns(run) }
                    }
                    if (front != last) last?.let(::keep)
                    if (open) front?.let(::keep)
                    last = front
                }
            }
            watching.launch(Dispatchers.IO) {
                var set = AppOverrides.densities(app)
                if (owns(run)) Shell.setAppDensities(set, shell)
                Profiles.global(app).changes().map { AppOverrides.densities(app) }.collectLatest {
                    if (it == set) return@collectLatest
                    delay(DeviceScale.LIVE_SETTLE_MS)
                    if (owns(run)) Shell.setAppDensities(it, shell)
                    set = it
                }
            }
            watching.launch {
                combine(display, favouritesChanged()) { seen, _ -> seen }.collect {
                    try {
                        update(run, context, seen, it)
                    } catch (e: RuntimeException) {
                        Log.w(TAG, "Couldn't show what's on the display", e)
                    }
                }
            }
            watching.launch {
                snapshotFlow { HomeDash.state to seen.covered }.collectLatest { (state, covered) ->
                    if (state !is DashState.Closed || covered) return@collectLatest
                    delay(state.since + DashNavigation.SETTLE_MS - SystemClock.uptimeMillis())
                    owned(run) { settle(was = false, covered = false) }
                }
            }
            return Runnable {
                val left = front
                val retired = retire(run)
                watching.cancel()
                themeOwner?.let { PhoneTheme.release(app, it) }
                // Reserve before the async closing snapshot can race the new display's saves.
                if (live && retired && Shell.owns(shell)) left?.let { name ->
                    Shell.snapshot(name, shell)?.let { look -> AppLooks.keepAsync(app, name, look) { Shell.owns(shell) } }
                }
            }
        } catch (e: RuntimeException) {
            retire(run)
            scope?.cancel()
            theme?.let { PhoneTheme.release(context.applicationContext, it) }
            throw e
        }
    }

    /** At first and at each change. */
    private fun favouritesChanged() = callbackFlow {
        val changed: () -> Unit = { trySend(Unit) }
        ShortcutStore.listeners += changed
        send(Unit)
        awaitClose { ShortcutStore.listeners -= changed }
    }.conflate()

    /** The device's buttons; again when settings change them. */
    fun readControls(context: Context) = Modes.changed(context, front)

    /** The device's buttons in [mode], as the dash shows them; null with none. */
    fun pad(context: Context, controls: Controls, mode: Scheme): DashPad? {
        val address = Schemes.activeAddress(context)
        if (address != null && Schemes.switchgear(context, address) is DeviceSwitchgear.None) return null
        val modes = controls.listed.map { m ->
            val beside = controls.layout.beside.map { DashButton(it.title, it.mark, controls.label(m, it)) }
            DashMode(m.id, controls.title(m),controls.labels(m), beside, controls.icon(m))
        }
        return DashPad(
            controls.type.illustration, modes, modes.indexOfFirst { it.id == mode.id },
            controls.layered, controls.navigationOrientations, controls.opener, controls.basics(),
        )
    }

    /** At once, so the dash is never seen over an app just opened. */
    private fun settle(was: Boolean, covered: Boolean) = synchronized(HomeDash) {
        Snapshot.withMutableSnapshot {
            HomeDash.underApp = covered
            HomeDash.state = DashNavigation.settle(HomeDash.state, was, covered, SystemClock.uptimeMillis())
        }
    }

    private fun update(run: Run, context: Context, before: Seen, now: Seen) {
        if (!owns(run)) return
        val front = now.front
        val entered = front != null && front != before.front
        if (entered && LauncherPreview.profile == null) owned(run) { visited(context, front) }
        val pinned = ShortcutStore.all(context)
        val pm = context.packageManager
        val installed = history(context).filter { it in now.recent || pm.getLaunchIntentForPackage(it) != null }
        val recents = AppHistory.recents(now.recent, installed, pinned.map { it.packageName }.toSet())
        val nextEntries = Taskbar.arrange(entries, pinned, recents, pinned.size + recents.size + 1)
        // Before [seen], as loading the apps takes a while.
        val apps = nextEntries.map { app(context, it, Taskbar.appOf(it) == front) }
        val previous = AppHistory.previous(history(context), front, nextEntries.map(Taskbar::appOf))
        owned(run) {
            entries = nextEntries
            seen = now
            HomeDash.apps = apps
            HomeDash.previous = entries.firstOrNull { Taskbar.appOf(it) == previous }
            HomeDash.immersive = now.immersive
            settle(was = before.covered && before.front == front, now.covered)
            if (front != before.front) Modes.entered(context, front)
            favourites = pinned
            this.recents = recents
        }
    }

    private fun app(context: Context, entry: String, current: Boolean) =
        DashApp(entry, Taskbar.label(context, entry), Taskbar.icon(context, entry), current)

    @Synchronized
    private fun history(context: Context) = history
        ?: Profiles.global(context).getString(PREF_HISTORY, null).orEmpty().split('\n').filter { it.isNotEmpty() }.also { history = it }

    /** Whether an app has been used in a session. */
    fun hasHistory(context: Context) = history(context).isNotEmpty()

    private fun visited(context: Context, app: String) {
        val now = AppHistory.visited(history(context), app)
        history = now
        Profiles.global(context).edit().putString(PREF_HISTORY, now.joinToString("\n")).apply()
    }

    fun open(context: Context, display: Shell.DisplayOwner? = Shell.displayOwner) {
        val run = owner ?: return
        if (run.display !== display) return
        if (!HomeDash.hosted && owns(run)) DeviceDisplay.launchHome(display)
        owned(run) { HomeDash.open() }
    }

    /** From a touch; it can't close with no app behind it. */
    fun toggle(context: Context) {
        HomeDash.byTouch = true
        if (isOpen && HomeDash.covered) HomeDash.close() else open(context)
    }

    /** The navbar's: the dash's, else the app's. */
    fun back(context: Context) = if (isOpen) HomeDash.back() else DeviceDisplay.key(context, Navbar.KEYCODE_BACK)

    /** Whether the dash took [action]: everything it can use while open, and what opens it. */
    @Synchronized
    internal fun claims(context: Context, action: Action, down: Boolean, run: Run? = owner): Boolean {
        if (!owns(run)) return false
        if (!down) {
            repeats.stop(action)
            return held.remove(action)
        }
        // On home it shows even while an app it chose is on its way.
        if (!isOpen && HomeDash.covered && action != Action.DASH) return false
        val key = key(action) ?: return false
        held += action
        HomeDash.byTouch = false
        if (!isOpen) {
            if (!HomeDash.hosted) {
                val display = checkNotNull(run).display
                thread(name = "slipstream-home") { if (owns(run)) DeviceDisplay.launchHome(display) }
            }
            HomeDash.open()
            return true
        }
        HomeDash.press(key)
        // A press is one menu, or one track in Media.
        if ((key == DashKey.UP || key == DashKey.DOWN) && HomeDash.place is Place.OnItem) startRepeating(key, action, checkNotNull(run))
        return true
    }

    private fun key(action: Action) = when (action) {
        Action.UP, Action.PREVIOUS -> DashKey.UP
        Action.DOWN, Action.NEXT -> DashKey.DOWN
        Action.LEFT -> DashKey.PREVIOUS_MENU
        Action.RIGHT -> DashKey.NEXT_MENU
        Action.SELECT -> DashKey.IN
        Action.BACK -> DashKey.OUT
        Action.DASH, Action.CLOSE_DASH -> DashKey.CLOSE
        else -> null
    }

    private fun startRepeating(key: DashKey, action: Action, run: Run) {
        repeats.start(action, { owns(run) && action in held && HomeDash.isOpen }) { HomeDash.press(key) }
    }
}
