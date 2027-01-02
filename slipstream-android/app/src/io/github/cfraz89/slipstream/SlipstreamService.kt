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
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import io.github.cfraz89.slipstream.aa.AndroidAuto
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

/** Waits for a device, gets an iAP channel from it, and runs one session at a time. */
class SlipstreamService : Service() {
    companion object {
        private const val TAG = "slipstream"
        const val CHANNEL = "slipstream"
        const val RIDE_CHANNEL = "ride"
        const val NOTIFICATION_ID = 1
        /** Turns Slipstream off. */
        const val ACTION_STOP = "io.github.cfraz89.slipstream.STOP"
        const val ACTION_RETRY = "io.github.cfraz89.slipstream.RETRY"
        private const val ACTION_REFRESH = "io.github.cfraz89.slipstream.REFRESH_AV"
        internal const val ACTION_RECONNECT = "io.github.cfraz89.slipstream.RECONNECT"
        /** Ends the session and holds its device off; see [UntilGone]. */
        const val ACTION_DISCONNECT = "io.github.cfraz89.slipstream.DISCONNECT"
        /** Drops a [Fault.ONE_OFF]. */
        const val ACTION_DISMISS = "io.github.cfraz89.slipstream.DISMISS"
        /** Gives up connecting to [EXTRA_ADDRESS] and holds it off [UntilGone]. */
        const val ACTION_CANCEL = "io.github.cfraz89.slipstream.CANCEL"
        /** Connects to [EXTRA_ADDRESS], leaving its Autoconnect as it is. */
        const val ACTION_CONNECT = "io.github.cfraz89.slipstream.CONNECT"
        /** Turns [EXTRA_ADDRESS]'s Autoconnect on, connecting to it if it's linked. */
        const val ACTION_AUTOCONNECT = "io.github.cfraz89.slipstream.AUTOCONNECT"
        /** Ends anything under way with [EXTRA_ADDRESS], which is being removed. */
        const val ACTION_FORGET = "io.github.cfraz89.slipstream.FORGET"
        const val EXTRA_ADDRESS = "io.github.cfraz89.slipstream.ADDRESS"
        /** Connects to the device left to Android Auto, taking it back. */
        const val ACTION_USE_SLIPSTREAM = "io.github.cfraz89.slipstream.USE_SLIPSTREAM"
        val WAITING = wording(R.string.status_waiting)
        val STARTING = wording(R.string.status_starting)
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
        /** For [UntilGone]. */
        private const val GONE_MS = 30_000L
        private const val MAX_CYCLES = 2
        /** Per [RELINK_WINDOW_MS]. */
        private const val MAX_RELINKS = 3
        private const val RELINK_WINDOW_MS = 30_000L
        private const val RELINK_SETTLE_MS = 15_000L
        private const val MANUAL_TARGET_MS = 60_000L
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

        fun createChannels(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.channel_connection), NotificationManager.IMPORTANCE_LOW),
            )
            // Lock screens can filter low importance even when Android promotes a Live Update.
            manager.createNotificationChannel(
                NotificationChannel(RIDE_CHANNEL, context.getString(R.string.channel_ride), NotificationManager.IMPORTANCE_DEFAULT).apply {
                    setSound(null, null)
                    enableVibration(false)
                },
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

        /** [action] on the device at [address]. */
        fun intent(context: Context, action: String, address: String): Intent =
            Intent(context, SlipstreamService::class.java).setAction(action).putExtra(EXTRA_ADDRESS, address)

        /** For notifications. Extras don't tell pending intents apart, so the request code does. */
        fun connect(context: Context, address: String): PendingIntent = PendingIntent.getService(
            context, address.uppercase().hashCode(), intent(context, ACTION_CONNECT, address),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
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
    @Volatile private var epoch = SystemClock.elapsedRealtimeNanos()
    private var recoveringDevice: BluetoothDevice? = null
    private var resumeAfterClose: BluetoothDevice? = null

    private fun eligible(device: BluetoothDevice) =
        running && SlipstreamMode.isListening(this) && Profiles.accepts(this, device.address) &&
            !holdsOff(device) && !held() && !recovery.blocked(device.address) && Bluetooth.turn.paused == null &&
            bluetooth.manualAllows(device.address)

    private fun selectManual(device: BluetoothDevice) {
        cancelAttempts()
        bluetooth.selectManualTarget(device.address, now() + MANUAL_TARGET_MS)
        Devices.once?.takeUnless { it.isFor(device.address) }?.let { once(null) }
        earlyWifi?.takeUnless { it.address == device.address }?.let { giveUpEarly(it.address) }
        holdScanning()
        changed()
    }

    private fun cancelAttempts() {
        epoch++
        bluetooth.cancelRenewals()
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
    /** By hand, or for failing authentication, so left alone. */
    private var disconnected: UntilGone? = null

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

    private fun once(next: UntilGone?) {
        if (Devices.once == next) return
        Devices.once = next
        changed()
    }

    /** Lets [device] connect, for now if its Autoconnect is off. */
    private fun allow(device: BluetoothDevice) {
        if (!Devices.enabled(this, device.address)) once(UntilGone(device.address))
        // Blocks Android Auto and restores the records before the device is dialled.
        bluetooth.refreshRecord()
        AndroidAutoBlocker.refresh(this)
    }

    /** End only the selection owned by this handler attempt. A same-address
     * selection made later has a different identity (and a different epoch).
     */
    private fun endManualFailure(
        device: BluetoothDevice,
        owner: Long = epoch,
        selection: ManualIapTarget? = bluetooth.manualSelection(),
        preserveInbound: Boolean = Devices.enabled(this, device.address),
    ): Boolean {
        if (owner != epoch || selection == null || !selection.address.equals(device.address, ignoreCase = true)) return false
        if (!bluetooth.clearManualTarget(cancel = true, expected = selection)) return false
        cancelAttempts()
        bluetooth.closeTarget(device, preserveInbound)
        return true
    }

    /** Whether [device] was only allowed for now, which is over. */
    private fun endOnce(device: BluetoothDevice): Boolean {
        if (!Devices.isOnce(device.address)) return false
        // The user knows it's there.
        if (bluetooth.hasLink(device.address)) offered.add(device.address.uppercase())
        once(null)
        val endedManual = endManualFailure(device)
        // Priority may have expired already, but a revoked one-shot must also
        // release its dial slot. Keep unrelated devices' inbound reservations.
        if (!endedManual && !Devices.enabled(this, device.address)) bluetooth.closeTarget(device)
        return true
    }

    private fun disconnected(next: UntilGone?) {
        val before = disconnected
        disconnected = next
        if (before != next) changed()
        if (before == null || before.address == next?.address) return
        Log.i(TAG, "No longer holding off ${before.address}")
        NearbyDevices.remove(before.address, NearbyDevice.State.DISCONNECTED)
    }

    private fun holdsOff(device: BluetoothDevice) = disconnected?.isFor(device.address) == true

    private fun nameActions() {
        stopAction = action(getString(R.string.disable), ACTION_STOP, 0)
        retryAction = action(getString(R.string.retry), ACTION_RETRY, 1)
        useSlipstreamAction = action(getString(HomeAction.USE_SLIPSTREAM.label), ACTION_USE_SLIPSTREAM, 4)
    }

    /** The language may have changed. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        createChannels(this)
        synchronized(notification) {
            nameActions()
            shown = null
        }
        show()
    }

    override fun onCreate() {
        super.onCreate()
        Profiles.global(this).edit().putBoolean("linked", false).apply()
        LogFiles.start(this)
        createChannels(this)
        nameActions()
        notification = Notification.Builder(this, CHANNEL)
            .setContentTitle(applicationInfo.loadLabel(packageManager))
            .setContentText(STARTING.text(this))
            .setSmallIcon(R.drawable.ic_sl_notify)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(openApp())
            .setActions(stopAction)
        startForeground(NOTIFICATION_ID, notification.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        running = true
        storeStatus(WAITING, false)
        // From a session the app died in.
        thread(name = "slipstream-theme") { PhoneTheme.giveBack(this) }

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
            // Handlers don't run while the phone sleeps, so this may be the first check since it left.
            if (holdsOff(device)) disconnected(disconnected?.next(now(), true, GONE_MS))
            if (session == null && Devices.isOnce(device.address)) once(Devices.once?.next(now(), false, GONE_MS))
            if (!Profiles.accepts(this, device.address)) {
                offer(device)
                return@setOnDeviceLinked
            }
            if (held()) return@setOnDeviceLinked
            if (session != null || !eligible(device)) return@setOnDeviceLinked
            if (recoveringDevice != null && recoveringDevice != device) cancelAttempts()
            gaveUpOn = null
            waitingSince = now()
            offerWait = OFFER_WAIT_MS
            status(wording(R.string.status_connecting, shown(device)), device = device)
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
            // A late unlink from the device whose attempt was superseded must not
            // cancel the selected target's pending dial or replace its status.
            val selected = bluetooth.manualAllows(device.address)
            if (selected) cancelDial()
            earlyWifi?.takeIf { it.address == device.address }?.let {
                it.window.unlinked(now(), EARLY_WIFI_UNLINKED_MS)
                it.check()
            }
            val address = device.address.uppercase()
            if (holdsOff(device)) disconnected(disconnected?.next(now(), false, GONE_MS))
            if (offered.remove(address)) withdrawOffer(address)
            if (selected && session == null && gaveUpOn == null && !bluetooth.renewing && !held()) status(WAITING)
        }
        handler.post {
            Profiles.migrate(this)
            bluetooth.start()
            waitingSince = now()
            setupWatch.start()
            sharedWatch = SharedWatch(
                handler,
                { listOf(Bluetooth.scanWanted, Bluetooth.turn, NearbyDevices.all, Listening.current, rideScreen()) },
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
        this, 0, PhoneRemoteActivity.openIntent(this), PendingIntent.FLAG_IMMUTABLE,
    )

    private fun shown(device: BluetoothDevice): String = Devices.title(this, device.address, name(device))

    private fun withdrawOffer(address: String) {
        NearbyDevices.remove(address, NearbyDevice.State.DISABLED)
        getSystemService(NotificationManager::class.java).cancel(address.uppercase(), OFFER_ID)
    }

    /** A device without Autoconnect wants to connect: shown in the app, and notified once per link. */
    private fun offer(device: BluetoothDevice) {
        if (Profiles.accepts(this, device.address) || holdsOff(device)) return
        val notice = DeviceNotice.of(device.address, shown(device))
        val name = name(device)
        Devices.seen(this, notice.address, name)
        NearbyDevices.put(NearbyDevice(notice.address, shown(device), NearbyDevice.State.DISABLED))
        if (!offered.add(notice.address)) return
        Log.i(TAG, "$name has Autoconnect off; offering to connect it")
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(OFFER_CHANNEL, getString(R.string.channel_new_devices),NotificationManager.IMPORTANCE_HIGH),
        )
        manager.notify(
            notice.tag,
            OFFER_ID,
            Notification.Builder(this, OFFER_CHANNEL)
                .setSmallIcon(R.drawable.ic_sl_notify)
                .setContentTitle(notice.title.text(this))
                .setContentText(notice.text.text(this))
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setContentIntent(connect(this, notice.address))
                .build(),
        )
    }

    private fun remote(address: String): BluetoothDevice =
        getSystemService(android.bluetooth.BluetoothManager::class.java).adapter.getRemoteDevice(address)

    private fun autoconnect(address: String) {
        val device = remote(address)
        Devices.setEnabled(this, address, name(device), true)
        if (Devices.isOnce(address)) once(null)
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
        if (session == null && bluetooth.isLinked(device)) connect(address)
    }

    private fun forget(address: String) {
        if (sessionDevice?.address.equals(address, ignoreCase = true)) {
            disconnect()
            resumeAfterClose = null
        }
        if (Devices.isOnce(address)) once(null)
        if (disconnected?.isFor(address) == true) disconnected(null)
        withdrawOffer(address)
        if (session != null) return
        if (bluetooth.manualAddress().equals(address, ignoreCase = true) ||
            recoveringDevice?.address.equals(address, ignoreCase = true) || SessionStatus.current.address?.equals(address, ignoreCase = true) == true) {
            if (!bluetooth.manualAllows(address)) return
            bluetooth.clearManualTarget(cancel = true)
            cancelAttempts()
            bluetooth.closeTarget(remote(address))
            gaveUpOn = null
            status(WAITING)
        } else if (gaveUpOn?.address.equals(address, ignoreCase = true)) {
            gaveUpOn = null
            status(WAITING)
        } else changed()
    }

    private fun connect(address: String) {
        val device = remote(address)
        withdrawOffer(address)
        if (session != null) {
            if (sessionDevice == device && session?.endReason == Projection.End.DISCONNECT) {
                allow(device)
                resumeAfterClose = device
            }
            return
        }
        PhoneRemoteActivity.clearConnectionFailure()
        selectManual(device)
        if (holdsOff(device)) {
            allow(device)
            resumeDevice(device)
            return
        }
        recovery.reset(device.address)
        heldUntil = 0
        handler.removeCallbacks(endHold)
        allow(device)
        gaveUpOn = null
        cyclesLeft = MAX_CYCLES
        offerWait = OFFER_WAIT_MS
        // A device that was refused won't dial again on this link.
        waitingSince = now() - offerWait
        if (!eligible(device)) {
            // ACTION_USE_SLIPSTREAM can still be waiting for Android Auto to relinquish
            // its turn. This is transient, not the end of the user's one-shot allowance.
            if (Bluetooth.turn.paused == null) {
                endManualFailure(device)
                endOnce(device)
            }
            return status(WAITING)
        }
        if (bluetooth.dialledIn(device)) return status(wording(R.string.status_connecting, shown(device)), device = device)
        if (bluetooth.isLinked(device)) return renewLink(device)
        cancelRelink()
        status(wording(R.string.status_connecting, shown(device)), device = device)
        val owner = epoch
        val selection = bluetooth.manualSelection()
        bluetooth.dial(device) { if (owner == epoch) unused(device) }
        awaitLink(device) {
            PhoneRemoteActivity.connectionFailed(device.address, wording(R.string.no_answer))
            endManualFailure(device, owner, selection)
            endOnce(device)
            status(WAITING)
        }
    }

    private fun disconnect() {
        val device = sessionDevice ?: bluetooth.manualAddress()?.let(::remote) ?: recoveringDevice ?: return
        bluetooth.clearManualTarget(cancel = true)
        cancelAttempts()
        resumeAfterClose = null
        endOnce(device)
        disconnected(UntilGone(device.address))
        NearbyDevices.put(NearbyDevice(device.address, shown(device), NearbyDevice.State.DISCONNECTED))
        // Keep the slot until the old display, audio and WiFi have all been released.
        session?.stop() ?: bluetooth.closeChannels()
        endEarlyWifi()
        wifi.leaveUnclaimed()
        waitingSince = now()
        status(WAITING)
    }

    private fun cancel(address: String) {
        PhoneRemoteActivity.clearConnectionFailure()
        session?.let {
            // It may have started streaming since the tap.
            if (sessionDevice?.address.equals(address, ignoreCase = true) && !it.streamed) disconnect()
            return
        }
        val device = remote(address)
        if (!bluetooth.manualAllows(device.address)) return
        if (bluetooth.manualAddress() != device.address && recoveringDevice != device &&
            SessionStatus.current.address?.equals(address, ignoreCase = true) != true) return
        Log.i(TAG, "Connecting to ${name(device)} cancelled")
        bluetooth.clearManualTarget(cancel = true)
        cancelAttempts()
        endOnce(device)
        disconnected(UntilGone(device.address))
        if (bluetooth.hasLink(device.address)) {
            NearbyDevices.put(NearbyDevice(device.address, shown(device), NearbyDevice.State.DISCONNECTED))
        }
        bluetooth.closeChannels()
        if (earlyWifi?.address.equals(device.address, ignoreCase = true)) {
            endEarlyWifi()
            wifi.leaveUnclaimed()
        }
        waitingSince = now()
        status(WAITING)
    }

    fun status(text: Wording, fault: Fault? = null, device: BluetoothDevice? = sessionDevice) {
        Log.i(TAG, "Status: ${text.text(inEnglish())}")
        SessionStatus.current = Status(text, fault, device?.address)
        storeStatus(text, retryable = fault != null)
        show()
    }

    /** The tile observes it. */
    private fun storeStatus(text: Wording, retryable: Boolean) =
        Profiles.global(this).edit().putString("status", text.text(inEnglish())).putBoolean("retryable", retryable).apply()

    /** Shown in place of the status outside a session. */
    private var setupIssues: Loadable<List<Wording>> = Loadable.Loading

    private fun rideScreen() = RideScreen.of(Shell.seen, Dash.isOpen, AndroidAuto.active)

    private var shown: Notice? = null
    private var shownOwner: String? = null
    private var shownEpoch = 0L

    /** Outside a session, mirrors the phone remote's headline and hint. */
    private fun show(): Unit = synchronized(notification) {
        val status = SessionStatus.current
        val reconnecting = recoveringDevice?.let { gaveUpOn == null && eligible(it) } == true
        val app = Wording.Plain(applicationInfo.loadLabel(packageManager).toString())
        val device = sessionDevice?.let { Home.device(this, it.address, name(it)) }
        val notice = Notice.of(session?.videoState, app, status, device, rideScreen(), { Taskbar.label(this, it) }, session?.canRefresh == true, reconnecting) {
            Home.state(
                this, status.text, status.fault, Bluetooth.turn.paused, setupIssues, Listening.current, Home.devices(this),
                disconnected = NearbyDevices.disconnected(NearbyDevices.all)?.name,
            )
        }
        val owner = (sessionDevice ?: recoveringDevice)?.address ?: disconnected?.address
        if (notice == shown && shownOwner == owner && shownEpoch == epoch) return@synchronized
        shownOwner = owner
        shownEpoch = epoch
        shown = notice
        notification.setActions(
            *notice.actions.map {
                when (it) {
                    NoticeAction.RefreshAv -> action(getString(R.string.projection_refresh), ACTION_REFRESH, 5, sessionDevice?.address)
                    NoticeAction.Reconnect -> action(getString(R.string.projection_reconnect), ACTION_RECONNECT, 6, sessionDevice?.address ?: disconnected?.address)
                    NoticeAction.Disconnect -> action(getString(R.string.disconnect), ACTION_DISCONNECT, 2, sessionDevice?.address ?: recoveringDevice?.address)
                    NoticeAction.UseSlipstream -> useSlipstreamAction
                    NoticeAction.Retry -> retryAction
                    NoticeAction.Stop -> stopAction
                }
            }.toTypedArray(),
        )
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification.buildNotice(this, notice))
    }

    /** Also covers which devices autoconnect. */
    private val setupWatch by lazy { SetupWatch(this, handler, ::checkSetup) }
    private val serverWifi by lazy {
        ServerWifi(getSystemService(ConnectivityManager::class.java), handler) { ServerStarter.wifiAvailable(this) }
    }
    private var sharedWatch: SharedWatch<*>? = null

    private fun checkSetup() {
        changed()
        BluetoothNames.update(applicationContext)
        val issues = SetupIssue.of(this)
        serverWifi.watch(ServerStarter.paired(this) && Server.current() == null)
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
        endManualFailure(device)
        endOnce(device)
        handler.removeCallbacks(endHold)
        handler.postDelayed(endHold, HOLD_MS)
        status(wording(R.string.status_holding, shown(device), HOLD_MS / 60_000), Fault.LASTING)
        return true
    }

    /**
     * Why a session can't start: Slipstream mode needs the shell server for the display, and the CFMOTO
     * won't answer until the real Bluetooth address has been read once.
     */
    private fun blocker(): Wording? {
        val problem = Shell.problem() ?: return null
        return when {
            // Paired, it can start over the device's WiFi before the display opens.
            SlipstreamMode.isOn(this) -> problem.takeUnless { ServerStarter.paired(this) }
            BluetoothAddress.known(this) -> null
            else -> wording(R.string.bluetooth_address_unread, problem)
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
        status(wording(R.string.status_blocked, shown(device), blocker), Fault.LASTING)
        manager.createNotificationChannel(
            NotificationChannel(BLOCKED_CHANNEL, getString(R.string.channel_blocked),NotificationManager.IMPORTANCE_HIGH),
        )
        manager.notify(
            BLOCKED_ID,
            Notification.Builder(this, BLOCKED_CHANNEL)
                .setSmallIcon(R.drawable.ic_sl_notify)
                .setContentTitle(getString(R.string.cant_connect_to, shown(device)))
                .setContentText(getString(R.string.start_then_retry, blocker.text(this)))
                .setOnlyAlertOnce(true)
                .setContentIntent(openApp())
                .setActions(retryAction)
                .build(),
        )
        gaveUpOn = device
        endManualFailure(device)
        endOnce(device)
        return true
    }

    private fun dismiss() {
        if (SessionStatus.current.fault != Fault.ONE_OFF) return
        gaveUpOn = null
        status(WAITING)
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
                    val inbound = !bluetooth.closeIdle(device)
                    gaveUpOn = device
                    endManualFailure(device, preserveInbound = inbound || Devices.enabled(this, device.address))
                    if (!inbound) endOnce(device)
                    status(Wording.Plain("Couldn't reconnect to ${shown(device)}"), Fault.ONE_OFF, device)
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
                        status(Wording.Plain("Reconnecting to ${shown(device)}"), device = device)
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
            if (it.requestReconnect()) status(Wording.Plain("Reconnecting"))
            return
        }
        val held = NearbyDevices.disconnected(NearbyDevices.all) ?: return
        if (held.address != address || disconnected?.isFor(held.address) != true || !Profiles.accepts(this, held.address) ||
            Bluetooth.turn.paused != null
        ) return
        val adapter = getSystemService(android.bluetooth.BluetoothManager::class.java).adapter
        resumeDevice(adapter.getRemoteDevice(held.address))
    }

    private fun resumeDevice(device: BluetoothDevice) {
        if (session != null || !Profiles.accepts(this, device.address) || Bluetooth.turn.paused != null) return
        if (bluetooth.manualAddress() != device.address) selectManual(device)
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
        PhoneRemoteActivity.clearConnectionFailure()
        val device = bluetooth.manualAddress()?.let(::remote) ?: gaveUpOn ?: bluetooth.candidate()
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
            if (Bluetooth.turn.paused == null) device?.let {
                endManualFailure(it)
                endOnce(it)
            }
            status(WAITING)
            return
        }
        allow(device)
        status(wording(R.string.status_trying, shown(device)), device = device)
        waitingSince = now()
        cancelRelink()
        holdScanning()
        relink(device)
    }

    private fun relink(device: BluetoothDevice) {
        reset(device) {}
        awaitLink(device) {
            // Screen recovery has its own bounded retry budget. A plain manual
            // relink with no remaining attempt must relinquish its priority.
            if (recoveringDevice != device && endManualFailure(device)) endOnce(device)
            status(WAITING)
        }
    }

    /** Runs [missing] if [device] hasn't come back, as it may be off or out of range. */
    private fun awaitLink(device: BluetoothDevice, wait: Long = RELINK_SETTLE_MS, missing: () -> Unit) {
        linkWait?.let(handler::removeCallbacks)
        val owner = epoch
        linkWait = Runnable {
            if (owner == epoch && session == null && gaveUpOn != device && pendingRelink == null && eligible(device) &&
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
        if (bluetooth.manualWaitMs() == 0L || bluetooth.paused) bluetooth.clearManualTarget(cancel = true)
        // The phone remote hides the offer while paused.
        if (bluetooth.paused) offered.forEach { getSystemService(NotificationManager::class.java).cancel(it, OFFER_ID) }
        show()
        val waits = if (session == null) awaitDevice() else emptyList()
        (waits + bluetooth.refreshIn() + bluetooth.manualWaitMs()).filterNotNull().minOrNull()?.let { handler.postDelayed(update, maxOf(it, 0L)) }
    }

    /** What's due while there's no session; returns how long until more is. */
    private fun awaitDevice(): List<Long?> {
        disconnected?.let { disconnected(it.next(now(), bluetooth.hasLink(it.address), GONE_MS)) }
        Devices.once?.let {
            val next = it.next(now(), bluetooth.hasLink(it.address), GONE_MS)
            if (next == null) endOnce(remote(it.address)) else once(next)
        }
        // Linked before the service started, or before its Autoconnect went off.
        bluetooth.linked()?.takeIf { it.bondState == BluetoothDevice.BOND_BONDED }?.let(::offer)
        val linked = bluetooth.candidate()?.takeIf(bluetooth::isLinked)
        return listOf(disconnected?.endsIn(now(), GONE_MS), Devices.once?.endsIn(now(), GONE_MS), linked?.let(::renewWhenDue), scanWhenDue(linked != null))
    }

    /** One given up on waits for a relink or Retry. */
    private fun renewWhenDue(device: BluetoothDevice): Long? {
        if (!eligible(device) || recoveringDevice == device || pendingRelink != null || gaveUpOn == device) return null
        val remaining = waitingSince + offerWait - now()
        if (remaining > 0) return remaining
        // The offer deadline is not permission to break a live inbound socket.
        bluetooth.inboundWaitMs(device)?.let { return it }
        renewLink(device)
        return if (gaveUpOn != device && !holdsOff(device)) waitingSince + offerWait - now() else null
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
            if (owner == epoch && session == null && eligible(device) && !bluetooth.dialledIn(device)) {
                status(wording(R.string.status_connecting, shown(device)), device = device)
                bluetooth.dial(device) { if (owner == epoch) unused(device) }
            }
        }
        if (cyclesLeft == 0 || bluetooth.renewing) return dial()
        status(wording(R.string.status_resetting, shown(device)), device = device)
        reset(device) { renewed ->
            if (session != null || holdsOff(device)) return@reset
            if (!renewed) return@reset dial()
            cyclesLeft--
            status(wording(R.string.status_connecting, shown(device)), device = device)
            // Android reports a reconnect as started, not whether it linked. Dialling links it too.
            awaitLink(device, if (bluetooth.reconnects(device)) RELINK_SETTLE_MS else 0) {
                if (owner == epoch && session == null && eligible(device) && !bluetooth.dialledIn(device)) bluetooth.dial(device) { if (owner == epoch) unused(device) }
                awaitLink(device) {
                    if (recoveringDevice != device && endManualFailure(device)) endOnce(device)
                    status(WAITING)
                }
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
        bluetooth.renew(
            device,
            ownerValid = { running && owner == epoch && session == null },
            wanted = { owner == epoch && session == null && eligible(device) && !bluetooth.dialledIn(device) },
        ) { renewed ->
            if (owner != epoch || session != null || !eligible(device)) return@renew
            if (!renewed) resetting = null
            if (!bluetooth.dialledIn(device)) done(renewed)
        }
    }

    private fun dialLinked(device: BluetoothDevice) {
        if (session != null || !eligible(device) || bluetooth.dialledIn(device) || blocked(device)) return
        val owner = epoch
        status(wording(R.string.status_connecting, shown(device)), device = device)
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
        PhoneRemoteActivity.connectionFailed(device.address)
        waitingSince = now()
        holdScanning()
        if (endOnce(device)) return status(WAITING)
        if (!failed(device) && Profiles.accepts(this, device.address)) relinkAfterSession(device)
    }

    private fun refused(device: BluetoothDevice): Boolean {
        if (!Profiles.accepts(this, device.address)) {
            Log.i(TAG, "$device has Autoconnect off; refusing it")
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
        // An eligible peer can initiate a new iAP session after our outbound
        // budget expired without a fresh ACL broadcast. Retire the old give-up
        // latch when the peer actually speaks, not merely when it opens a socket.
        // Recovery's per-device budget and authentication denial remain intact.
        gaveUpOn = null
        val device = socket.remoteDevice
        earlyWifi?.let {
            if (it.address == device.address) {
                it.window.promote(now(), bluetooth.inboundWaitMs(device))
                it.check()
            } else giveUpEarly(it.address)
        }
        offerWait = OFFER_WAIT_MS
        holdScanning()
        PhoneRemoteActivity.clearConnectionFailure()
        status(wording(R.string.status_connecting, shown(device)), device = device)
        Profiles.connecting(this, device.address, name(device))
        val address = BluetoothAddress.read(this)
        Reports.log("Phone's Bluetooth address: ${address.summary()}")
        val started = Session(this, handler, channel, wifi, { status(it) }, { show() }) { ended ->
            if (session !== ended) return@Session
            bluetooth.closeChannels()
            val unauthenticated = when {
                !ended.unauthenticated -> null
                address.real == null -> wording(R.string.refused_carplay, shown(device))
                else -> wording(R.string.failed_authentication, shown(device))
            }
            if (unauthenticated == null && !ended.streamed && ended.error != null && ended.error != STOPPED) {
                PhoneRemoteActivity.connectionFailed(device.address, ended.failure)
            }
            session = null
            sessionDevice = null
            endEarlyWifi()
            wifi.leaveUnclaimed()
            val adapter = Reconnects.recoverScreen(ended.isAutoKit, ended.streamed, ended.error, ended.reconnectRequested)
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
                endOnce(device)
                recovery.deny(device.address)
                gaveUpOn = device
                status(unauthenticated, Fault.ONE_OFF)
                return@Session
            }
            if (!eligible(device)) {
                status(WAITING)
                return@Session
            }
            if (ended.stable) {
                cyclesLeft = MAX_CYCLES
                failures.clear()
            } else if (!recover && endOnce(device)) {
                return@Session status(WAITING)
            } else if (!recover && ended.error != STOPPED && failed(device)) {
                return@Session
            }
            // A device that stays linked after a session only dials iAP on a fresh link.
            // Screen EOF with a present network plus absent ACL suggests power-off,
            // but neither alone establishes its cause; use only to pace this retry.
            val switchingOff = ended.screenClosedWhileWifiPresent && !bluetooth.hasLink(device.address)
            if (recover) {
                val delay = recovery.retryAfter(device.address, ended.stable || ended.reconnectRequested,
                    kotlin.random.Random.nextLong(501))
                if (delay == null) {
                    gaveUpOn = device
                    status(Wording.Plain("Couldn't keep the connection to ${shown(device)}"), Fault.ONE_OFF, device)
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
        // Its link can drop for the whole session.
        if (Devices.isOnce(device.address)) once(UntilGone(device.address))
        session = started
        bluetooth.clearManualTarget()
        show()
        try {
            started.start(bluetooth.name(), address.real ?: bluetooth.placeholderAddress(), codec())
        } catch (e: IOException) {
            Log.e(TAG, "Could not start a session", e)
            PhoneRemoteActivity.connectionFailed(device.address)
            bluetooth.closeChannels()
            session = null
            sessionDevice = null
            endEarlyWifi()
            wifi.leaveUnclaimed()
            Profiles.disconnected(this)
            if (endOnce(device)) status(WAITING) else if (eligible(device) && !failed(device)) relinkAfterSession(device)
            show()
        }
    }

    /** After [wait] ms at least, and rate-limited so fast-failing sessions can't cycle the link nonstop. */
    private fun relinkAfterSession(device: BluetoothDevice, wait: Long = 0L) {
        while (relinks.isNotEmpty() && now() - relinks.first() >= RELINK_WINDOW_MS) relinks.removeFirst()
        val limit = if (relinks.size < MAX_RELINKS) 0L else relinks.first() + RELINK_WINDOW_MS - now()
        val delay = maxOf(limit, wait)
        if (limit > wait) {
            status(wording(R.string.status_trying_in, shown(device), (limit + 999) / 1000), device = device)
        } else if (wait > 0) {
            status(WAITING)
        }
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
                status(wording(R.string.status_resetting, shown(device)), device = device)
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
            ACTION_DISMISS -> handler.post(::dismiss)
            ACTION_REFRESH -> handler.post {
                if (recovery.acceptsAction(intent.getStringExtra(EXTRA_ADDRESS), intent.identifier, epoch, sessionDevice?.address)) {
                    session?.refreshProjection()
                }
            }
            ACTION_RECONNECT -> handler.post { reconnect(intent.getStringExtra(EXTRA_ADDRESS), intent.identifier) }
            ACTION_DISCONNECT -> handler.post {
                if (intent.hasExtra(Dash.EXTRA_OWNER) && !Dash.ownsId(intent.getLongExtra(Dash.EXTRA_OWNER, -1L))) return@post
                val target = sessionDevice?.address ?: bluetooth.manualAddress() ?: recoveringDevice?.address
                if (intent.identifier == null ||
                    recovery.acceptsAction(intent.getStringExtra(EXTRA_ADDRESS), intent.identifier, epoch, target)
                ) {
                    PhoneRemoteActivity.home()
                    disconnect()
                }
            }
            ACTION_CANCEL -> intent.getStringExtra(EXTRA_ADDRESS)?.let { address -> handler.post { cancel(address) } }
            ACTION_CONNECT -> intent.getStringExtra(EXTRA_ADDRESS)?.let { address -> handler.post { connect(address) } }
            ACTION_AUTOCONNECT -> intent.getStringExtra(EXTRA_ADDRESS)?.let { address -> handler.post { autoconnect(address) } }
            ACTION_FORGET -> intent.getStringExtra(EXTRA_ADDRESS)?.let { address -> handler.post { forget(address) } }
            ACTION_USE_SLIPSTREAM -> handler.post {
                Bluetooth.turn.paused?.let {
                    connect(it.address)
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
            serverWifi.watch(false)
            disconnected(null)
            Devices.once = null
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
                    Listening.failed(applicationContext, wording(R.string.slipstream_stopped), wording(R.string.android_stopped_it))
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
