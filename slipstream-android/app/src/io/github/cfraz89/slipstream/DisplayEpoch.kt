package io.github.cfraz89.slipstream

/** An attachment's identity is not the kept virtual display id. */
internal class DisplayEpoch {
    private var next = 0L
    @Volatile private var active = 0L

    @Synchronized
    fun attach(): Long = (++next).also { active = it }

    fun current(): Long = active

    fun owns(epoch: Long): Boolean = epoch != 0L && active == epoch

    @Synchronized
    fun retire() { active = 0L }
}
