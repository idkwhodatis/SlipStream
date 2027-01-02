package io.github.cfraz89.slipstream

/** Each pointer belongs to the receiver of its DOWN. A late MOVE/UP cannot start or end a touch on
 * a replacement receiver, including a new socket on the same projection. */
internal class CapturedTouches<T : Any>(
    private val downTarget: (Float, Float) -> T?,
    private val current: (T) -> Boolean,
    private val deliver: (T, Int, Int, Float, Float) -> Boolean,
) : Touch {
    private val pointers = mutableMapOf<Int, T>()

    @Synchronized
    override fun touch(action: Int, pointer: Int, panelX: Float, panelY: Float): Boolean {
        val target = if (action == Touch.DOWN) {
            pointers.remove(pointer)
            downTarget(panelX, panelY)
        } else pointers[pointer]
        if (target == null || !current(target)) {
            pointers.remove(pointer)
            return false
        }
        if (action == Touch.DOWN) pointers[pointer] = target
        else if (action == Touch.UP) pointers.remove(pointer)
        val delivered = deliver(target, action, pointer, panelX, panelY)
        if (!delivered) pointers.remove(pointer)
        return delivered
    }
}
