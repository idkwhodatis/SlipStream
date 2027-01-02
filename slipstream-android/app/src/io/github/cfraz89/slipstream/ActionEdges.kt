package io.github.cfraz89.slipstream

/**
 * Several inputs (including different remotes) may map onto the same output key.
 * Each press owns its claim, so releasing one cannot release another. Repeated
 * downs still go through: they may be repeats or independent rotary/pad steps.
 * Confined to the input handler.
 */
internal class KeyEdges<T : Any>(
    private val key: (T) -> Any = { it },
    private val emit: (T, Boolean) -> Unit,
) {
    private val held = mutableMapOf<Any, MutableSet<Any>>()

    fun press(owner: Any, action: T, down: Boolean) {
        val output = key(action)
        if (down) {
            held.getOrPut(output) { mutableSetOf() }.add(owner)
            emit(action, true)
        } else retire(owner, action, true)
    }

    fun retire(owner: Any, action: T, release: Boolean) {
        val output = key(action)
        val owners = held[output] ?: return
        if (!owners.remove(owner)) return
        if (owners.isEmpty()) {
            held.remove(output)
            if (release) emit(action, false)
        }
    }
}

internal typealias ActionEdges = KeyEdges<Action>
