package io.github.cfraz89.slipstream.aa

import java.nio.ByteBuffer

/** A complete Annex B access unit. The caller must consume an assembled unit before the next fragment. */
internal data class AaVideoUnit(val bytes: ByteArray, val offset: Int, val size: Int, val nals: Int, val sourceTimestamp: ULong? = null) {
    val hasPicture get() = nals and PICTURE != 0
    val hasIdr get() = nals and IDR != 0
    val parameters get() = nals and PARAMETERS
    val configOnly get() = !hasPicture && parameters != 0

    companion object {
        const val SPS = 1 shl 7
        const val PPS = 1 shl 8
        const val PARAMETERS = SPS or PPS
        private const val IDR = 1 shl 5
        private const val PICTURE = 0b111110

        internal fun prefixLength(bytes: ByteArray, i: Int, end: Int): Int = when {
            i + 2 >= end || bytes[i].toInt() != 0 || bytes[i + 1].toInt() != 0 -> 0
            bytes[i + 2].toInt() == 1 -> 3
            i + 3 < end && bytes[i + 2].toInt() == 0 && bytes[i + 3].toInt() == 1 -> 4
            else -> 0
        }

        fun inspect(bytes: ByteArray, offset: Int, size: Int): AaVideoUnit? {
            if (offset < 0 || size < 0 || offset > bytes.size - size) return null
            val end = offset + size
            if (prefixLength(bytes, offset, end) == 0) return null
            var nals = 0
            var i = offset
            while (i < end) {
                val prefix = prefixLength(bytes, i, end)
                if (prefix == 0) {
                    i++
                    continue
                }
                val header = i + prefix
                if (header >= end) return null
                val value = bytes[header].toInt() and 0xff
                val type = value and 0x1f
                if (value and 0x80 != 0 || type == 0) return null
                nals = nals or (1 shl type)
                i = header + 1
            }
            return AaVideoUnit(bytes, offset, size, nals)
        }
    }
}

/** A bound on an entire access unit, not an individual encrypted fragment. */
internal class AaVideoAssembler(capacity: Int) {
    sealed interface Result {
        data object Other : Result
        data class Partial(val replaced: Boolean = false) : Result
        data class Complete(val unit: AaVideoUnit, val replaced: Boolean) : Result
        data class Invalid(val why: String) : Result
    }

    // Store the plaintext header as well as the access unit. This preserves the exact
    // length domain of the extended AAP field, even if a timestamp or start code is split.
    private val assembly = ByteBuffer.allocate(capacity + MAX_HEADER)
    private data class Fragmented(val type: Int, val expected: Int)
    private var current: Fragmented? = null

    fun reset() {
        current = null
        assembly.clear()
    }

    fun accept(flags: Int, type: Int, bytes: ByteArray, size: Int, total: Long? = null): Result {
        return when (flags) {
            ONLY, FIRST -> {
                if (type !in 0..1 && type != AapMessage.UNTYPED) return Result.Other
                val replaced = current != null
                reset()
                if (type == AapMessage.UNTYPED || size < AapMessage.TYPE_SIZE || size > bytes.size) {
                    return Result.Invalid("invalid video message header")
                }
                if (flags == ONLY) {
                    val unit = inspect(type, bytes, size)
                        ?: return Result.Invalid("invalid Annex B access unit or oversized message")
                    Result.Complete(unit, replaced)
                } else {
                    if (total == null || total < size.toLong() || total > assembly.capacity().toLong()) {
                        return Result.Invalid("invalid declared video message size: $total, first=$size")
                    }
                    current = Fragmented(type, total.toInt())
                    assembly.put(bytes, 0, size)
                    Result.Partial(replaced)
                }
            }
            MIDDLE, LAST -> {
                val active = current ?: return Result.Invalid("orphan video fragment")
                val remaining = active.expected - assembly.position()
                if (size < 0 || size > bytes.size || size > remaining || (size == 0 && flags == MIDDLE)) {
                    reset()
                    return Result.Invalid("video fragment exceeds declared size")
                }
                assembly.put(bytes, 0, size)
                if (flags == MIDDLE) Result.Partial()
                else {
                    val count = assembly.position()
                    if (count != active.expected) {
                        reset()
                        return Result.Invalid("incomplete video message: $count of ${active.expected} bytes")
                    }
                    val unit = inspect(active.type, assembly.array(), count)
                    reset()
                    unit?.let { Result.Complete(it, false) } ?: Result.Invalid("invalid assembled Annex B access unit")
                }
            }
            else -> Result.Other
        }
    }

    private fun inspect(type: Int, bytes: ByteArray, size: Int): AaVideoUnit? {
        if (size > bytes.size || size < 0) return null
        // DATA carries a timestamp, CONFIG does not. Accept the other header form if the peer
        // puts its Annex B data there.
        val primary = if (type == 0) MAX_HEADER else AapMessage.TYPE_SIZE
        val alternate = if (type == 0) AapMessage.TYPE_SIZE else MAX_HEADER
        val start = when {
            AaVideoUnit.prefixLength(bytes, primary, size) != 0 -> primary
            AaVideoUnit.prefixLength(bytes, alternate, size) != 0 -> alternate
            else -> return null
        }
        if (size - start > assembly.capacity() - MAX_HEADER) return null
        val unit = AaVideoUnit.inspect(bytes, start, size - start) ?: return null
        // Preserve the decoder's existing preference for the normal header.
        // For diagnostics, though, two plausible prefixes make the source clock
        // ambiguous: the peer may actually have sent untimed Annex B data.
        val timestamp = if (type == 0 && start == MAX_HEADER &&
            AaVideoUnit.prefixLength(bytes, AapMessage.TYPE_SIZE, size) == 0
        ) {
            ByteBuffer.wrap(bytes, AapMessage.TYPE_SIZE, Long.SIZE_BYTES).long.toULong()
        } else null
        return unit.copy(sourceTimestamp = timestamp)
    }

    companion object {
        const val ONLY = 11
        const val FIRST = 9
        const val MIDDLE = 8
        const val LAST = 10
        private const val MAX_HEADER = 10
    }
}

/** A failed submission cannot establish reference or configuration state. */
internal class AaVideoReference {
    private var configuration = 0
    var synced = false
        private set

    fun maySubmit(unit: AaVideoUnit): Boolean = when {
        synced -> true
        unit.hasIdr -> (configuration or unit.parameters) == AaVideoUnit.PARAMETERS
        unit.hasPicture -> false
        else -> unit.configOnly
    }

    fun submitted(unit: AaVideoUnit) {
        configuration = configuration or unit.parameters
        if (unit.hasIdr) synced = true
    }

    fun lose() { synced = false }

    fun reset() {
        lose()
        configuration = 0
    }
}

/** Release an unsuccessful candidate before trying the next decoder. */
internal fun <C> firstConfiguredAaCodec(
    names: List<String?>,
    create: (String?) -> C,
    configure: (C) -> Unit,
    release: (C) -> Unit,
    failure: (String?, Exception) -> Unit,
): C? {
    for (name in names) {
        val candidate = try {
            create(name)
        } catch (e: Exception) {
            failure(name, e)
            continue
        }
        try {
            configure(candidate)
            return candidate
        } catch (e: Exception) {
            try {
                release(candidate)
            } catch (cleanup: Exception) {
                e.addSuppressed(cleanup)
            }
            failure(name, e)
        }
    }
    return null
}

/** A stall requires sustained picture demand, not time spent on a still screen. */
internal class AaDecoderDemand(private val stallMs: Long) {
    private var since: Long? = null
    private var lastInput: Long? = null

    @Synchronized
    fun input(now: Long) {
        if (since == null || now - (lastInput ?: now) >= 1_000L) since = now
        lastInput = now
    }

    @Synchronized
    fun output() {
        since = null
    }

    @Synchronized
    fun stalled(now: Long): Boolean =
        since?.let { now - it >= stallMs } == true &&
            lastInput?.let { now - it < 1_000L } == true
}

/** A configured codec can still expose unusable input slots. Do not retry it in this session. */
internal class AaCodecChoices(names: List<String>) {
    private val candidates = if (names.isEmpty()) listOf(null) else names
    private val rejected = mutableSetOf<String?>()

    fun available(): List<String?> = candidates.filterNot { it in rejected }

    fun reject(name: String?) {
        rejected += name
    }
}
