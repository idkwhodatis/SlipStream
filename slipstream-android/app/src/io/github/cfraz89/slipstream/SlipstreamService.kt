package io.github.cfraz89.slipstream

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException

/** Waits for a device, gets an iAP channel from it, and runs one session at a time. */
class SlipstreamService : Service() {
    companion object {
        private const val TAG = "slipstream"
        const val CHANNEL = "slipstream"
        const val NOTIFICATION_ID = 1
        /** Turns Slipstream off. */
        const val ACTION_STOP = "io.github.cfraz89.slipstream.STOP"
        const val ACTION_RETRY = "io.github.cfraz89.slipstream.RETRY"
        private const val ACTION_REFRESH = "io.github.cfraz89.slipstream.REFRESH_AV"
        internal const val ACTION_RECONNECT = "io.github.cfraz89.slipstream.RECONNECT"
        /** Ends the session and holds its device off; see [Disconnected]. */
        const val ACTION_DISCONNECT = "io.github.cfraz89.slipstream.DISCONNECT"
        /** Enables [EXTRA_ADDRESS] and connects to it. */
        const val ACTION_ENABLE = "io.github.cfraz89.slipstream.ENABLE"
        const val EXTRA_ADDRESS = "io.github.cfraz89.slipstream.ADDRESS"
        /** Enables the device left to Android Auto and takes it back. */
        const val ACTION_USE_SLIPSTREAM = "io.github.cfraz89.slipstream.USE_SLIPSTREAM"
        const val WAITING = "Ready to connect"
        const val STARTING = "Starting"
        /** A session's error when we stop it. */
        private const val STOPPED = "Stopped"
        private const val BLOCKED_CHANNEL = "blocked"
        private const val BLOCKED_ID = 4
        private const val OFFER_CHANNEL = "offer"
        private const val OFFER_ID = 5

        /** Wait before renewing a linked device's link. */
        private const val OFFER_WAIT_MS = 20_000L
        private const val OFFER_WAIT_MAX_MS = 60_000L
        /** A linked device's time to dial iAP before we do: 4 s, less Android's delay reporting links. */
        private const val DIAL_IN_MS = 3_500L
        /** As above on a link we reset, where the CFMOTO has taken 5.4 s. */
        private const val DIAL_IN_RESET_MS = 8_000L
        /** How long a device disconnected by hand stays unlinked before it may connect again. */
        private const val GONE_MS = 30_000L
        private const val MAX_CYCLES = 2
        /** Per [RELINK_WINDOW_MS]. */
        private const val MAX_RELINKS = 3
        private const val RELINK_WINDOW_MS = 30_000L
        private const val RELINK_SETTLE_MS = 15_000L
        /** The CFMOTO takes links for 10–11 s after it's switched off. */
        private const val SWITCH_OFF_MS = 12_000L
        /** Per [FAILURE_WINDOW_MS]: about half the rate a device whose WiFi won't come up fails at. */
        private const val MAX_FAILURES = 3
        private const val FAILURE_WINDOW_MS = 120_000L
        private const val HOLD_MS = 5 * 60_000L
        private const val SCAN_QUIET_MS = 30_000L
        private const val SETUP_RECHECK_MS = 5_000L
        private const val EXIT_GRACE_MS = 1_500L
        /** From linking until a session has to want the early WiFi: our dial and its silence. */
        private const val EARLY_WIFI_MS = 20_000L
        /** As above once unlinked: some devices drop their first link and are back in 4 s. */
        private const val EARLY_WIFI_UNLINKED_MS = 6_000L

        internal fun projectionAction(context: Context, action: String, code: Int, address: String?, epoch: Long): PendingIntent {
            val command = Intent(context, SlipstreamService::class.java).setAction(action)
                .setIdentifier(address?.let { "$it/$epoch" }).putExtra(EXTRA_ADDRESS, address)
            return PendingIntent.getService(context, code, command, PendingIntent.FLAG_IMMUTABLE)
        }

        fun createChannel(context: Context) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Connection", NotificationManager.IMPORTANCE_LOW),
            )
        }

        fun name(device: BluetoothDevice): String = try {
            device.name ?: device.address
        } catch (e: SecurityException) {
            device.address
        }

        private fun now() = SystemClock.elapsedRealtime()

        /** In the foreground; whether devices can reach it is [Listening]. */
        @Volatile var running = false
            private set
    }

    private val thread = HandlerThread("slipstream")
    private lateinit var notification: Notification.Builder
    private lateinit var handler: Handler
    private lateinit var bluetooth: Bluetooth
    private lateinit var wifi: AccessoryWifi
    @Volatile private var session: Session? = null
        set(value) {
            field = value
            changed()
        }
    /** A device linked at startup gets only the dial grace. */
    private var offerWait = DIAL_IN_RESET_MS
    private var waitingSince = 0L
    /** 0 when not scanning. */
    private var lastScan = 0L
    private var lastSkipLogged = 0L
    /** Scanning slows a device reconnecting after a session, relink or retry. */
    private var scanQuietUntil = 0L

    private fun holdScanning() {
        scanQuietUntil = now() + SCAN_QUIET_MS
        bluetooth.stopDiscovery()
        lastScan = 0
    }
    /** Bluetooth cycles left before only dialling; refilled by a session that streams. */
    private var cyclesLeft = MAX_CYCLES
    private var gaveUpOn: BluetoothDevice? = null
        set(value) {
            field = value
            changed()
        }
    /** Relink times within [RELINK_WINDOW_MS], oldest first. */
    private val relinks = ArrayDeque<Long>()
    private var pendingRelink: Runnable? = null
    private var screenRetry: Runnable? = null
    private val recovery = Recovery()
    private var epoch = SystemClock.elapsedRealtimeNanos()
    private var recoveringDevice: BluetoothDevice? = null
    private var resumeAfterClose: BluetoothDevice? = null

    private fun eligible(device: BluetoothDevice) =
        running && SlipstreamMode.isListening(this) && Profiles.accepts(this, device.address) &&
            !holdsOff(device) && !held() && !recovery.blocked(device.address) && Bluetooth.turn.paused == null

    private fun cancelAttempts() {
        epoch++
        cancelScreenRetry()
        cancelDial()
        cancelRelink()
        linkWait?.let(handler::removeCallbacks)
        linkWait = null
        resetting = null
        recoveringDevice = null
    }

    private var pendingDial: Runnable? = null
    private var linkWait: Runnable? = null
    /** Address of a device whose link we reset, until it links again. */
    private var resetting: String? = null
    private lateinit var stopAction: Notification.Action
    private lateinit var retryAction: Notification.Action
    private lateinit var useSlipstreamAction: Notification.Action
    /** The session's device. */
    @Volatile private var sessionDevice: BluetoothDevice? = null
    /** Disabled devices already notified about while linked; they aren't again until they relink. */
    private val offered = HashSet<String>()
    private var disconnected: Disconnected? = null

    /** A linked device's WiFi being joined before its session; it has one elapsed-time budget. */
    private inner class EarlyWifi(val device: BluetoothDevice, val details: WifiDetails, val window: EarlyWifiWindow) {
        val address = device.address
        val giveUp = Runnable { check() }

        fun check() {
            if (earlyWifi !== this) return
            handler.removeCallbacks(giveUp)
            val wait = window.waitMs(now(), bluetooth.inboundWaitMs(device))
            if (wait != null) handler.postDelayed(giveUp, wait)
            else {
                Log.i(TAG, "${name(device)} did not claim WiFi in time; leaving its speculative route")
                giveUpEarly(address)
            }
        }
    }

    private var earlyWifi: EarlyWifi? = null
    /** Addresses whose last link came to nothing: not joined early until they stream. */
    private val noEarlyWifi = HashSet<String>()

    private fun joinEarly(device: BluetoothDevice) {
        val address = device.address
        if (session != null || address in noEarlyWifi || blocker() != null) return
        val details = SavedWifi(this).of(address) ?: return
        earlyWifi?.let {
            if (it.address == address) {
                // A genuine down/up may restart a stale network, but duplicate link
                // events cannot recreate the route and even a relink has the original budget.
                val retry = it.window.relink(now(), bluetooth.inboundWaitMs(device))
                it.check()
                if (retry && earlyWifi === it) wifi.joinEarly(it.details)
                return
            }
            // A different device's speculation supersedes the old unclaimed route.
            giveUpEarly(it.address)
        }
        val waiting = EarlyWifi(device, details, EarlyWifiWindow(now(), EARLY_WIFI_MS, InboundIapWindow.WAIT_MS))
        earlyWifi = waiting
        waiting.check()
        if (earlyWifi === waiting) wifi.joinEarly(details)
    }

    /** Leaves the WiFi to the session, or to [AccessoryWifi.leaveUnclaimed]. */
    private fun endEarlyWifi() {
        earlyWifi?.let { handler.removeCallbacks(it.giveUp) }
        earlyWifi = null
    }

    private fun giveUpEarly(address: String) {
        noEarlyWifi.add(address)
        val waiting = earlyWifi?.takeIf { it.address == address } ?: return
        endEarlyWifi()
        wifi.leaveUnclaimed(waiting.details)
    }

    private fun disconnected(next: Disconnected?) {
        val before = disconnected
        disconnected = next
        if (before != next) changed()
        if (before == null || before.address == next?.address) return
        Log.i(TAG, "No longer holding off ${before.address}")
        NearbyDevices.remove(before.address, NearbyDevice.State.DISCONNECTED)
    }

    private fun holdsOff(device: BluetoothDevice) = disconnected?.holdsOff(device.address) == true

    override fun onCreate() {
        super.onCreate()
        Profiles.global(this).edit().putBoolean("linked", false).apply()
        LogFiles.start(this)
        createChannel(this)
        stopAction = action("Disable", ACTION_STOP, 0)
        retryAction = action("Retry", ACTION_RETRY, 1)
        useSlipstreamAction = action(HomeAction.USE_SLIPSTREAM.label, ACTION_USE_SLIPSTREAM, 4)
        notification = Notification.Builder(this, CHANNEL)
            .setContentTitle(applicationInfo.loadLabel(packageManager))
            .setContentText(STARTING)
            .setSmallIcon(R.drawable.ic_sl_notify)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(openApp())
            .setActions(stopAction)
        startForeground(NOTIFICATION_ID, notification.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        running = true
        storeStatus(WAITING, false)

        Native.init(File(filesDir, "homekit.bin").path, Reports.CORE)
        thread.start()
        handler = Handler(thread.looper)
        wifi = AccessoryWifi(this, handler, beforeClaim = {
            // The join and timeout both run on this handler. Check elapsed time
            // before claiming, even if the uptime timer has not yet caught up.
            earlyWifi?.check()
            endEarlyWifi()
        })
        AccessoryWifi.reset()
        bluetooth = Bluetooth(
            this, handler,
            onOpened = { socket -> handler.post { opened(socket) } },
            onSpoken = { channel -> handler.post { accept(channel) } },
            inSession = { session != null },
            sessionOwns = { device -> session != null && sessionDevice == device },
            onChanged = ::changed,
        )
        // Devices dial iAP only on a fresh link, if at all, and some drop one left unused.
        bluetooth.setOnDeviceLinked { device ->
            if (!Profiles.accepts(this, device.address)) {
                offer(device)
                return@setOnDeviceLinked
            }
            if (held()) return@setOnDeviceLinked
            // Handlers don't run while the phone sleeps, so this may be the first check since it left.
            if (holdsOff(device)) disconnected(disconnected?.next(now(), false, GONE_MS))
            if (session != null || !eligible(device)) return@setOnDeviceLinked
            if (recoveringDevice != null && recoveringDevice != device) cancelAttempts()
            gaveUpOn = null
            waitingSince = now()
            offerWait = OFFER_WAIT_MS
            status("Connecting to ${shown(device)}")
            joinEarly(device)
            if (recoveringDevice == device && (pendingRelink != null || screenRetry != null)) return@setOnDeviceLinked
            recoveringDevice = null
            cancelRelink()
            cancelDial()
            val dialIn = if (resetting == device.address) DIAL_IN_RESET_MS else DIAL_IN_MS
            resetting = null
            pendingDial = Runnable { dialLinked(device) }.also { handler.postDelayed(it, dialIn) }
        }
        bluetooth.setOnDisabledFound { device -> handler.post { offer(device) } }
        bluetooth.setOnDeviceUnlinked { device ->
            cancelDial()
            earlyWifi?.takeIf { it.address == device.address }?.let {
                it.window.unlinked(now(), EARLY_WIFI_UNLINKED_MS)
                it.check()
            }
            val address = device.address.uppercase()
            if (holdsOff(device)) disconnected(disconnected?.next(now(), false, GONE_MS))
            if (offered.remove(address)) {
                NearbyDevices.remove(address, NearbyDevice.State.DISABLED)
                getSystemService(NotificationManager::class.java).cancel(address, OFFER_ID)
            }
            if (session == null && gaveUpOn == null && !bluetooth.renewing && !held()) status(WAITING)
        }
        handler.post {
            Profiles.migrate(this)
            bluetooth.start()
            waitingSince = now()
            setupWatch.start()
            sharedWatch = SharedWatch(
                handler,
                { listOf(Bluetooth.scanWanted, Bluetooth.turn, NearbyDevices.all, Listening.current) },
                ::changed,
            )
        }
    }

    private fun action(
        title: String, intentAction: String, requestCode: Int, address: String? = null,
    ): Notification.Action {
        val intent = projectionAction(this, intentAction, requestCode, address, epoch)
        return Notification.Action.Builder(null, title, intent).build()
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, PhoneRemoteActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    private fun shown(device: BluetoothDevice): String = Devices.title(this, device.address, name(device))

    /** A disabled device wants to connect: shown in the app, and notified once per link. */
    private fun offer(device: BluetoothDevice) {
        val notice = DeviceNotice.of(device.address, shown(device))
        val name = name(device)
        Devices.seen(this, notice.address, name)
        NearbyDevices.put(NearbyDevice(notice.address, shown(device), NearbyDevice.State.DISABLED))
        if (!offered.add(notice.address)) return
        Log.i(TAG, "$name is disabled; offering to enable it")
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(OFFER_CHANNEL, "New devices", NotificationManager.IMPORTANCE_HIGH),
        )
        val enable = PendingIntent.getService(
            this, notice.tag.hashCode(),
            Intent(this, SlipstreamService::class.java).setAction(ACTION_ENABLE).putExtra(EXTRA_ADDRESS, notice.address),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.notify(
            notice.tag,
            OFFER_ID,
            Notification.Builder(this, OFFER_CHANNEL)
                .setSmallIcon(R.drawable.ic_sl_notify)
                .setContentTitle(notice.title)
                .setContentText(notice.text)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setContentIntent(enable)
                .build(),
        )
    }

    private fun enable(address: String) {
        val adapter = getSystemService(android.bluetooth.BluetoothManager::class.java).adapter
        val device = adapter.getRemoteDevice(address)
        Devices.setEnabled(this, address, name(device), true)
        // Blocks Android Auto and restores the records before the device is dialled.
        bluetooth.refreshRecord()
        offered.remove(address.uppercase())
        getSystemService(NotificationManager::class.java).cancel(address.uppercase(), OFFER_ID)
        NearbyDevices.remove(address, NearbyDevice.State.DISABLED)
        if (holdsOff(device) && sessionDevice == device && session?.endReason == Projection.End.DISCONNECT) {
            resumeAfterClose = device
            return
        }
        if (holdsOff(device) && session == null) {
            resumeDevice(device)
            return
        }
        if (holdsOff(device)) disconnected(null)
        if (session != null) return
        gaveUpOn = null
        cyclesLeft = MAX_CYCLES
        offerWait = OFFER_WAIT_MS
        // A device that offered while disabled won't offer again on this link.
        waitingSince = now() - offerWait
        if (bluetooth.isLinked(device)) renewLink(device) else bluetooth.dial(device)
    }

    private fun disconnect() {
        val device = sessionDevice ?: recoveringDevice ?: return
        cancelAttempts()
        resumeAfterClose = null
        disconnected(Disconnected(device.address))
        NearbyDevices.put(NearbyDevice(device.address, shown(device), NearbyDevice.State.DISCONNECTED))
        // Keep the slot until the old display, audio and WiFi have all been released.
        session?.stop() ?: bluetooth.closeChannels()
        endEarlyWifi()
        wifi.leaveUnclaimed()
        waitingSince = now()
        status(WAITING)
    }

    /** A Live Update while streaming: top of the shade, with a status bar chip. */
    private fun promote(on: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) return
        if (Build.VERSION.SDK_INT_FULL < Build.VERSION_CODES_FULL.BAKLAVA_1) return
        synchronized(notification) {
            notification.setRequestPromotedOngoing(on)
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, notification.build())
        }
    }

    /** [retryable] adds a Retry action. */
    fun status(text: String, retryable: Boolean = false) {
        Log.i(TAG, "Status: $text")
        SessionStatus.current = Status(text, retryable)
        storeStatus(text, retryable)
        show()
    }

    private fun storeStatus(text: String, retryable: Boolean) =
        Profiles.global(this).edit().putString("status", text).putBoolean("retryable", retryable).apply()

    /** Shown in place of the status outside a session. */
    private var setupIssues: Loadable<List<String>> = Loadable.Loading

    private var shown: Notice? = null
    private var shownOwner: String? = null
    private var shownEpoch = 0L

    /** Outside a session, mirrors the phone remote's headline and hint. */
    private fun show() = synchronized(notification) {
        val status = SessionStatus.current
        val reconnecting = recoveringDevice?.let { gaveUpOn == null && eligible(it) } == true
        val notice = Notice.of(session != null || reconnecting, applicationInfo.loadLabel(packageManager), status, session?.canRefresh == true) {
            Home.state(
                this, status.text, status.retryable, Bluetooth.turn.paused, setupIssues, Listening.current, Home.enabledDevices(this),
                disconnected = NearbyDevices.disconnected(NearbyDevices.all)?.name,
            )
        }
        val owner = (sessionDevice ?: recoveringDevice)?.address ?: disconnected?.address
        if (notice == shown && shownOwner == owner && shownEpoch == epoch) return
        shownOwner = owner
        shownEpoch = epoch
        shown = notice
        val text = notice.text
        notification.setContentTitle(notice.title).setContentText(text?.substringBefore('\n'))
            .setStyle(text?.takeIf { '\n' in it }?.let { Notification.BigTextStyle().bigText(it) })
            .setActions(
                *notice.actions.map {
                    when (it) {
                        NoticeAction.REFRESH_AV -> action("Refresh A/V", ACTION_REFRESH, 5, sessionDevice?.address)
                        NoticeAction.RECONNECT -> action("Reconnect", ACTION_RECONNECT, 6, sessionDevice?.address ?: disconnected?.address)
                        NoticeAction.DISCONNECT -> action("Disconnect", ACTION_DISCONNECT, 2, sessionDevice?.address ?: recoveringDevice?.address)
                        NoticeAction.USE_SLIPSTREAM -> useSlipstreamAction
                        NoticeAction.RETRY -> retryAction
                        NoticeAction.STOP -> stopAction
                    }
                }.toTypedArray(),
            )
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification.build())
    }

    /** Also covers which devices are enabled. */
    private val setupWatch by lazy { SetupWatch(this, handler, ::checkSetup) }
    private var sharedWatch: SharedWatch<*>? = null

    private fun checkSetup() {
        changed()
        val issues = SetupIssue.of(this)
        setupWatch.recheckIn(SETUP_RECHECK_MS.takeIf { SetupIssue.recheck(issues) })
        setupIssues = setupIssues.updatedBy(issues.map(SetupIssue::blocking))
    }

    /** Failed session times within [FAILURE_WINDOW_MS], oldest first. */
    private val failures = ArrayDeque<Long>()
    /** No connecting before this, after [MAX_FAILURES] failures. */
    private var heldUntil = 0L
    private val endHold = Runnable {
        bluetooth.candidate()?.takeIf(::eligible)?.let(::retryDevice)
    }

    private fun held() = now() < heldUntil

    /** True when [device] has failed too often, holding off connecting for [HOLD_MS]. */
    private fun failed(device: BluetoothDevice): Boolean {
        failures.addLast(now())
        while (now() - failures.first() >= FAILURE_WINDOW_MS) failures.removeFirst()
        if (failures.size < MAX_FAILURES) return false
        Log.i(TAG, "${failures.size} failed sessions in ${FAILURE_WINDOW_MS / 1000} s; holding off")
        failures.clear()
        heldUntil = now() + HOLD_MS
        handler.removeCallbacks(endHold)
        handler.postDelayed(endHold, HOLD_MS)
        status("Couldn't connect to ${shown(device)}; trying again in ${HOLD_MS / 60_000} min", true)
        return true
    }

    /**
     * Why a session can't start: Slipstream mode needs the shell server for the display, and the CFMOTO
     * won't answer until the real Bluetooth address has been read once.
     */
    private fun blocker(): String? {
        val problem = Shell.problem() ?: return null
        return when {
            // Paired, it can start over the device's WiFi before the display opens.
            SlipstreamMode.isOn(this) -> problem.takeUnless { ServerStarter.paired(this) }
            BluetoothAddress.known(this) -> null
            else -> "$problem, and Slipstream hasn't read the phone's Bluetooth address yet"
        }
    }

    /** Posts an alerting notification when blocked; the connection one is silent. */
    private fun blocked(device: BluetoothDevice): Boolean {
        if (held()) return true
        val manager = getSystemService(NotificationManager::class.java)
        val blocker = blocker()
        if (blocker == null) {
            manager.cancel(BLOCKED_ID)
            return false
        }
        status("$blocker; can't connect to ${shown(device)}", true)
        manager.createNotificationChannel(
            NotificationChannel(BLOCKED_CHANNEL, "Can't connect", NotificationManager.IMPORTANCE_HIGH),
        )
        manager.notify(
            BLOCKED_ID,
            Notification.Builder(this, BLOCKED_CHANNEL)
                .setSmallIcon(R.drawable.ic_sl_notify)
                .setContentTitle("Can't connect to ${shown(device)}")
                .setContentText("$blocker. Start it, then retry.")
                .setOnlyAlertOnce(true)
                .setContentIntent(openApp())
                .setActions(retryAction)
                .build(),
        )
        gaveUpOn = device
        return true
    }

    private fun cancelScreenRetry() {
        screenRetry?.let(handler::removeCallbacks)
        screenRetry = null
    }

    /** A failed outbound RFCOMM connect has no silent-channel callback. */
    private fun retryScreen(
        device: BluetoothDevice,
        budget: Reconnects.ScreenRetry = Reconnects.ScreenRetry(now()),
        delay: Long = Reconnects.screenDelay(budget.attempts) ?: RELINK_SETTLE_MS,
    ) {
        cancelScreenRetry()
        val owner = epoch
        screenRetry = Runnable {
            if (owner != epoch) return@Runnable
            screenRetry = null
            if (session != null || gaveUpOn != null || !eligible(device) || blocked(device)) {
                recoveringDevice = null
                return@Runnable
            }
            val current = now()
            val inboundWait = bluetooth.inboundWaitMs(device)
            // Let a legitimate incoming connection finish, even near the overall retry
            // deadline, without renewing the dial budget or waiting forever.
            budget.inboundGrace(current, inboundWait)?.let {
                retryScreen(device, budget, it)
                return@Runnable
            }
            val busy = pendingRelink != null || bluetooth.renewing ||
                bluetooth.dialInProgress || inboundWait != null ||
                getSystemService(AudioManager::class.java).mode != AudioManager.MODE_NORMAL
            when (budget.action(current, busy, bluetooth.isLinked(device))) {
                Reconnects.RetryAction.EXHAUSTED -> {
                    // A hard budget expiry ends our automatic retries, not a live
                    // incoming handshake the peer has already begun.
                    bluetooth.closeIdle(device)
                    gaveUpOn = device
                    status("Couldn't reconnect to ${shown(device)}", true)
                }
                Reconnects.RetryAction.WAIT -> retryScreen(device, budget, 1_000L)
                Reconnects.RetryAction.RESET -> {
                    if (!bluetooth.closeIdle(device)) {
                        retryScreen(device, budget, 1_000L)
                        return@Runnable
                    }
                    relink(device)
                    retryScreen(device, budget.resetStarted(), 1_000L)
                }
                Reconnects.RetryAction.DIAL -> {
                    holdScanning()
                    if (bluetooth.tryDial(device)) {
                        waitingSince = now()
                        status("Reconnecting to ${shown(device)}")
                        Log.i(TAG, "projection stage=rfcomm epoch=$owner attempt=${budget.attempts + 1}")
                        retryScreen(device, budget.dialStarted())
                    } else {
                        retryScreen(device, budget, 1_000L)
                    }
                }
            }
        }.also { handler.postDelayed(it, delay) }
    }

    private fun reconnect(address: String?, identifier: String?) {
        if (!recovery.acceptsAction(address, identifier, epoch, sessionDevice?.address ?: disconnected?.address)) return
        session?.let {
            if (sessionDevice?.address != address) return
            if (it.requestReconnect()) status("Reconnecting")
            return
        }
        val held = NearbyDevices.disconnected(NearbyDevices.all) ?: return
        if (held.address != address || disconnected?.holdsOff(held.address) != true || !Profiles.accepts(this, held.address) ||
            Bluetooth.turn.paused != null
        ) return
        val adapter = getSystemService(android.bluetooth.BluetoothManager::class.java).adapter
        resumeDevice(adapter.getRemoteDevice(held.address))
    }

    private fun resumeDevice(device: BluetoothDevice) {
        if (session != null || !Profiles.accepts(this, device.address) || Bluetooth.turn.paused != null) return
        if (holdsOff(device)) disconnected(null)
        recovery.reset(device.address)
        noEarlyWifi.add(device.address)
        retryDevice(device)
        if (eligible(device)) {
            recoveringDevice = device
            retryScreen(device)
        }
    }

    private fun retry() {
        val device = gaveUpOn ?: bluetooth.candidate()
        if (device != null && session == null) {
            if (holdsOff(device) && !recovery.blocked(device.address)) return
            recovery.reset(device.address)
            if (holdsOff(device)) disconnected(null)
        }
        retryDevice(device)
    }

    private fun retryDevice(device: BluetoothDevice?) {
        if (session != null) return
        cancelAttempts()
        heldUntil = 0
        handler.removeCallbacks(endHold)
        cyclesLeft = MAX_CYCLES
        gaveUpOn = null
        if (device == null || !eligible(device)) {
            status(WAITING)
            return
        }
        status("Trying ${shown(device)} again")
        waitingSince = now()
        cancelRelink()
        holdScanning()
        relink(device)
    }

    private fun relink(device: BluetoothDevice) {
        reset(device) {}
        awaitLink(device) { status(WAITING) }
    }

    /** Runs [missing] if [device] hasn't come back, as it may be off or out of range. */
    private fun awaitLink(device: BluetoothDevice, wait: Long = RELINK_SETTLE_MS, missing: () -> Unit) {
        linkWait?.let(handler::removeCallbacks)
        linkWait = Runnable {
            if (session == null && gaveUpOn == null && pendingRelink == null && eligible(device) &&
                !bluetooth.renewing && !bluetooth.isLinked(device) && !bluetooth.dialledIn(device)
            ) {
                missing()
            }
        }.also { handler.postDelayed(it, wait) }
    }

    /** Catches up with a change; on any thread. */
    private fun changed() {
        handler.removeCallbacks(update)
        handler.post(update)
    }

    /** Runs on each change, and when the first of the waits it leaves is over. */
    private val update: Runnable = Runnable {
        if (!running) return@Runnable
        handler.removeCallbacks(update)
        // Handler timers count uptime; any activity after sleep must also honor elapsed time.
        earlyWifi?.check()
        bluetooth.refreshRecord()
        AndroidAutoBlocker.refresh(this)
        // The phone remote hides the offer while paused.
        if (bluetooth.paused) offered.forEach { getSystemService(NotificationManager::class.java).cancel(it, OFFER_ID) }
        show()
        val waits = if (session == null) awaitDevice() else emptyList()
        (waits + bluetooth.refreshIn()).filterNotNull().minOrNull()?.let { handler.postDelayed(update, maxOf(it, 0L)) }
    }

    /** What's due while there's no session; returns how long until more is. */
    private fun awaitDevice(): List<Long?> {
        disconnected?.let { disconnected(it.next(now(), bluetooth.hasLink(it.address), GONE_MS)) }
        // Linked before the service started, or before it was disabled.
        bluetooth.linked()?.takeUnless { Profiles.accepts(this, it.address) }?.let { offer(it) }
        val linked = bluetooth.candidate()?.takeIf(bluetooth::isLinked)
        return listOf(disconnected?.endsIn(now(), GONE_MS), linked?.let(::renewWhenDue), scanWhenDue(linked != null))
    }

    /** One given up on waits for a relink or Retry. */
    private fun renewWhenDue(device: BluetoothDevice): Long? {
        if (!eligible(device) || recoveringDevice == device || pendingRelink != null || gaveUpOn != null) return null
        val remaining = waitingSince + offerWait - now()
        if (remaining > 0) return remaining
        // The offer deadline is not permission to break a live inbound socket.
        bluetooth.inboundWaitMs(device)?.let { return it }
        renewLink(device)
        return if (gaveUpOn == null && !holdsOff(device)) waitingSince + offerWait - now() else null
    }

    private fun scanWhenDue(linked: Boolean): Long? {
        val wanted = Bluetooth.scanWanted && !linked && !bluetooth.paused
        val quiet = scanQuietUntil - now()
        if (wanted && quiet <= 0) {
            if (now() - lastScan >= Bluetooth.DISCOVERY_INTERVAL_MS) {
                bluetooth.discover()
                lastScan = now()
            }
            return lastScan + Bluetooth.DISCOVERY_INTERVAL_MS - now()
        }
        if (Bluetooth.scanWanted && now() - lastSkipLogged >= Bluetooth.DISCOVERY_INTERVAL_MS) {
            Log.i(TAG, "Not scanning: linked $linked, paused ${bluetooth.paused}, quiet $quiet ms")
            lastSkipLogged = now()
        }
        if (lastScan != 0L) {
            bluetooth.stopDiscovery()
            lastScan = 0
        }
        return quiet.takeIf { wanted }
    }

    /**
     * For a linked device that hasn't dialled iAP: renews the link up to [MAX_CYCLES] times, so a
     * non-CarPlay device can't keep it renewing, then only dials.
     */
    private fun renewLink(device: BluetoothDevice) {
        if (!eligible(device) || session != null || bluetooth.dialledIn(device)) return
        val owner = epoch
        waitingSince = now()
        if (blocked(device)) return
        holdScanning()
        offerWait = minOf(offerWait * 2, OFFER_WAIT_MAX_MS)
        val dial = {
            if (!bluetooth.dialledIn(device)) {
                status("Connecting to ${shown(device)}")
                bluetooth.dial(device) { if (owner == epoch) unused(device) }
            }
        }
        if (cyclesLeft == 0 || bluetooth.renewing) return dial()
        status("Resetting connection to ${shown(device)}")
        reset(device) { renewed ->
            if (session != null) return@reset
            if (!renewed) return@reset dial()
            cyclesLeft--
            status("Connecting to ${shown(device)}")
            // Android reports a reconnect as started, not whether it linked. Dialling links it too.
            awaitLink(device, if (bluetooth.reconnects(device)) RELINK_SETTLE_MS else 0) {
                if (Profiles.accepts(this, device.address) && !holdsOff(device)) bluetooth.dial(device)
                awaitLink(device) { status(WAITING) }
            }
        }
    }

    private fun reset(device: BluetoothDevice, done: (Boolean) -> Unit) {
        // Cycling an ACL can drop an HFP call before AirPlay has any modes to check.
        if (bluetooth.dialledIn(device)) return
        if (getSystemService(AudioManager::class.java).mode != AudioManager.MODE_NORMAL) {
            Log.i(TAG, "projection stage=rfcomm reset=deferred reason=audio_mode")
            return
        }
        resetting = device.address
        val owner = epoch
        bluetooth.renew(device, { owner == epoch && session == null && eligible(device) && !bluetooth.dialledIn(device) }) { renewed ->
            if (owner != epoch || session != null || !eligible(device)) return@renew
            if (!renewed) resetting = null
            if (!bluetooth.dialledIn(device)) done(renewed)
        }
    }

    private fun dialLinked(device: BluetoothDevice) {
        if (session != null || !eligible(device) || bluetooth.dialledIn(device) || blocked(device)) return
        val owner = epoch
        status("Connecting to ${shown(device)}")
        bluetooth.dial(device) { if (owner == epoch) unused(device) }
    }

    private fun cancelDial() {
        pendingDial?.let(handler::removeCallbacks)
        pendingDial = null
    }

    /** [device] neither dialled in nor used the channel we dialled. */
    private fun unused(device: BluetoothDevice) {
        if (session != null || !eligible(device) || !bluetooth.closeIdle(device)) return
        giveUpEarly(device.address)
        PhoneRemoteActivity.failed("Couldn't connect to ${shown(device)}")
        waitingSince = now()
        holdScanning()
        if (!failed(device) && Profiles.accepts(this, device.address)) relinkAfterSession(device)
    }

    private fun refused(device: BluetoothDevice): Boolean {
        if (!Profiles.accepts(this, device.address)) {
            Log.i(TAG, "$device is disabled; refusing it")
            offer(device)
            return true
        }
        if (holdsOff(device)) {
            Log.i(TAG, "$device was disconnected; refusing it")
            return true
        }
        if (!eligible(device)) return true
        val current = session ?: return blocked(device)
        if (device == sessionDevice && !current.streamed) return false
        Log.w(TAG, "Already in a session; refusing $device")
        return true
    }

    private fun opened(socket: BluetoothSocket) {
        if (!bluetooth.awaitingOpen(socket)) return
        if (refused(socket.remoteDevice)) {
            bluetooth.close(socket)
            changed()
        } else {
            bluetooth.listenTo(socket)
        }
    }

    private fun accept(channel: IapChannel) {
        val socket = channel.socket
        if (!bluetooth.tracked(socket)) return
        channel.inboundTiming?.let {
            val dispatched = now()
            Log.i(TAG, "iAP inbound dispatch address=${socket.remoteDevice.address} atMs=$dispatched " +
                "firstByteToDispatchMs=${dispatched - it.firstByteAt} acceptToDispatchMs=${dispatched - it.acceptedAt}")
        }
        if (session != null && socket.remoteDevice == sessionDevice) {
            Log.w(TAG, "${socket.remoteDevice} spoke on a second iAP channel; ignoring it")
            return
        }
        if (refused(socket.remoteDevice)) return bluetooth.close(socket)
        cancelAttempts()
        val device = socket.remoteDevice
        earlyWifi?.let {
            if (it.address == device.address) {
                it.window.promote(now(), bluetooth.inboundWaitMs(device))
                it.check()
            } else giveUpEarly(it.address)
        }
        offerWait = OFFER_WAIT_MS
        holdScanning()
        status("Connecting to ${shown(device)}")
        Profiles.connecting(this, device.address, name(device))
        val address = BluetoothAddress.read(this)
        Reports.log("Phone's Bluetooth address: ${address.summary()}")
        val started = Session(this, handler, channel, wifi, { status(it) }, ::promote) { ended ->
            if (session !== ended) return@Session
            bluetooth.closeChannels()
            val unauthenticated = when {
                !ended.unauthenticated -> null
                address.real == null -> "${shown(device)} refused CarPlay: couldn't read this phone's Bluetooth address"
                else -> "${shown(device)} failed CarPlay authentication"
            }
            if (!ended.streamed && ended.error != null && ended.error != STOPPED) {
                PhoneRemoteActivity.failed(unauthenticated ?: ended.failure ?: "Couldn't connect to ${shown(device)}")
            }
            session = null
            sessionDevice = null
            endEarlyWifi()
            wifi.leaveUnclaimed()
            val adapter = Reconnects.recoverScreen(name(device), ended.streamed, ended.error, ended.reconnectRequested)
            val recover = ended.streamed || ended.endReason == Projection.End.TRANSPORT ||
                ended.endReason == Projection.End.ENCODER || recovery.recovering(device.address)
            // An early WiFi join can strand the adapter without an iAP invitation.
            if (ended.stable && !adapter) noEarlyWifi.remove(device.address) else noEarlyWifi.add(device.address)
            Profiles.disconnected(this)
            show()
            waitingSince = now()
            holdScanning()
            if (ended.endReason == Projection.End.DISCONNECT || !running) {
                status(WAITING)
                if (resumeAfterClose == device && running) {
                    resumeAfterClose = null
                    resumeDevice(device)
                }
                return@Session
            }
            if (unauthenticated != null) {
                recovery.deny(device.address)
                gaveUpOn = device
                status(unauthenticated, true)
                return@Session
            }
            if (!eligible(device)) {
                status(WAITING)
                return@Session
            }
            if (ended.stable) {
                cyclesLeft = MAX_CYCLES
                failures.clear()
            } else if (!recover && ended.error != STOPPED && failed(device)) {
                return@Session
            }
            // A device that stays linked after a session only dials iAP on a fresh link.
            val switchingOff = ended.closedByDevice && !bluetooth.hasLink(device.address)
            if (recover) {
                val delay = recovery.retryAfter(device.address, ended.stable || ended.reconnectRequested,
                    kotlin.random.Random.nextLong(501))
                if (delay == null) {
                    gaveUpOn = device
                    status("Couldn't keep the connection to ${shown(device)}", true)
                    return@Session
                }
                val wait = if (switchingOff && !adapter) maxOf(delay, SWITCH_OFF_MS) else delay
                Log.i(TAG, "projection stage=rejoin epoch=$epoch stable=${ended.stable} waitMs=$wait")
                recoveringDevice = device
                noEarlyWifi.add(device.address)
                relinkAfterSession(device, wait)
            } else {
                relinkAfterSession(device, if (switchingOff) SWITCH_OFF_MS else 0L)
            }
        }
        // Publish the device before the volatile session for listener-thread spare checks.
        sessionDevice = device
        session = started
        show()
        try {
            started.start(bluetooth.name(), address.real ?: bluetooth.placeholderAddress(), codec())
        } catch (e: IOException) {
            Log.e(TAG, "Could not start a session", e)
            PhoneRemoteActivity.failed("Couldn't connect to ${shown(device)}")
            bluetooth.closeChannels()
            session = null
            sessionDevice = null
            endEarlyWifi()
            wifi.leaveUnclaimed()
            Profiles.disconnected(this)
            if (eligible(device) && !failed(device)) relinkAfterSession(device)
            show()
        }
    }

    /** After [wait] ms at least, and rate-limited so fast-failing sessions can't cycle the link nonstop. */
    private fun relinkAfterSession(device: BluetoothDevice, wait: Long = 0L) {
        while (relinks.isNotEmpty() && now() - relinks.first() >= RELINK_WINDOW_MS) relinks.removeFirst()
        val limit = if (relinks.size < MAX_RELINKS) 0L else relinks.first() + RELINK_WINDOW_MS - now()
        val delay = maxOf(limit, wait)
        if (limit > wait) status("Trying ${shown(device)} again in ${(limit + 999) / 1000} s") else if (wait > 0) status(WAITING)
        cancelRelink()
        val due = now() + delay
        val inboundGraceUntil = due + InboundIapWindow.WAIT_MS
        val relink = object : Runnable {
            override fun run() {
                if (pendingRelink !== this) return
                if (session != null || !eligible(device)) {
                    pendingRelink = null
                    recoveringDevice = null
                    return
                }
                // A relink was scheduled before the accessory opened its channel.
                // Preserve that channel rather than counting or cycling an ACL.
                val inbound = bluetooth.inboundWaitMs(device)
                if (inbound != null) {
                    val grace = inboundGraceUntil - now()
                    if (grace > 0) {
                        handler.postDelayed(this, minOf(inbound, grace))
                    } else {
                        // Repeated arrivals cannot hold this relink timer forever.
                        // Continue the bounded recovery without cycling a live ACL.
                        pendingRelink = null
                        if (recoveringDevice == device) retryScreen(device, Reconnects.ScreenRetry(due), 1_000L)
                        else changed()
                    }
                    return
                }
                pendingRelink = null
                relinks.addLast(now())
                status("Resetting connection to ${shown(device)}")
                if (!bluetooth.isLinked(device) || recoveringDevice != device) relink(device)
                if (recoveringDevice == device) retryScreen(device)
            }
        }
        pendingRelink = relink
        handler.postDelayed(relink, delay)
    }

    private fun cancelRelink() {
        pendingRelink?.let(handler::removeCallbacks)
        pendingRelink = null
    }

    private fun codec() = when (Profiles.setting(this, "codec", "auto")) {
        "h264" -> Native.CODEC_H264
        "hevc" -> Native.CODEC_HEVC
        else -> Native.CODEC_AUTO
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                SlipstreamMode.setListening(this, false)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RETRY -> handler.post(::retry)
            ACTION_REFRESH -> handler.post {
                if (recovery.acceptsAction(intent.getStringExtra(EXTRA_ADDRESS), intent.identifier, epoch, sessionDevice?.address)) {
                    session?.refreshProjection()
                }
            }
            ACTION_RECONNECT -> handler.post { reconnect(intent.getStringExtra(EXTRA_ADDRESS), intent.identifier) }
            ACTION_DISCONNECT -> handler.post {
                val target = sessionDevice?.address ?: recoveringDevice?.address
                if (intent.identifier == null ||
                    recovery.acceptsAction(intent.getStringExtra(EXTRA_ADDRESS), intent.identifier, epoch, target)
                ) {
                    PhoneRemoteActivity.home()
                    disconnect()
                }
            }
            ACTION_ENABLE -> intent.getStringExtra(EXTRA_ADDRESS)?.let { address -> handler.post { enable(address) } }
            ACTION_USE_SLIPSTREAM -> handler.post {
                Bluetooth.turn.paused?.let {
                    enable(it.address)
                    AndroidAutoBlocker.takeBack(this)
                }
                changed()
            }
        }
        // Listens until turned off.
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        Listening.set(this, Loadable.Loading)
        handler.removeCallbacks(update)
        cancelDial()
        cancelRelink()
        handler.post {
            cancelAttempts()
            handler.removeCallbacks(endHold)
            sharedWatch?.stop()
            setupWatch.stop()
            disconnected(null)
            endEarlyWifi()
            // Cleared first so the session's end callback doesn't relink.
            val stopping = session
            session = null
            if (stopping != null) Profiles.disconnected(this)
            stopping?.stop()
            bluetooth.stop()
            AndroidAutoBlocker.refresh(this)
            wifi.leave()
            // After the WiFi is released.
            exitUnlessShown()
            thread.quitSafely()
        }
        super.onDestroy()
    }

    /** Drops the native session, listeners and network requests with the process. */
    private fun exitUnlessShown() {
        PhoneRemoteActivity.close()
        AccessoryWifi.afterShell {
            Shell.unbind()
            Handler(Looper.getMainLooper()).postDelayed({
                // Disabling clears the switch first.
                if (!running && SlipstreamMode.isListening(this)) {
                    Listening.failed(applicationContext, "Slipstream stopped", "Android stopped it")
                }
                val state = ActivityManager.RunningAppProcessInfo()
                ActivityManager.getMyMemoryState(state)
                if (state.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE) {
                    return@postDelayed
                }
                LogFiles.stop()
                Process.killProcess(Process.myPid())
            }, EXIT_GRACE_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
