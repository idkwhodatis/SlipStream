package io.github.cfraz89.slipstream

import android.bluetooth.BluetoothSocket
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.concurrent.atomic.AtomicReference

/** An iAP channel the device has spoken on. */
class IapChannel(val socket: BluetoothSocket, val input: InputStream) {
    internal var inboundTiming: InboundIapTiming? = null
}

/** [input] from its start, once something comes in on it; null if it closes first. Blocks. */
fun spokenOn(input: InputStream): InputStream? = try {
    val first = ByteArray(FIRST_BYTES)
    val n = input.read(first)
    if (n > 0) SequenceInputStream(ByteArrayInputStream(first, 0, n), input) else null
} catch (ignored: IOException) {
    null
}

private const val FIRST_BYTES = 256

/** Only the first bytes of a live channel can promote it to an iAP session. */
internal class IapHandshake(initial: Phase) {
    enum class Phase { ACCEPTED, CONNECTING, AWAITING_SPEECH, SPOKEN, EXPIRED }

    private val state = AtomicReference(initial)
    val phase: Phase get() = state.get()

    fun listen() = state.compareAndSet(Phase.ACCEPTED, Phase.AWAITING_SPEECH)
    fun connected() = state.compareAndSet(Phase.CONNECTING, Phase.AWAITING_SPEECH)
    fun spoke() = state.compareAndSet(Phase.AWAITING_SPEECH, Phase.SPOKEN)
    fun expire(expected: Phase): Boolean =
        (expected == Phase.ACCEPTED || expected == Phase.CONNECTING || expected == Phase.AWAITING_SPEECH) &&
            state.compareAndSet(expected, Phase.EXPIRED)
}


internal data class InboundIapTiming(val acceptedAt: Long, val listeningAt: Long, val firstByteAt: Long)

/** Bounded elapsed-realtime lease, including time spent waiting for the handler.
 * State/timestamps are accessed under Bluetooth's channel lock. The first-byte deadline
 * cannot be extended by a different timer or by a delayed Handler callback.
 */
internal class InboundIapWindow(val acceptedAt: Long) {
    companion object {
        // Successful old AutoKit sessions took up to 14.8 s from accept to dispatch.
        const val WAIT_MS = 20_000L
    }

    val handshake = IapHandshake(IapHandshake.Phase.ACCEPTED)
    val deadline = acceptedAt + WAIT_MS
    private var listeningAt: Long? = null

    fun listen(now: Long): Boolean {
        if (now >= deadline || !handshake.listen()) return false
        listeningAt = now
        return true
    }

    fun spoke(now: Long): InboundIapTiming? {
        val listening = listeningAt ?: return null
        if (now >= deadline || !handshake.spoke()) return null
        return InboundIapTiming(acceptedAt, listening, now)
    }

    fun expire(now: Long) = now >= deadline && handshake.expire(handshake.phase)

    /** Idle admission must not count an expired reservation just because its Handler has not
     * executed the timeout yet. Never reclaim a spoken owner or a parked, started spare
     * while the session remains active.
     */
    fun reclaimExpired(now: Long, sessionActive: Boolean): Boolean = when (handshake.phase) {
        IapHandshake.Phase.EXPIRED -> !sessionActive
        IapHandshake.Phase.AWAITING_SPEECH -> !sessionActive && expire(now)
        else -> expire(now)
    }

    // SPOKEN owns the queued dispatch; it is posted atomically with the phase transition.
    // Poll with a non-zero delay in case a competing timer was already queued first.
    fun waitMs(now: Long): Long? = when (handshake.phase) {
        IapHandshake.Phase.ACCEPTED, IapHandshake.Phase.AWAITING_SPEECH -> (deadline - now).takeIf { it > 0L }
        IapHandshake.Phase.SPOKEN -> 1_000L
        else -> null
    }
}

/** Remove stale reservations and revoke their leases before the same admission counts slots.
 * Caller holds the channel lock. Close returned sockets outside it.
 */
internal fun <S, C> reclaimInboundSlots(
    channels: MutableMap<S, C>,
    now: Long,
    sessionActive: Boolean,
    matches: (S) -> Boolean,
    inbound: (C) -> InboundIapWindow?,
): List<S> {
    val closing = channels.entries.filter {
        matches(it.key) && inbound(it.value)?.reclaimExpired(now, sessionActive) == true
    }.map { it.key }
    closing.forEach(channels::remove)
    return closing
}

/** Both outbound phases have elapsed-time limits, independent of Handler uptime. */
internal class OutboundIapWindow(startedAt: Long, connectMs: Long, private val speakMs: Long) {
    private val connectDeadline = startedAt + connectMs
    private var speakDeadline: Long? = null
    val handshake = IapHandshake(IapHandshake.Phase.CONNECTING)

    fun beforeConnect(now: Long) = now < connectDeadline && handshake.phase == IapHandshake.Phase.CONNECTING

    fun connected(now: Long): Boolean {
        if (!beforeConnect(now) || !handshake.connected()) return false
        speakDeadline = now + speakMs
        return true
    }

    fun spoke(now: Long): Boolean =
        speakDeadline?.let { now < it && handshake.spoke() } == true

    fun connectExpired(now: Long) = now >= connectDeadline
    fun speechExpired(now: Long) = speakDeadline?.let { now >= it } == true
    fun speechWaitMs(now: Long) = (speakDeadline?.minus(now) ?: 0L).coerceAtLeast(0L)
}

/** One immutable maximum lifetime for speculative WiFi, not a new grace for each socket. */
internal class EarlyWifiWindow(startedAt: Long, waitMs: Long, graceMs: Long) {
    private val softDeadline = startedAt + waitMs
    private var due = softDeadline
    private val hardDeadline = softDeadline + graceMs
    private var disconnected = false
    private var retried = false
    private var promoting = false

    fun unlinked(now: Long, waitMs: Long) {
        if (promoting) return
        disconnected = true
        due = minOf(due, now + waitMs)
    }

    /** Only a genuine down/up transition can retry; never revive an elapsed lease. */
    fun relink(now: Long, inboundWaitMs: Long?): Boolean {
        if (promoting || !disconnected || waitMs(now, inboundWaitMs) == null) return false
        disconnected = false
        due = softDeadline
        if (retried) return false
        retried = true
        return true
    }

    /** First iAP bytes do not yet own WiFi. Keep the hard watchdog through negotiation. */
    fun promote(now: Long, inboundWaitMs: Long?) {
        if (waitMs(now, inboundWaitMs) != null) promoting = true
    }

    /** The next check, or null if the speculative route must be released now. */
    fun waitMs(now: Long, inboundWaitMs: Long?): Long? {
        if (now >= hardDeadline) return null
        if (promoting) return hardDeadline - now
        if (now < due) return due - now
        return inboundWaitMs?.coerceAtMost(hardDeadline - now)?.takeIf { it > 0L }
    }
}

/** A timed-out dial loses ownership even if socket creation has not returned yet. */
internal class IapDialSlot<T : Any> {
    private data class Attempt<T>(val owner: Any, val socket: T?, val address: String?)
    data class Expired<T>(val socket: T?)

    @Volatile private var active: Attempt<T>? = null
    val busy get() = active != null
    fun busyFor(address: String) = active?.address.equals(address, ignoreCase = true)

    @Synchronized
    fun reserve(owner: Any, address: String? = null): Boolean {
        if (active != null) return false
        active = Attempt(owner, null, address)
        return true
    }

    @Synchronized
    fun attach(owner: Any, socket: T): Boolean {
        val attempt = active ?: return false
        if (attempt.owner !== owner || attempt.socket != null) return false
        active = attempt.copy(socket = socket)
        return true
    }

    @Synchronized
    fun owns(owner: Any, socket: T): Boolean = active?.let {
        it.owner === owner && it.socket === socket
    } == true

    @Synchronized
    fun expire(owner: Any, expireConnecting: (T) -> Boolean): Expired<T>? {
        val attempt = active ?: return null
        if (attempt.owner !== owner) return null
        val socket = attempt.socket
        if (socket != null && !expireConnecting(socket)) return null
        active = null
        return Expired(socket)
    }

    @Synchronized
    fun release(owner: Any): Boolean {
        if (active?.owner !== owner) return false
        active = null
        return true
    }

    /** Superseding a target revokes even a reservation still waiting for socket creation. */
    @Synchronized
    fun revokeOther(address: String): Expired<T>? {
        val attempt = active ?: return null
        if (attempt.address.equals(address, ignoreCase = true)) return null
        active = null
        return Expired(attempt.socket)
    }

    @Synchronized
    fun revokeAddress(address: String): Expired<T>? {
        val attempt = active ?: return null
        if (!attempt.address.equals(address, ignoreCase = true)) return null
        active = null
        return Expired(attempt.socket)
    }

    @Synchronized
    fun clear() { active = null }
}

/** Selection priority is bounded in elapsed time even when the service handler sleeps. */
internal data class ManualIapTarget(val address: String, val deadline: Long) {
    fun active(now: Long) = now < deadline
    fun permits(other: String, now: Long) = !active(now) || address.equals(other, ignoreCase = true)
}

/** A selection is an identity, not an address or a timestamp; repeated taps can
 * select the same peer before a queued timeout from the previous selection runs.
 * Bluetooth serializes this together with channel and renewal admission.
 */
internal class ManualIapSelection {
    var current: ManualIapTarget? = null
        private set

    fun select(address: String, deadline: Long): ManualIapTarget =
        ManualIapTarget(address, deadline).also { current = it }

    fun clear(expected: ManualIapTarget): Boolean {
        if (current !== expected) return false
        current = null
        return true
    }
}

/** One ACL cycle, even for repeated attempts at the same address. The caller
 * checks competing channels and the service's owner at the last dispatch boundary.
 * All changes run under Bluetooth.channelLock; an already admitted Binder call
 * cannot be recalled, but one waiting for a shell binding must re-check.
 */
internal class IapRenewalPermit(
    private val deadline: Long = Long.MAX_VALUE,
    private val now: () -> Long = { 0L },
) {
    @Volatile var active = true
        private set
    var dropAdmitted = false
        private set
    private var restoreAdmitted = false
    private var down = false

    fun linkDropped() { down = true }

    fun revoke() { active = false }

    fun admitDrop(allowed: Boolean): Boolean {
        if (!active || now() >= deadline || !allowed || down || dropAdmitted || restoreAdmitted) return false
        dropAdmitted = true
        return true
    }

    fun admitRestore(allowed: Boolean): Boolean {
        if (!active || now() >= deadline || !allowed || !down || restoreAdmitted) return false
        restoreAdmitted = true
        return true
    }
}
