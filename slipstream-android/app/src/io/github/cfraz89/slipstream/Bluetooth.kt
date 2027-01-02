package io.github.cfraz89.slipstream

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.ParcelUuid
import android.os.Parcelable
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.cfraz89.slipstream.aa.AndroidAuto
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** iAP listeners, CarPlay device discovery and dialling. */
class Bluetooth(
    private val context: Context,
    private val handler: Handler,
    /** The device opened an iAP channel. */
    private val onOpened: (BluetoothSocket) -> Boolean,
    private val onSpoken: (IapChannel) -> Boolean,
    private val inSession: () -> Boolean,
    private val sessionOwns: (BluetoothDevice) -> Boolean,
    /** Links, bonds, services, the adapter or Android Auto changed. */
    private val onChanged: () -> Unit,
) {
    companion object {
        private const val TAG = "slipstream"

        val IAP_DEVICE: UUID = UUID.fromString("00000000-deca-fade-deca-deafdecacafe")
        val IAP_ACCESSORY: UUID = UUID.fromString("00000000-deca-fade-deca-deafdecacaff")
        /** Advertised only; devices check EIR for it while bonding. */
        val CARPLAY_DEVICE: UUID = UUID.fromString("2d8d2466-e14d-451c-88bc-7301abea291a")

        private const val IAP_NAME = "Wireless iAP"
        private const val CARPLAY_NAME = "CarPlay"

        private const val RELISTEN_DELAY_MS = 2000L
        private const val LAST_DEVICE = "last_unit"

        /** The last device to link, kept across restarts. */
        fun lastDevice(context: Context): String? = Profiles.global(context).getString(LAST_DEVICE, null)
        const val DISCOVERY_INTERVAL_MS = 15000L
        private const val PROBE_WAIT_MS = 10000L
        private const val PROBE_RETRY_MS = 60000L
        private const val LE_SCAN_MS = 12000L
        /** Devices that use a channel we dialled speak within half a second. */
        private const val SPEAK_MS = 3_000L
        private const val CONNECT_MS = 12_000L
        private const val DROP_MS = 10_000L
        private const val RENEWAL_MS = 30_000L
        /** Lets the device reconnect first, as it would on its own. */
        private const val SETTLE_MS = 2_000L

        /**
         * Scans only while a screen offers pairing; scanning costs battery and interrupts BT audio.
         * Counted, as a recreated remote starts before the old one stops.
         */
        private var remotesShown by shared { mutableIntStateOf(0) }
        val scanWanted get() = remotesShown > 0

        @Synchronized
        fun remoteShown(shown: Boolean) {
            remotesShown = if (shown) remotesShown + 1 else maxOf(0, remotesShown - 1)
        }

        var turn by shared { mutableStateOf<Turn>(Turn.Slipstream) }
            private set

        /** Devices with a link up, paired or not. */
        var links by shared { mutableStateOf(emptySet<String>()) }
            private set

        @Synchronized
        private fun link(address: String, up: Boolean) {
            links = if (up) links + address else links - address
        }

        @Synchronized
        private fun unlinkAll() {
            links = emptySet()
        }

        val ANDROID_AUTO: UUID = UUID.fromString("4de17a00-52cb-11e6-bdf4-0800200c9a66")
        /** How long a device found by a scan keeps the records up. */
        private const val SIGHTING_MS = 120_000L
        /** How long the pause outlasts the link or Android Auto; relinking to our records, a device dials CarPlay. */
        private const val HOLD_MS = 60_000L

        private const val CAR_CONNECTION = "content://androidx.car.app.connection"
        private const val CAR_CONNECTION_PROJECTION = 2
        /** The Car App Library's, for [CAR_CONNECTION]. */
        private const val CAR_CONNECTION_UPDATED = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"
        /** Without a change in themselves. */
        private val PASSING = setOf(BluetoothDevice.ACTION_FOUND, BluetoothDevice.ACTION_PAIRING_REQUEST)

        /** Android Auto projecting natively, over USB too, through the Car App Library's provider. */
        fun projecting(context: Context): Boolean {
            if (AndroidAuto.active) return false
            return try {
                context.contentResolver.query(Uri.parse(CAR_CONNECTION), arrayOf("CarConnectionState"), null, null, null)?.use {
                    it.moveToFirst() && it.getInt(0) == CAR_CONNECTION_PROJECTION
                } == true
            } catch (e: Exception) {
                false
            }
        }

        /**
         * Pinned to the phone: the app's own contexts follow it onto the session's [VirtualDevices] one,
         * whose id Bluetooth refuses once that's closed.
         */
        private fun adapterOf(context: Context): BluetoothAdapter =
            (if (Build.VERSION.SDK_INT >= 34) context.createDeviceContext(Context.DEVICE_ID_DEFAULT) else context)
                .getSystemService(BluetoothManager::class.java).adapter

        /** What the device at [address] last listed; none without the permission. */
        private fun services(adapter: BluetoothAdapter, address: String): List<UUID> = try {
            adapter.getRemoteDevice(address).uuids.orEmpty().map { it.uuid }
        } catch (e: SecurityException) {
            emptyList()
        }

        fun takesAndroidAuto(context: Context, address: String) =
            TakesAndroidAuto.of(Devices.androidAuto(context, address), services(adapterOf(context), address))

        fun name(context: Context, address: String): String = try {
            adapterOf(context).getRemoteDevice(address).name ?: address
        } catch (e: SecurityException) {
            address
        }

        fun hostsIap(uuids: Array<out Parcelable>?): Boolean =
            uuids?.any { it is ParcelUuid && it.uuid == IAP_ACCESSORY } == true

        fun closeQuietly(socket: BluetoothSocket) {
            try {
                socket.close()
            } catch (ignored: IOException) {
            }
        }
    }

    private val adapter: BluetoothAdapter = adapterOf(context)
    @Volatile private var lastLinked: BluetoothDevice? = null
    private var onDeviceLinked: (BluetoothDevice) -> Unit = {}

    /** Last SDP probe time per address. */
    private val probed = HashMap<String, Long>()
    private var probeUntil = 0L
    /** SDP waits behind a running inquiry, so devices are probed one at a time after it. */
    private val toProbe = ArrayDeque<BluetoothDevice>()
    private var probing: BluetoothDevice? = null
    private val probeTimeout = Runnable {
        probing?.let { Log.i(TAG, "No services from ${it.address} in time") }
        probing = null
        probeUntil = 0
        probeNext()
    }
    @Volatile private var running = false

    /** For [running], [dialling] and adding to [channels]. */
    private val channelLock = Any()
    /** One at a time. Scans and probes wait for it, as they'd hold up its page. */
    private val dialSlot = IapDialSlot<BluetoothSocket>()
    private val manualTarget = ManualIapSelection()
    private val dialling get() = dialSlot.busy
    /**
     * iAP channels open or being dialled. A spare one is left open, as the CFMOTO seems to drop its
     * channel when the other closes.
     */
    private data class Channel(
        val handshake: IapHandshake,
        val inbound: InboundIapWindow? = null,
        val outbound: OutboundIapWindow? = null,
    )
    private val channels = ConcurrentHashMap<BluetoothSocket, Channel>()
    /** Closed to stop their threads. */
    private val servers = ConcurrentHashMap.newKeySet<BluetoothServerSocket>()
    /** When a scan last found a CarPlay device that isn't disabled. */
    @Volatile private var sightedAt = 0L
    private val listenLock = ReentrantLock()
    /** Signalled as [running], [recordUp] or the adapter's state changes. */
    private val listenChanged = listenLock.newCondition()
    @Volatile private var recordUp = true
        set(value) {
            field = value
            wakeListeners()
        }
    /** The hold survives restarts. */
    private val holds = HoldStore(context.getSharedPreferences("pause", Context.MODE_PRIVATE))
    /** The device left to Android Auto that last unlinked. */
    @Volatile private var held: Hold? = holds.read()

    private fun hold(hold: Hold?) {
        held = hold
        holds.write(hold)
    }

    val paused get() = !recordUp

    /** Each listener's state, by its service's name. */
    private val listening = HashMap<String, Loadable<Unit>>()

    private fun listening(name: String, state: Loadable<Unit>) = synchronized(listening) {
        if (!running) return
        listening[name] = state
        Listening.set(context, Listening.of(listening.values))
    }

    private fun inRange(address: String): InRange {
        val services = services(adapter, address)
        return InRange(
            address,
            Standing.of(Devices.use(context, address), services, once = Devices.isOnce(address)),
            TakesAndroidAuto.of(Devices.androidAuto(context, address), services),
        )
    }

    private fun sightingLeft() = sightedAt + SIGHTING_MS - SystemClock.elapsedRealtime()

    /** How long until [refreshRecord] is due with nothing else changing. */
    fun refreshIn(): Long? =
        sightingLeft().takeIf { it > 0 } ?: held?.takeUnless { projecting }?.let { it.until - System.currentTimeMillis() }

    /** [projected] at the last look or now, so a hold runs from when Android Auto stops. */
    private fun nextTurn(projected: Boolean): Turn {
        held?.let { val next = it.next(System.currentTimeMillis(), projected, HOLD_MS); if (next != it) hold(next) }
        return Turn.of(links.map(::inRange), held?.let { inRange(it.address) }, inSession() || sightingLeft() > 0, projecting)
    }

    private fun advertisesAndroidAuto(uuids: Array<out Parcelable>?) =
        uuids?.any { it is ParcelUuid && it.uuid == ANDROID_AUTO } == true

    private fun noteAndroidAuto(device: BluetoothDevice) {
        if (advertisesAndroidAuto(device.uuids)) Devices.sawAndroidAuto(context, device.address, "advertised")
    }

    @Volatile private var projecting = false

    /** Settles whose [turn] it is, and withdraws or restores the records to match. */
    @Synchronized
    fun refreshRecord() {
        val now = projecting(context)
        if (now != projecting) Log.i(TAG, "Android Auto ${if (now) "projecting" else "stopped"}; linked $links, held ${held?.address}")
        val projected = projecting || now
        projecting = now
        // It drops its link as it starts projecting over WiFi.
        if (projecting) (links + listOfNotNull(held?.address)).forEach { Devices.sawAndroidAuto(context, it, "projected") }
        val next = nextTurn(projected)
        if (next != turn) {
            Log.i(TAG, "Turn: $next")
            turn = next
            AndroidAutoBlocker.refresh(context)
        }
        val wanted = next.paused == null
        if (wanted == recordUp) return
        recordUp = wanted
        Log.i(TAG, if (wanted) "Restoring our CarPlay records" else "Withdrawing our CarPlay records")
        if (!wanted) {
            for (server in servers) {
                try {
                    server.close()
                } catch (ignored: IOException) {
                }
            }
        }
    }

    fun start() {
        running = true
        unlinkAll()
        setLinked(null)
        val filter = IntentFilter().apply {
            addAction(CAR_CONNECTION_UPDATED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_PAIRING_REQUEST)
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_UUID)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            priority = IntentFilter.SYSTEM_HIGH_PRIORITY
        }
        context.registerReceiver(receiver, filter, null, handler, Context.RECEIVER_EXPORTED)
        // Listening means both are up.
        listOf(IAP_NAME, CARPLAY_NAME).forEach { listening(it, Loadable.Loading) }
        // Listeners wait until the adapter is on.
        listen(IAP_DEVICE, IAP_NAME, ::accepted)
        listen(CARPLAY_DEVICE, CARPLAY_NAME) { socket, _ -> closeQuietly(socket) }
        findConnectedDevice(BluetoothProfile.HEADSET)
        findConnectedDevice(BluetoothProfile.A2DP)
        @Suppress("DEPRECATION")
        if (!adapter.isEnabled) adapter.enable()
    }

    /** A device already connected at startup gives no ACL broadcast. */
    private fun findConnectedDevice(profile: Int) {
        adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(which: Int, proxy: BluetoothProfile) {
                try {
                    for (device in proxy.connectedDevices) {
                        val target = isTarget(device)
                        if (target || advertisesAndroidAuto(device.uuids)) link(device.address, up = true)
                        if (!target) continue
                        noteAndroidAuto(device)
                        if (Devices.disabled(context, device.address)) {
                            onDeviceLinked(device)
                        } else if (lastLinked == null) {
                            Log.i(TAG, "Device ${device.address} is connected")
                            setLinked(device)
                        }
                    }
                    onChanged()
                } catch (e: SecurityException) {
                    Log.w(TAG, "Can't list connected devices: ${e.message}")
                }
                adapter.closeProfileProxy(which, proxy)
            }

            override fun onServiceDisconnected(which: Int) {}
        }, profile)
    }

    fun setOnDeviceLinked(listener: (BluetoothDevice) -> Unit) {
        onDeviceLinked = listener
    }

    private var onDisabledFound: (BluetoothDevice) -> Unit = {}

    /** A scan found a paired device that's disabled. */
    fun setOnDisabledFound(listener: (BluetoothDevice) -> Unit) {
        onDisabledFound = listener
    }

    private var onDeviceUnlinked: (BluetoothDevice) -> Unit = {}

    fun setOnDeviceUnlinked(listener: (BluetoothDevice) -> Unit) {
        onDeviceUnlinked = listener
    }

    /** The device on the link, enabled or not. */
    fun linked(): BluetoothDevice? = lastLinked

    fun stop() {
        synchronized(channelLock) {
            running = false
            manualTarget.current?.let(manualTarget::clear)
            dialSlot.clear()
            closeChannels()
        }
        turn = Turn.Slipstream
        try {
            context.unregisterReceiver(receiver)
        } catch (ignored: IllegalArgumentException) {
        }
        // Only compensate a drop actually admitted to the shell, not a cancelled
        // attempt whose worker is still waiting for the binding.
        val restore = synchronized(channelLock) {
            renewals.filter { it.permit.dropAdmitted }.map { it.device.address }.distinct()
        }
        cancelRenewals()
        for (address in restore) AccessoryWifi.afterShell { Shell.connectDevice(address) }
        for (server in servers) {
            try {
                server.close()
            } catch (ignored: IOException) {
            }
        }
        servers.clear()
        wakeListeners()
    }

    fun name(): String? = adapter.name

    /** What apps get for the phone's address. */
    fun placeholderAddress(): String? = adapter.address

    private val canListen get() = recordUp && adapter.isEnabled

    private fun wakeListeners() = listenLock.withLock { listenChanged.signalAll() }

    /** Waits until there's a record to register; false once stopped. */
    private fun awaitListen(): Boolean = listenLock.withLock {
        while (running && !canListen) listenChanged.await()
        running
    }

    /**
     * Re-registers as soon as the adapter comes back: the device relinks within a second, and won't
     * dial in without our SDP record.
     */
    private fun listen(uuid: UUID, name: String, onAccept: (BluetoothSocket, Long) -> Unit) {
        val thread = Thread({
            /** Since when registering has failed with Bluetooth on. */
            var failingSince: Long? = null
            fun ended(e: Exception) {
                if (recordUp) Log.w(TAG, "$name listener ended: ${e.message}")
                val now = SystemClock.elapsedRealtime()
                failingSince = if (canListen) failingSince ?: now else null
                listening(name, Listening.down(failingSince?.let { now - it }, e))
            }
            while (true) {
                if (!canListen) {
                    failingSince = null
                    listening(name, Loadable.Loading)
                }
                if (!awaitListen()) break
                try {
                    adapter.listenUsingRfcommWithServiceRecord(name, uuid).use { server ->
                        servers.add(server)
                        Log.i(TAG, "Listening for $name")
                        failingSince = null
                        listening(name, Loadable.Loaded(Unit))
                        while (running && recordUp) {
                            val socket = server.accept()
                            val acceptedAt = SystemClock.elapsedRealtime()
                            Log.i(TAG, "$name connection from ${socket.remoteDevice}")
                            onAccept(socket, acceptedAt)
                        }
                    }
                } catch (e: IOException) {
                    ended(e)
                } catch (e: SecurityException) {
                    ended(e)
                }
                // Nothing announces why registering failed with Bluetooth on.
                listenLock.withLock {
                    if (running && canListen) listenChanged.await(RELISTEN_DELAY_MS, TimeUnit.MILLISECONDS)
                }
            }
        }, "slipstream-$name")
        thread.isDaemon = true
        thread.start()
    }

    fun manualAllows(address: String): Boolean = synchronized(channelLock) {
        manualTarget.current?.permits(address, SystemClock.elapsedRealtime()) != false
    }

    internal fun manualSelection(): ManualIapTarget? = synchronized(channelLock) { manualTarget.current }

    fun manualAddress(): String? = synchronized(channelLock) {
        manualTarget.current?.takeIf { it.active(SystemClock.elapsedRealtime()) }?.address
    }

    fun manualWaitMs(): Long? = synchronized(channelLock) {
        manualTarget.current?.let { (it.deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L) }
    }

    internal fun clearManualTarget(cancel: Boolean = false, expected: ManualIapTarget? = manualSelection()): Boolean {
        if (expected == null) return false
        val cleared = synchronized(channelLock) {
            manualTarget.clear(expected).also {
                if (it && cancel) renewals.filter { renewal ->
                    renewal.device.address.equals(expected.address, ignoreCase = true)
                }.forEach(Renewal::cancel)
            }
        }
        if (!cleared) return false
        onChanged()
        return true
    }

    /** The handler calls this only without a session. Preserve the new target's inbound
     * and revoke all other sockets (including queued SPOKEN dispatches) atomically. */
    fun selectManualTarget(address: String, deadline: Long) {
        val closing = synchronized(channelLock) {
            if (inSession()) return
            manualTarget.select(address, deadline)
            // Even another explicit choice of this address supersedes its reset.
            cancelRenewals()
            val oldDial = dialSlot.revokeOther(address)?.socket
            val others = channels.keys.filter { !it.remoteDevice.address.equals(address, ignoreCase = true) }
            others.forEach(channels::remove)
            (others + listOfNotNull(oldDial)).distinct()
        }
        closing.forEach(::closeQuietly)
    }

    fun candidate(): BluetoothDevice? {
        if (!adapter.isEnabled) return null
        manualAddress()?.let { return adapter.getRemoteDevice(it).takeIf(::accepted) }
        // The last to link is the one in range.
        lastLinked?.takeIf(::accepted)?.let { return it }
        val bonded = adapter.bondedDevices.filter(::accepted)
        // A device drops Bluetooth once CarPlay is on WiFi.
        val last = lastDevice(context)
        return bonded.firstOrNull { it.address == last } ?: bonded.firstOrNull { inProfile(it) } ?:
            bonded.firstOrNull { isTarget(it) }
    }

    private fun accepted(device: BluetoothDevice) = Profiles.accepts(context, device.address)

    private fun inProfile(device: BluetoothDevice) = Profiles.profileOf(context, device.address) != null

    /** Some devices hide iAP from SDP and call themselves headphones; once one has dialled us, it's [Devices.known]. */
    private fun isTarget(device: BluetoothDevice): Boolean =
        inProfile(device) || hostsIap(device.uuids) || Devices.known(context, device.address)

    /** For unbonded devices. */
    fun discover() {
        if (adapter.isEnabled && !dialling && !adapter.isDiscovering && probing == null && toProbe.isEmpty() &&
            SystemClock.elapsedRealtime() >= probeUntil
        ) {
            Log.i(TAG, "Scanning for devices")
            adapter.startDiscovery()
            startLeScan()
        }
    }

    fun stopDiscovery() {
        if (adapter.isDiscovering) adapter.cancelDiscovery()
        toProbe.clear()
        stopLeScan()
    }

    // Logs BLE advertisements, to find something a filtered background scan could match.
    private var leScanning = false
    private val leSeen = HashSet<String>()
    private val stopLe = Runnable { stopLeScan() }

    private val leCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val record = result.scanRecord ?: return
            val services = record.serviceUuids.orEmpty().joinToString()
            val data = record.serviceData.orEmpty().entries.joinToString { (k, v) -> "$k=${hex(v)}" }
            val makers = record.manufacturerSpecificData
            val maker = (0 until (makers?.size() ?: 0)).joinToString {
                "0x%04x=%s".format(makers!!.keyAt(it), hex(makers.valueAt(it)))
            }
            // Anonymous manufacturer-only beacons from phones and tags.
            if (services.isEmpty() && data.isEmpty() && record.deviceName == null) return
            // Once per device per scan; payloads rotate.
            if (!leSeen.add(result.device.address)) return
            Log.i(
                TAG,
                "BLE ${result.device.address} (${record.deviceName}) rssi ${result.rssi}, " +
                    "services [$services], service data [$data], manufacturer [$maker]",
            )
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "BLE scan failed: $errorCode")
            leScanning = false
        }
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private fun startLeScan() {
        if (leScanning) return
        val scanner = adapter.bluetoothLeScanner ?: return
        leSeen.clear()
        try {
            scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), leCallback)
            leScanning = true
            handler.postDelayed(stopLe, LE_SCAN_MS)
        } catch (e: SecurityException) {
            Log.w(TAG, "No BLE scan: ${e.message}")
        }
    }

    private fun stopLeScan() {
        handler.removeCallbacks(stopLe)
        if (!leScanning) return
        leScanning = false
        try {
            adapter.bluetoothLeScanner?.stopScan(leCallback)
        } catch (ignored: SecurityException) {
        } catch (ignored: IllegalStateException) {
        }
    }

    private fun queueProbe(device: BluetoothDevice, first: Boolean) {
        val last = probed[device.address]
        if (last != null && SystemClock.elapsedRealtime() - last < PROBE_RETRY_MS) return
        if (toProbe.any { it.address == device.address } || probing?.address == device.address) return
        if (first) toProbe.addFirst(device) else toProbe.addLast(device)
    }

    private fun probeNext() {
        if (!running || dialling || probing != null || adapter.isDiscovering) return
        val device = toProbe.removeFirstOrNull() ?: return
        val now = SystemClock.elapsedRealtime()
        probed[device.address] = now
        probeUntil = now + PROBE_WAIT_MS
        probing = device
        Log.i(TAG, "Asking ${device.address} (${device.name}) for its services")
        handler.postDelayed(probeTimeout, PROBE_WAIT_MS)
        if (!device.fetchUuidsWithSdp()) probeTimeout.run()
    }

    /** The user pairs; two bonds at once fail both. */
    private fun offerPairing(device: BluetoothDevice) {
        if (!Devices.disabled(context, device.address)) {
            sightedAt = SystemClock.elapsedRealtime()
            refreshRecord()
            onChanged()
        }
        Log.i(TAG, "Found device ${device.address} (${device.name}); offering to pair")
        nearby(device, NearbyDevice.State.UNPAIRED)
    }

    private fun nearby(device: BluetoothDevice, state: NearbyDevice.State) =
        NearbyDevices.put(NearbyDevice(device.address, SlipstreamService.name(device), state))

    /** A renewal may not drop or reconnect an ACL owned by an inbound, outbound,
     * or active session. Check under the same lock as channel admission. */
    private fun renewalAllowed(device: BluetoothDevice): Boolean =
        running && !inSession() && manualAllows(device.address) &&
            SlipstreamMode.isListening(context) && Profiles.accepts(context, device.address) &&
            turn.paused == null && !dialledIn(device) && !dialSlot.busyFor(device.address) &&
            channels.none { (socket, channel) ->
                socket.remoteDevice == device && channel.inbound == null &&
                    channel.handshake.phase != IapHandshake.Phase.EXPIRED
            }

    /** A [renew] under way. */
    private inner class Renewal(
        val device: BluetoothDevice,
        val ownerValid: () -> Boolean,
        val wanted: () -> Boolean,
        val done: (Boolean) -> Unit,
    ) {
        val permit = IapRenewalPermit(SystemClock.elapsedRealtime() + RENEWAL_MS, SystemClock::elapsedRealtime)
        private var finished = false
        private val deadline = Runnable {
            Log.w(TAG, "ACL renewal timed out for ${device.address}")
            finish(false)
        }
        private val stuck = Runnable {
            Log.w(TAG, "${device.address}'s link didn't drop")
            finish(false)
        }
        private var down = false
        private val settle = Runnable {
            if (permit.active && wanted()) {
                shell({ Shell.connectDevice(device.address) {
                    synchronized(channelLock) {
                        permit.admitRestore(ownerValid() && renewalAllowed(device))
                    }
                } }, ::finish)
            } else finish(false)
        }

        fun cancel() {
            val admitted = synchronized(channelLock) {
                permit.revoke()
                permit.dropAdmitted
            }
            // No ACL call was admitted: nothing to restore or wait for.
            if (!admitted) finish(false)
            // Keep an already issued drop on the list until its callback settles,
            // so service shutdown may restore it. It no longer blocks new work.
        }

        // The binding may block; the guard runs at dispatch, not before binding.
        // An OS disconnect admitted before accept cannot be recalled.
        fun drop() {
            if (!handler.postDelayed(deadline, RENEWAL_MS)) {
                finish(false)
                return
            }
            shell({ Shell.disconnectDevice(device.address) {
                synchronized(channelLock) {
                    permit.admitDrop(ownerValid() && renewalAllowed(device))
                }
            } }) { asked ->
                when {
                    down -> {}
                    !asked -> finish(false)
                    !hasLink(device.address) -> dropped()
                    else -> handler.postDelayed(stuck, DROP_MS)
                }
            }
        }

        fun dropped() {
            if (finished || down) return
            down = true
            synchronized(channelLock) { permit.linkDropped() }
            handler.removeCallbacks(stuck)
            if (permit.active) Log.i(TAG, "${device.address}'s link is down; reconnecting")
            handler.postDelayed(settle, SETTLE_MS)
        }

        private fun finish(renewed: Boolean) {
            if (finished) return
            finished = true
            handler.removeCallbacks(deadline)
            handler.removeCallbacks(stuck)
            handler.removeCallbacks(settle)
            val wasActive = synchronized(channelLock) {
                permit.active.also { permit.revoke() }
            }
            if (renewals.remove(this) && wasActive) done(renewed)
        }

        private fun shell(ask: () -> Boolean, then: (Boolean) -> Unit) = Thread({
            val answer = try {
                ask()
            } catch (e: Exception) {
                Log.w(TAG, "Renewing ${device.address} failed: ${e.message}")
                false
            }
            handler.post { if (!finished) then(answer) }
        }, "slipstream-renew").start()
    }

    fun reconnects(device: BluetoothDevice) = Reconnects.byAndroid(services(adapter, device.address))

    private val renewals = mutableListOf<Renewal>()

    /** A superseded drop awaiting its OS callback does not hold the new attempt. */
    val renewing get() = renewals.any { it.permit.active }

    fun cancelRenewals() {
        renewals.toList().forEach(Renewal::cancel)
    }

    /** For a fresh iAP channel. On the handler, as is [done].
     * [ownerValid] is thread-safe; [wanted] is handler-confined. */
    fun renew(device: BluetoothDevice, ownerValid: () -> Boolean, wanted: () -> Boolean, done: (Boolean) -> Unit) {
        renewals.filter { it.device == device }.forEach(Renewal::cancel)
        Renewal(device, ownerValid, wanted, done).also { renewals += it }.drop()
    }

    /** For devices that do not initiate iAP themselves. */
    fun dial(device: BluetoothDevice, onSilent: () -> Unit = {}) {
        tryDial(device, onSilent)
    }

    /** Returns whether this call reserved the outbound slot. */
    fun tryDial(device: BluetoothDevice, onSilent: () -> Unit = {}): Boolean {
        val owner = Any()
        val window = synchronized(channelLock) {
            if (!running || !manualAllows(device.address) || dialledIn(device) || !dialSlot.reserve(owner, device.address)) return false
            OutboundIapWindow(SystemClock.elapsedRealtime(), CONNECT_MS, SPEAK_MS)
        }
        val connectTimeout = Runnable {
            val expired = synchronized(channelLock) {
                val claim = dialSlot.expire(owner) { current ->
                    channels[current]?.handshake?.expire(IapHandshake.Phase.CONNECTING) != false
                } ?: return@Runnable
                claim.socket?.let(channels::remove)
                claim
            }
            expired.socket?.let(::closeQuietly)
            probeNext()
            Log.w(TAG, "iAP connect to ${device.address} timed out")
            onSilent()
        }
        if (!handler.postDelayed(connectTimeout, CONNECT_MS)) {
            synchronized(channelLock) { dialSlot.release(owner) }
            return false
        }
        fun finishUnconnected(socket: BluetoothSocket?) {
            // Classify the outcome on the dial thread, not after a delayed
            // service-handler callback or a potentially blocking socket close.
            // An immediate RFCOMM error is not a silent-channel timeout.
            val expired = window.connectExpired(SystemClock.elapsedRealtime())
            handler.removeCallbacks(connectTimeout)
            socket?.let(::close)
            if (!handler.post { if (finishDial(owner) && expired) onSilent() }) {
                synchronized(channelLock) { dialSlot.release(owner) }
            }
        }
        val thread = Thread({
            Log.i(TAG, "Dialling ${device.address}'s iAP service")
            var socket: BluetoothSocket? = null
            try {
                adapter.cancelDiscovery()
                val created = device.createRfcommSocketToServiceRecord(IAP_ACCESSORY)
                socket = created
                val channel = synchronized(channelLock) {
                    // Socket creation may block after reserving the dial slot. A newly
                    // accepted inbound owns this device before we initiate a fresh OS dial.
                    if (!running || !manualAllows(device.address) || dialledIn(device) ||
                        !window.beforeConnect(SystemClock.elapsedRealtime()) || !dialSlot.attach(owner, created)
                    ) null else {
                        Channel(window.handshake, outbound = window).also { channels[created] = it }
                    }
                }
                if (channel != null) {
                    val admitted = synchronized(channelLock) {
                        running && manualAllows(device.address) && dialSlot.owns(owner, created) && channels[created] === channel &&
                            !dialledIn(device) && window.beforeConnect(SystemClock.elapsedRealtime())
                    }
                    if (!admitted) {
                        finishUnconnected(created)
                        return@Thread
                    }
                    // Do not hold channelLock across a blocking OS connect. An inbound
                    // accepted after admission can't recall the already-issued dial.
                    created.connect()
                    val connected = synchronized(channelLock) {
                        running && dialSlot.owns(owner, created) && channels[created] === channel &&
                            window.connected(SystemClock.elapsedRealtime())
                    }
                    if (!connected) {
                        finishUnconnected(created)
                        return@Thread
                    }
                    handler.removeCallbacks(connectTimeout)
                    Log.i(TAG, "iAP channel dialled to ${device.address}")
                    val silent = Runnable {
                        if (expireSpeech(created) && finishDial(owner)) {
                            Log.i(TAG, "${device.address} didn't use the channel we dialled")
                            onSilent()
                        }
                    }
                    if (!handler.postDelayed(silent, window.speechWaitMs(SystemClock.elapsedRealtime()))) {
                        close(created)
                        synchronized(channelLock) { dialSlot.release(owner) }
                        return@Thread
                    }
                    val dropped = hear(created)
                    handler.post {
                        handler.removeCallbacks(silent)
                        if (finishDial(owner) && dropped) onSilent()
                    }
                    return@Thread
                }
            } catch (e: IOException) {
                Log.w(TAG, "Dialling ${device.address} failed: ${e.message}")
            } catch (e: SecurityException) {
                Log.w(TAG, "Dialling ${device.address} failed: ${e.message}")
            }
            finishUnconnected(socket)
        }, "slipstream-dial")
        thread.isDaemon = true
        thread.start()
        return true
    }

    private fun finishDial(owner: Any): Boolean {
        synchronized(channelLock) {
            if (!dialSlot.release(owner)) return false
        }
        probeNext()
        return true
    }

    val dialInProgress get() = dialling

    /** Reserve the accepted socket before any service-handler timer can reset the link.
     * Authorization and starting its reader still happen on the handler.
     */
    private fun accepted(socket: BluetoothSocket, acceptedAt: Long) {
        val (owner, closing) = synchronized(channelLock) {
            if (!running || !manualAllows(socket.remoteDevice.address)) null to emptyList() else {
                val closing = reclaimInboundSlots(channels, SystemClock.elapsedRealtime(), sessionOwns(socket.remoteDevice),
                    { it.remoteDevice == socket.remoteDevice }, Channel::inbound)
                val owner = if (channels.keys.count { it.remoteDevice == socket.remoteDevice } >= 2) null
                else {
                    val inbound = InboundIapWindow(acceptedAt)
                    Channel(inbound.handshake, inbound).also { channels[socket] = it }
                }
                owner to closing
            }
        }
        closing.forEach {
            closeQuietly(it)
            Log.i(TAG, "Reclaimed elapsed iAP reservation for ${it.remoteDevice.address}")
        }
        if (owner == null) {
            closeQuietly(socket)
            if (closing.isNotEmpty()) onChanged()
            return
        }
        Log.i(TAG, "iAP inbound accept address=${socket.remoteDevice.address} atMs=$acceptedAt")
        val timeout = Runnable { expireInbound(socket, owner) }
        val left = (acceptedAt + InboundIapWindow.WAIT_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        if (!handler.postDelayed(timeout, left) || !onOpened(socket)) {
            close(socket)
            return
        }
        onChanged()
    }

    /** Hands on a channel the device opened, once it speaks. */
    fun listenTo(socket: BluetoothSocket) {
        val now = SystemClock.elapsedRealtime()
        val owner = synchronized(channelLock) {
            channels[socket]?.takeIf { it.inbound?.listen(now) == true }
        }
        if (owner == null) {
            // The socket might already be revoked, or dispatch might have missed its deadline.
            channels[socket]?.let { expireInbound(socket, it) }
            return
        }
        val acceptedAt = owner.inbound!!.acceptedAt
        Log.i(TAG, "iAP inbound listen address=${socket.remoteDevice.address} atMs=$now acceptToListenMs=${now - acceptedAt}")
        val thread = Thread({ hear(socket) }, "slipstream-iap-hear")
        thread.isDaemon = true
        thread.start()
    }

    private fun expireInbound(socket: BluetoothSocket, owner: Channel) {
        val now = SystemClock.elapsedRealtime()
        val parked = synchronized(channelLock) {
            if (channels[socket] !== owner) return
            val inbound = owner.inbound ?: return
            val started = inbound.handshake.phase == IapHandshake.Phase.AWAITING_SPEECH
            if (!inbound.expire(now)) return
            val keep = started && sessionOwns(socket.remoteDevice)
            if (!keep) channels.remove(socket)
            keep
        }
        if (!parked) closeQuietly(socket)
        Log.w(TAG, "Incoming iAP handshake timed out for ${socket.remoteDevice.address} atMs=$now")
        onChanged()
    }

    /** A spare may be parked while another channel owns the session, but cannot be promoted late. */
    private fun expireSpeech(socket: BluetoothSocket): Boolean {
        val keepSpare = sessionOwns(socket.remoteDevice)
        synchronized(channelLock) {
            val handshake = channels[socket]?.handshake ?: return false
            if (!handshake.expire(IapHandshake.Phase.AWAITING_SPEECH)) return false
            if (!keepSpare) channels.remove(socket)
        }
        if (!keepSpare) closeQuietly(socket)
        return true
    }

    /** Remaining bounded inbound wait, or a short wait for its already queued dispatch. */
    fun inboundWaitMs(device: BluetoothDevice): Long? = synchronized(channelLock) {
        val now = SystemClock.elapsedRealtime()
        channels.entries.filter { it.key.remoteDevice == device }.mapNotNull { it.value.inbound?.waitMs(now) }.maxOrNull()
    }

    fun dialledIn(device: BluetoothDevice) = inboundWaitMs(device) != null

    fun awaitingOpen(socket: BluetoothSocket) = channels[socket]?.handshake?.phase == IapHandshake.Phase.ACCEPTED

    fun tracked(socket: BluetoothSocket) = channels[socket]?.handshake?.phase == IapHandshake.Phase.SPOKEN

    fun close(socket: BluetoothSocket) {
        synchronized(channelLock) { channels.remove(socket) }
        closeQuietly(socket)
    }

    fun closeChannels() {
        val closing = synchronized(channelLock) {
            dialSlot.clear()
            channels.keys.toList().also { channels.clear() }
        }
        closing.forEach(::closeQuietly)
    }

    /** Retire this address's attempt, including a dial still creating its socket.
     * An enabled device (or valid incoming grace) may retain its inbound, but
     * a finished one-shot must relinquish all reservations. */
    fun closeTarget(device: BluetoothDevice, preserveInbound: Boolean = false) {
        val closing = synchronized(channelLock) {
            if (inSession()) return
            val dial = dialSlot.revokeAddress(device.address)?.socket
            val sockets = channels.entries.filter { (socket, channel) ->
                socket.remoteDevice == device && (!preserveInbound || channel.inbound == null)
            }.map { it.key }
            sockets.forEach(channels::remove)
            (sockets + listOfNotNull(dial)).distinct()
        }
        closing.forEach(::closeQuietly)
        renewals.filter { it.device == device }.forEach(Renewal::cancel)
    }

    /** Only revoke idle sockets when no live inbound owns this device. */
    fun closeIdle(device: BluetoothDevice): Boolean {
        val closing = synchronized(channelLock) {
            if (inSession() || dialledIn(device)) return false
            val dial = dialSlot.revokeAddress(device.address)?.socket
            val sockets = channels.keys.filter { it.remoteDevice == device }
            sockets.forEach(channels::remove)
            (sockets + listOfNotNull(dial)).distinct()
        }
        closing.forEach(::closeQuietly)
        return true
    }

    /** Blocks until the device speaks or the channel closes; true if we weren't the one to close it. */
    private fun hear(socket: BluetoothSocket): Boolean {
        val input = try {
            spokenOn(socket.inputStream)
        } catch (ignored: IOException) {
            null
        }
        val now = SystemClock.elapsedRealtime()
        var outboundLate = false
        synchronized(channelLock) {
            val owner = channels[socket]
            if (input != null && owner != null && manualAllows(socket.remoteDevice.address)) {
                val inbound = owner.inbound
                val timing = inbound?.spoke(now)
                val spoken = if (inbound == null) owner.outbound?.spoke(now) == true else timing != null
                if (spoken) {
                    val channel = IapChannel(socket, input).also { it.inboundTiming = timing }
                    if (timing != null) {
                        Log.i(TAG, "iAP inbound first byte address=${socket.remoteDevice.address} atMs=$now " +
                            "listenToFirstByteMs=${now - timing.listeningAt} acceptToFirstByteMs=${now - timing.acceptedAt}")
                    }
                    // Posting under the lock gives competing service timers no gap between
                    // observing SPOKEN and dispatch being queued on the service handler.
                    if (onSpoken(channel)) return false
                    // A rejected Handler post has no owner to receive the socket; close it.
                } else if (owner.handshake.phase == IapHandshake.Phase.EXPIRED ||
                    inbound != null && now >= inbound.deadline
                ) {
                    // Late bytes cannot promote. The handler deadline owns disposing/parking
                    // a late inbound, even if it hasn't run yet; an expired spare stays parked.
                    return false
                } else if (owner.outbound?.speechExpired(now) == true) {
                    outboundLate = true
                }
            }
        }
        // Preserve a started spare when another channel owns this session.
        // The timeout may already have retired it, in which case the owner
        // callback has been delivered or the slot was revoked.
        if (outboundLate) return expireSpeech(socket)
        closeQuietly(socket)
        val removed = synchronized(channelLock) { channels.remove(socket) }
        if (removed?.inbound != null) onChanged()
        return removed != null
    }

    private fun setLinked(device: BluetoothDevice?) {
        lastLinked = device
        if (device != null) Profiles.global(context).edit().putString(LAST_DEVICE, device.address).apply()
        // A scan slows the device's SDP lookup and iAP setup.
        if (device != null) stopDiscovery()
        Profiles.global(context).edit().putBoolean("linked", device != null).apply()
    }

    fun isLinked(device: BluetoothDevice) = device == lastLinked || device.address == manualAddress() && hasLink(device.address)

    /** Whether or not another linked since. */
    fun hasLink(address: String) = address in links

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            try {
                handle(intent)
            } catch (e: IllegalArgumentException) {
                // Samsung's stack can reject a device it just reported.
                Log.w(TAG, "Bluetooth ${intent.action} failed", e)
            }
            if (intent.action !in PASSING) onChanged()
        }

        private fun handle(intent: Intent) {
            // Re-made from the adapter, as one unparcelled from an intent carries the app's device.
            val device = intent.getParcelableExtra(
                BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java,
            )?.let { adapter.getRemoteDevice(it.address) }
            when (intent.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED -> device?.let {
                    if (intent.action == BluetoothDevice.ACTION_ACL_DISCONNECTED) {
                        link(it.address, up = false)
                        // Gone, unless a scan finds it again.
                        Sightings.forget(it.address)
                        renewals.filter { renewal -> renewal.device == it }.forEach(Renewal::dropped)
                        if (it.address == (turn as? Turn.AndroidAuto)?.address) hold(Hold(it.address, System.currentTimeMillis() + HOLD_MS))
                    } else if (isTarget(it) || ServiceProbe.isCar(it.bluetoothClass?.deviceClass) || advertisesAndroidAuto(it.uuids)) {
                        link(it.address, up = true)
                        noteAndroidAuto(it)
                    }
                    refreshRecord()
                }
            }
            when (intent.action) {
                // Dialling or cycling Bluetooth mid-pairing breaks it.
                BluetoothDevice.ACTION_ACL_CONNECTED -> if (device != null && isTarget(device) &&
                    device.bondState == BluetoothDevice.BOND_BONDED
                ) {
                    setLinked(device)
                    onDeviceLinked(device)
                }
                BluetoothAdapter.ACTION_STATE_CHANGED -> wakeListeners()
                // Bonded on a link that came up while pairing.
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> if (device != null &&
                    intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1) ==
                    BluetoothDevice.BOND_BONDED && isTarget(device)
                ) {
                    setLinked(device)
                    onDeviceLinked(device)
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> if (device != null) {
                    if (device == lastLinked) setLinked(null)
                    onDeviceUnlinked(device)
                }
                BluetoothDevice.ACTION_PAIRING_REQUEST -> if (device != null) {
                    Log.i(TAG, "Pairing request from ${device.address}; the user confirms it")
                    nearby(device, NearbyDevice.State.PAIRING)
                }
                // iAP is RFCOMM, and SDP on an LE-only device runs GATT discovery.
                BluetoothDevice.ACTION_FOUND -> {
                    if (device == null) return
                    if (device.bondState == BluetoothDevice.BOND_BONDED) {
                        if (!isTarget(device)) return
                        Log.i(TAG, "Found ${device.address} (${device.name}), paired")
                        Sightings.saw(device.address, SystemClock.elapsedRealtime())
                        if (Devices.disabled(context, device.address)) onDisabledFound(device)
                        return
                    }
                    if (device.bondState != BluetoothDevice.BOND_NONE ||
                        (device.type != BluetoothDevice.DEVICE_TYPE_CLASSIC && device.type != BluetoothDevice.DEVICE_TYPE_DUAL)
                    ) {
                        return
                    }
                    // EIR UUIDs. Many devices leave them empty.
                    val eir = device.uuids
                    val cls = intent.getParcelableExtra(BluetoothDevice.EXTRA_CLASS, BluetoothClass::class.java)
                    Log.i(
                        TAG,
                        "Found ${device.address} (${device.name}), class ${cls?.deviceClass?.let { "0x%04x".format(it) }}, " +
                            "EIR services ${eir?.contentToString() ?: "none"}",
                    )
                    // Known devices are offered even when SDP comes back empty, as some always do.
                    if (inProfile(device) || hostsIap(eir) || Devices.known(context, device.address)) {
                        offerPairing(device)
                        return
                    }
                    when (ServiceProbe.of(cls?.deviceClass, named = device.name != null)) {
                        ServiceProbe.NOW -> {
                            queueProbe(device, first = true)
                            adapter.cancelDiscovery()
                        }
                        ServiceProbe.FIRST -> queueProbe(device, first = true)
                        ServiceProbe.LAST -> queueProbe(device, first = false)
                        ServiceProbe.NEVER -> {}
                    }
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> probeNext()
                BluetoothDevice.ACTION_UUID -> {
                    if (device == null) return
                    val uuids = intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID)
                    Log.i(
                        TAG,
                        "Services of ${device.address}: " +
                            (uuids?.contentToString() ?: "none"),
                    )
                    if (advertisesAndroidAuto(uuids)) Devices.sawAndroidAuto(context, device.address, "advertised")
                    // They decide whether it needs Android Auto blocked.
                    if (Devices.enabled(context, device.address)) SetupNews.changed()
                    if (device.address == probing?.address) {
                        handler.removeCallbacks(probeTimeout)
                        probing = null
                        probeUntil = 0
                    }
                    if (device.bondState == BluetoothDevice.BOND_NONE && hostsIap(uuids)) {
                        offerPairing(device)
                    }
                    probeNext()
                }
            }
        }
    }
}
