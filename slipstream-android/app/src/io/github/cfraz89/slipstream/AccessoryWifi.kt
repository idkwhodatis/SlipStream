package io.github.cfraz89.slipstream

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.PowerManager
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Joins the accessory's AP and binds this process to it. Where the shell may switch networks it
 * becomes the primary network, keeping the radio on one channel; other traffic stays on mobile
 * data. Otherwise it's a local-only second network, which Android asks the user to approve.
 *
 * Used on the handler.
 */
class AccessoryWifi(
    context: Context,
    private val handler: Handler,
    private val beforeClaim: () -> Unit = {},
) {
    interface Result {
        /** [mac] is the phone's; null where Android hides it. */
        fun joined(iface: String, mac: String?)

        fun failed(reason: String)

        fun lost() = Unit
    }

    /** A session waiting on the join. */
    private class Claim(val bssid: String?, val result: Result)

    private sealed interface Stage {
        /** The shell server is asking Android to switch the phone over. */
        data object Asking : Stage

        data object FallingBack : Stage

        /** Waiting for the network and an address on it. [primary]: switching over, so to be switched back. */
        class Connecting(val callback: ConnectivityManager.NetworkCallback, val primary: Boolean) : Stage {
            val candidate = WifiCandidate<Network, NetworkCapabilities, LinkProperties>()
            var verifying = false
        }

        class Joined(val from: Connecting, val network: Network, val iface: String, val mac: String?) : Stage
    }

    /** [claim] is null until a session asks for it. */
    private inner class Attempt(val wifi: WifiDetails, var claim: Claim?) {
        /** Read on [SHELL] too. */
        @Volatile var stage: Stage = Stage.Asking
        /** When Android was last asked; null before. */
        @Volatile var askedAt: Long? = null
        val askAgain = Runnable { ask(this) }
        val giveUp = Runnable {
            if (attempt === this && (stage as? Stage.Connecting)?.primary == true && claim != null) unavailable(this)
            else fail(this, NEVER_UP)
        }

        fun stopTimers() {
            handler.removeCallbacks(askAgain)
            handler.removeCallbacks(giveUp)
        }
    }

    companion object {
        private const val TAG = "slipstream"
        private const val JOIN_TIMEOUT_MS = 30_000
        private const val HEALTH_INTERVAL_MS = 15_000L
        /** A rejected association gets the AP blocklisted; asking again clears that. */
        private const val ASK_AGAIN_MS = 8_000L
        /** As above once a session wants it. Longer than a join takes where the AP is up. */
        private const val HURRY_MS = 5_000L
        private const val NEVER_UP = "the accessory's WiFi did not come up"

        /** Serial, so a leave never lands after the next join. */
        private val SHELL: ExecutorService = Executors.newSingleThreadExecutor()

        fun afterShell(then: Runnable) {
            SHELL.execute(then)
        }

        /** A crashed session may have left network switching locked. */
        fun reset() {
            SHELL.execute { Shell.leavePrimary(null) }
        }

        /** The accessory's AirPlay may be on IPv4 or IPv6 link-local. */
        private fun hasUsableAddress(link: LinkProperties) = link.linkAddresses.any {
            it.address is Inet4Address || it.address.isLinkLocalAddress
        }

        private fun sysfsMac(iface: String): String? = try {
            File("/sys/class/net/$iface/address").readText(Charsets.US_ASCII).trim()
        } catch (ignored: IOException) {
            null
        } catch (ignored: SecurityException) {
            null
        }

        private fun hardwareMac(iface: String): String? = try {
            NetworkInterface.getByName(iface)?.hardwareAddress?.joinToString(":") { "%02X".format(it) }
        } catch (ignored: SocketException) {
            null
        }
    }

    private val wifi = context.getSystemService(WifiManager::class.java)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val savedMacs = SavedMacs(context)
    private val power = context.getSystemService(PowerManager::class.java)
    private var multicast: WifiManager.MulticastLock? = null
    private var locks = emptyList<WifiManager.WifiLock>()
    private var health: Runnable? = null
    /** Read on [SHELL] too. */
    @Volatile private var attempt: Attempt? = null

    /** Whether the phone's WiFi is switched over, rather than joined alongside. */
    val primary: Boolean
        get() = (attempt?.stage as? Stage.Joined)?.from?.primary == true

    /** Whether Android still has the network joined. */
    val connected: Boolean
        get() = (attempt?.stage as? Stage.Joined)?.let {
            connectivity.boundNetworkForProcess == it.network &&
                connectivity.getNetworkCapabilities(it.network) != null
        } == true

    /**
     * Starts a [join] ahead of its session, where that takes neither asking the user nor turning WiFi on.
     * Joins again if already on it: a device that restarted forgets the phone, which Android can miss.
     */
    fun joinEarly(details: WifiDetails) {
        val current = attempt
        if (current != null && (current.claim != null || current.wifi == details && current.stage !is Stage.Joined)) return
        if (!wifi.isWifiEnabled) return
        leave()
        Log.i(TAG, "Joining $details as last time, ahead of the session")
        start(Attempt(details, null))
    }

    /** [result] is called once, on the handler. */
    fun join(details: WifiDetails, bssid: String?, result: Result) {
        beforeClaim()
        val claim = Claim(bssid, result)
        val early = attempt?.takeIf { it.wifi == details }
        if (early == null) {
            if (attempt != null) Log.i(TAG, "The accessory's WiFi isn't the one being joined; joining $details")
            leave()
            @Suppress("DEPRECATION")
            if (!wifi.isWifiEnabled) wifi.isWifiEnabled = true
            start(Attempt(details, claim))
            return
        }
        early.claim = claim
        (early.stage as? Stage.Joined)?.let { return handOver(early, claim, it) }
        handler.removeCallbacks(early.giveUp)
        handler.postDelayed(early.giveUp, JOIN_TIMEOUT_MS.toLong())
        // The AP may not have been up when first asked for.
        early.askedAt?.let {
            handler.removeCallbacks(early.askAgain)
            handler.postDelayed(early.askAgain, it + HURRY_MS - SystemClock.uptimeMillis())
        }
    }

    private fun start(started: Attempt) {
        attempt = started
        handler.postDelayed(started.giveUp, JOIN_TIMEOUT_MS.toLong())
        ask(started)
    }

    private fun ask(asking: Attempt): Unit = SHELL.execute {
        if (attempt !== asking || asking.stage == Stage.FallingBack || asking.stage is Stage.Joined) return@execute
        val ssid = asking.wifi.ssid
        val again = asking.askedAt != null
        val on = again && Shell.onPrimary(ssid)
        if (again && !on) Log.i(TAG, "Not on $ssid yet; asking again")
        val may = on || Shell.joinPrimary(asking.wifi)
        handler.post {
            if (attempt !== asking || asking.stage is Stage.Joined || asking.stage == Stage.FallingBack) return@post
            if (!may) return@post unavailable(asking)
            asking.askedAt = SystemClock.uptimeMillis()
            handler.removeCallbacks(asking.askAgain)
            handler.postDelayed(asking.askAgain, ASK_AGAIN_MS)
            if (asking.stage != Stage.Asking) {
                (asking.stage as? Stage.Connecting)?.let { check(asking, it) }
                return@post
            }
            request(
                asking,
                NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                primary = true,
            )
        }
    }

    /** Android won't let the shell switch networks, or there's no shell server. */
    private fun unavailable(asked: Attempt) {
        asked.stopTimers()
        val previous = asked.stage as? Stage.Connecting
        asked.stage = Stage.FallingBack
        previous?.let { unregister(it.callback) }
        if (asked.claim == null) attempt = null
        else handler.postDelayed(asked.giveUp, JOIN_TIMEOUT_MS.toLong())
        SHELL.execute {
            Shell.leavePrimary(asked.wifi.ssid)
            handler.post {
                if (attempt !== asked || asked.stage != Stage.FallingBack) return@post
                val claim = asked.claim ?: return@post
                joinLocalOnly(asked, claim.bssid)
            }
        }
    }

    private fun joinLocalOnly(started: Attempt, bssid: String?) {
        val (ssid, passphrase) = started.wifi.run { ssid to passphrase }
        val spec = WifiNetworkSpecifier.Builder().setSsid(ssid)
        if (passphrase != null) spec.setWpa2Passphrase(passphrase)
        if (bssid != null) {
            try {
                val address = MacAddress.fromString(bssid)
                // The CFMOTO sends a multicast BSSID, which Android rejects in a request.
                if (address.addressType == MacAddress.TYPE_UNICAST) {
                    spec.setBssid(address)
                } else {
                    Log.w(TAG, "Ignoring the accessory's BSSID $bssid, which no AP has")
                }
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Ignoring the accessory's BSSID $bssid")
            }
        }
        Log.i(TAG, "Joining $ssid alongside the phone's own WiFi")
        request(
            started,
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(spec.build())
                .build(),
            primary = false,
        )
    }

    /** Held for the session, so the framework doesn't tear down a network without internet. */
    private fun request(started: Attempt, request: NetworkRequest, primary: Boolean) {
        val cb = object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            private fun current(): Stage.Connecting? {
                if (attempt !== started) return null
                val stage = started.stage
                return (if (stage is Stage.Joined) stage.from else stage as? Stage.Connecting)
                    ?.takeIf { it.callback === this }
            }

            override fun onAvailable(network: Network) {
                val c = current() ?: return
                val joined = started.stage as? Stage.Joined
                if (joined != null && joined.network != network) return lost(started)
                c.candidate.available(network)
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val c = current() ?: return
                c.candidate.capabilities(network, caps)
                check(started, c)
            }

            override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) {
                val c = current() ?: return
                c.candidate.link(network, link)
                check(started, c)
            }

            override fun onUnavailable() {
                val c = current() ?: return
                if (started.stage is Stage.Joined) lost(started)
                else if (c.primary && started.claim != null) unavailable(started)
                else fail(started, NEVER_UP)
            }

            override fun onLost(network: Network) {
                val c = current() ?: return
                c.candidate.lost(network)
                if ((started.stage as? Stage.Joined)?.network == network) lost(started)
            }
        }
        started.stage = Stage.Connecting(cb, primary)
        // The phone's other WiFi satisfies the primary request, so that has giveUp instead.
        if (primary) connectivity.requestNetwork(request, cb, handler) else connectivity.requestNetwork(request, cb, handler, JOIN_TIMEOUT_MS)
    }

    private fun lost(started: Attempt) {
        Log.w(TAG, "Lost the accessory's WiFi")
        val owner = started.claim?.result
        leave()
        owner?.lost()
    }

    private fun check(started: Attempt, connecting: Stage.Connecting) {
        if (attempt !== started || started.stage !== connecting || connecting.verifying) return
        val candidate = connecting.candidate.ready() ?: return
        val info = candidate.caps.transportInfo as? WifiInfo
        if (!wifiSsidMatches(info?.ssid, started.wifi.ssid) || !hasUsableAddress(candidate.link)) return
        if (!connecting.primary) return joined(started, connecting, candidate)
        connecting.verifying = true
        SHELL.execute {
            val handle = if (attempt === started && started.stage === connecting) Shell.primaryNetworkHandle(started.wifi.ssid) else 0L
            handler.post {
                if (attempt !== started || started.stage !== connecting) return@post
                connecting.verifying = false
                val latest = connecting.candidate.ready()
                val verified = connecting.candidate.verified(candidate) { it.networkHandle == handle }
                if (verified != null && hasUsableAddress(verified.link) &&
                    wifiSsidMatches((verified.caps.transportInfo as? WifiInfo)?.ssid, started.wifi.ssid)
                ) {
                    joined(started, connecting, verified)
                } else if (latest != null && latest.generation != candidate.generation) {
                    check(started, connecting)
                }
            }
        }
    }

    private fun joined(
        started: Attempt,
        connecting: Stage.Connecting,
        candidate: WifiCandidate.Snapshot<Network, NetworkCapabilities, LinkProperties>,
    ) {
        val iface = candidate.link.interfaceName ?: return
        started.stopTimers()
        val mac = mac(iface, candidate.caps.transportInfo as? WifiInfo, started.wifi.ssid, connecting.primary)
        val joined = Stage.Joined(connecting, candidate.network, iface, mac)
        started.stage = joined
        Log.i(TAG, "Accessory WiFi joined: network=${candidate.network.networkHandle} iface=$iface")
        started.claim?.let { handOver(started, it, joined) }
    }

    /** Randomised per network. The WiFi service only answers the shell for the phone's main one. */
    private fun mac(iface: String, info: WifiInfo?, ssid: String, primary: Boolean): String? {
        val lookup = MacLookup.through(
            "sysfs" to { sysfsMac(iface) },
            "app" to { info?.macAddress },
            "interface" to { hardwareMac(iface) },
            "service" to { Shell.wifiMac(ssid.takeUnless { primary }) },
            "dump" to { Shell.interfaceMac(iface) },
            "saved" to { savedMacs.of(ssid) },
        )
        Reports.log("Phone's WiFi address, ${if (primary) "primary" else "second"} network: ${lookup.summary()}")
        lookup.real?.let { savedMacs.save(ssid, it) }
        return lookup.real
    }

    private fun handOver(started: Attempt, claim: Claim, on: Stage.Joined) {
        if (connectivity.getNetworkCapabilities(on.network) == null ||
            !bindVerified(on.network, connectivity::bindProcessToNetwork) { connectivity.boundNetworkForProcess }
        ) {
            fail(started, "could not bind the accessory WiFi network")
            return
        }
        releaseLocks()
        multicast = acquireOptionalWifiLock("multicast", { wifi.createMulticastLock("slipstream") },
            { it.setReferenceCounted(false); it.acquire() }, { if (it.isHeld) it.release() }, ::wifiLockError)
        // API 34+ maps high-performance to low-latency, which is not guaranteed
        // effective in the background or with the physical display off.
        @Suppress("DEPRECATION")
        val modes = if (Build.VERSION.SDK_INT >= 34) listOf(WifiManager.WIFI_MODE_FULL_LOW_LATENCY)
        else listOf(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WifiManager.WIFI_MODE_FULL_HIGH_PERF)
        locks = modes.mapNotNull { mode ->
            acquireOptionalWifiLock("mode=$mode", { wifi.createWifiLock(mode, "slipstream") },
                { it.setReferenceCounted(false); it.acquire() }, { if (it.isHeld) it.release() }, ::wifiLockError)
        }
        health = object : Runnable {
            override fun run() {
                if (attempt !== started || started.stage !== on) return
                val info = connectivity.getNetworkCapabilities(on.network)?.transportInfo as? WifiInfo
                Log.i(TAG, "WiFi health network=${on.network.networkHandle} bound=${connectivity.boundNetworkForProcess == on.network} " +
                    "rssi=${info?.rssi} frequency=${info?.frequency} linkMbps=${info?.linkSpeed} " +
                    "interactive=${power.isInteractive} api=${Build.VERSION.SDK_INT} elapsedRealtimeMs=${SystemClock.elapsedRealtime()} " +
                    "wifiLocksHeld=${locks.count { it.isHeld }}/${modes.size} wifiLowLatencyEffective=unknown")
                handler.postDelayed(this, HEALTH_INTERVAL_MS)
            }
        }.also { handler.post(it) }
        claim.result.joined(on.iface, on.mac)
    }

    private fun unregister(callback: ConnectivityManager.NetworkCallback) {
        try {
            connectivity.unregisterNetworkCallback(callback)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "WiFi callback already released", e)
        }
    }

    private fun fail(failed: Attempt, reason: String) {
        if (attempt !== failed) return
        Log.w(TAG, "WiFi join failed: $reason")
        leave()
        failed.claim?.result?.failed(reason)
    }

    private fun releaseLocks() {
        health?.let(handler::removeCallbacks)
        health = null
        val oldMulticast = multicast
        multicast = null
        val oldLocks = locks
        locks = emptyList()
        oldMulticast?.let { releaseOptionalWifiLock("multicast", { if (it.isHeld) it.release() }, ::wifiLockError) }
        oldLocks.forEach { lock -> releaseOptionalWifiLock("wifi", { if (lock.isHeld) lock.release() }, ::wifiLockError) }
    }

    private fun wifiLockError(step: String, e: RuntimeException) {
        Log.w(TAG, "Optional WiFi lock $step failed", e)
    }

    /** Leaves unless another session has claimed the WiFi since [result]'s did. */
    fun leave(result: Result) {
        if (attempt?.claim?.result === result) leave()
    }

    /** Leaves an early join no session has claimed. */
    fun leaveUnclaimed(details: WifiDetails? = null) {
        val current = attempt
        if (current?.claim == null && (details == null || current?.wifi == details)) leave()
    }

    /** Releasing the request drops the connection. */
    fun leave() {
        val left = attempt
        attempt = null
        connectivity.bindProcessToNetwork(null)
        releaseLocks()
        if (left == null) return
        left.stopTimers()
        val connecting = when (val stage = left.stage) {
            Stage.Asking, Stage.FallingBack -> null
            is Stage.Connecting -> stage
            is Stage.Joined -> stage.from
        }
        connecting?.let { unregister(it.callback) }
        if (connecting?.primary != false) SHELL.execute { Shell.leavePrimary(left.wifi.ssid) }
    }
}
