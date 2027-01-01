package io.github.cfraz89.slipstream.aa

import java.nio.ByteBuffer

/** A complete Annex B access unit. The caller must consume an assembled unit before the next fragment. */
internal data class AaVideoUnit(val bytes: ByteArray, val offset: Int, val size: Int, val nals: Int) {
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

    private val assembly = ByteBuffer.allocate(capacity)
    private var collecting = false

    fun reset() {
        collecting = false
        assembly.clear()
    }

    fun accept(flags: Int, type: Int, bytes: ByteArray, size: Int): Result {
        return when (flags) {
            ONLY, FIRST -> {
                if (type !in 0..1) return Result.Other
                val replaced = collecting
                reset()
                val start = payloadStart(type, bytes, size, flags == FIRST)
                    ?: return Result.Invalid("invalid first video payload")
                if (size - start > assembly.capacity()) return Result.Invalid("video access unit too large")
                if (flags == ONLY) {
                    val unit = AaVideoUnit.inspect(bytes, start, size - start)
                        ?: return Result.Invalid("invalid Annex B access unit")
                    Result.Complete(unit, replaced)
                } else {
                    collecting = true
                    assembly.put(bytes, start, size - start)
                    Result.Partial(replaced)
                }
            }
            MIDDLE, LAST -> {
                if (!collecting) return Result.Invalid("orphan video fragment")
                if (size <= 0 || size > bytes.size || size > assembly.remaining()) {
                    reset()
                    return Result.Invalid("video fragment overflow")
                }
                assembly.put(bytes, 0, size)
                if (flags == MIDDLE) Result.Partial()
                else {
                    val count = assembly.position()
                    val unit = AaVideoUnit.inspect(assembly.array(), 0, count)
                    reset()
                    unit?.let { Result.Complete(it, false) } ?: Result.Invalid("invalid assembled Annex B access unit")
                }
            }
            else -> Result.Other
        }
    }

    private fun payloadStart(type: Int, bytes: ByteArray, size: Int, partial: Boolean): Int? {
        if (size > bytes.size || size < 0) return null
        // DATA carries a timestamp, CONFIG does not. Accept the other header form if the peer
        // puts its Annex B data there.
        val primary = if (type == 0) 10 else 2
        val alternate = if (type == 0) 2 else 10
        return when {
            AaVideoUnit.prefixLength(bytes, primary, size) != 0 -> primary
            partial && size - primary in 0..3 && (primary until size).all { bytes[it].toInt() == 0 } -> primary
            AaVideoUnit.prefixLength(bytes, alternate, size) != 0 -> alternate
            else -> null
        }
    }

    companion object {
        const val ONLY = 11
        const val FIRST = 9
        const val MIDDLE = 8
        const val LAST = 10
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
