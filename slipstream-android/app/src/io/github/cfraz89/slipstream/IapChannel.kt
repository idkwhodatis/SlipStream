package io.github.cfraz89.slipstream

import android.bluetooth.BluetoothSocket
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.concurrent.atomic.AtomicReference

/** An iAP channel the device has spoken on. */
class IapChannel(val socket: BluetoothSocket, val input: InputStream)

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
    enum class Phase { CONNECTING, AWAITING_SPEECH, SPOKEN, EXPIRED }

    private val state = AtomicReference(initial)
    val phase: Phase get() = state.get()

    fun connected() = state.compareAndSet(Phase.CONNECTING, Phase.AWAITING_SPEECH)
    fun spoke() = state.compareAndSet(Phase.AWAITING_SPEECH, Phase.SPOKEN)
    fun expire(expected: Phase): Boolean =
        (expected == Phase.CONNECTING || expected == Phase.AWAITING_SPEECH) &&
            state.compareAndSet(expected, Phase.EXPIRED)
}


/** A timed-out dial loses ownership even if socket creation has not returned yet. */
internal class IapDialSlot<T : Any> {
    private data class Attempt<T>(val owner: Any, val socket: T?)
    data class Expired<T>(val socket: T?)

    @Volatile private var active: Attempt<T>? = null
    val busy get() = active != null

    @Synchronized
    fun reserve(owner: Any): Boolean {
        if (active != null) return false
        active = Attempt(owner, null)
        return true
    }

    @Synchronized
    fun attach(owner: Any, socket: T): Boolean {
        val attempt = active ?: return false
        if (attempt.owner !== owner || attempt.socket != null) return false
        active = Attempt(owner, socket)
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

    @Synchronized
    fun clear() { active = null }
}
