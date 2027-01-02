package io.github.cfraz89.slipstream

/** A duplicate down is a repeat of the original press, including its down time and modifier state. */
internal class HeldKey(val at: Long, val meta: Int) {
    private var count = 0
    private var longPressed = false

    fun repeat(): Int {
        if (count < Int.MAX_VALUE) count++
        return count
    }

    data class Repeat(val count: Int, val longPress: Boolean)

    fun timedRepeat(): Repeat = Repeat(repeat(), !longPressed).also { longPressed = true }
}
