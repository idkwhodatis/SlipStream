package io.github.cfraz89.slipstream

import io.github.cfraz89.slipstream.aa.AaVideoAssembler
import io.github.cfraz89.slipstream.aa.AaVideoReference
import io.github.cfraz89.slipstream.aa.AaVideoUnit
import io.github.cfraz89.slipstream.aa.firstConfiguredAaCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AaVideoUnitTest {
    private val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42)
    private val pps = byteArrayOf(0, 0, 1, 0x68, 2)
    private val idr = byteArrayOf(0, 0, 1, 0x65, 3)
    private val delta = byteArrayOf(0, 0, 1, 0x41, 4)

    private fun unit(bytes: ByteArray) = requireNotNull(AaVideoUnit.inspect(bytes, 0, bytes.size))
    private fun frame(bytes: ByteArray) = ByteArray(10) + bytes
    private fun config(bytes: ByteArray) = byteArrayOf(0, 1) + bytes

    @Test
    fun configurationWithPictureIsNotCodecConfig() {
        assertTrue(unit(sps + pps).configOnly)
        val combined = unit(sps + pps + idr)
        assertFalse(combined.configOnly)
        assertTrue(combined.hasIdr)
        assertTrue(combined.hasPicture)
        assertEquals(AaVideoUnit.PARAMETERS, combined.parameters)
        assertFalse(unit(delta).hasIdr)
        assertNull(AaVideoUnit.inspect(byteArrayOf(0, 0, 1), 0, 3))
        assertNull(AaVideoUnit.inspect(byteArrayOf(0, 0, 1, 0x80.toByte(), 1), 0, 5))
    }

    @Test
    fun fragmentedAccessUnitIsNeverSubmittedUntilComplete() {
        val assembly = AaVideoAssembler(64)
        val bytes = sps + pps + idr
        val first = frame(bytes.copyOfRange(0, 8))
        assertTrue(assembly.accept(AaVideoAssembler.FIRST, 0, first, first.size) is AaVideoAssembler.Result.Partial)
        assertTrue(assembly.accept(AaVideoAssembler.MIDDLE, 0, bytes.copyOfRange(8, 11), 3) is AaVideoAssembler.Result.Partial)
        val last = bytes.copyOfRange(11, bytes.size)
        val result = assembly.accept(AaVideoAssembler.LAST, 2, last, last.size) as AaVideoAssembler.Result.Complete
        assertArrayEquals(bytes, result.unit.bytes.copyOfRange(result.unit.offset, result.unit.offset + result.unit.size))
        assertTrue(result.unit.hasIdr)
        assertFalse(result.unit.configOnly)
        assertTrue(assembly.accept(AaVideoAssembler.LAST, 2, last, last.size) is AaVideoAssembler.Result.Invalid)
    }

    @Test
    fun annexBPrefixMayCrossFragmentBoundary() {
        val assembler = AaVideoAssembler(64)
        val first = frame(byteArrayOf(0, 0))
        assertTrue(assembler.accept(AaVideoAssembler.FIRST, 0, first, first.size) is AaVideoAssembler.Result.Partial)
        val last = byteArrayOf(1, 0x65, 3)
        val result = assembler.accept(AaVideoAssembler.LAST, 0, last, last.size) as AaVideoAssembler.Result.Complete
        assertArrayEquals(idr, result.unit.bytes.copyOfRange(0, result.unit.size))
    }

    @Test
    fun orphanMalformedOverflowAndReplacedUnitsCannotCarryReferences() {
        val assembly = AaVideoAssembler(16)
        val start = frame(sps + pps)
        assertTrue(assembly.accept(AaVideoAssembler.MIDDLE, 0, delta, delta.size) is AaVideoAssembler.Result.Invalid)
        assertTrue(assembly.accept(AaVideoAssembler.FIRST, 0, start, start.size) is AaVideoAssembler.Result.Partial)
        assertTrue(assembly.accept(AaVideoAssembler.LAST, 0, idr + delta, idr.size + delta.size) is AaVideoAssembler.Result.Invalid)
        assertTrue(assembly.accept(AaVideoAssembler.LAST, 0, idr, idr.size) is AaVideoAssembler.Result.Invalid)
        assertTrue(assembly.accept(AaVideoAssembler.FIRST, 0, frame(byteArrayOf(1, 2, 3, 4)), 14) is AaVideoAssembler.Result.Invalid)
        assertTrue(assembly.accept(AaVideoAssembler.LAST, 0, idr, idr.size) is AaVideoAssembler.Result.Invalid)
        assertTrue(assembly.accept(AaVideoAssembler.FIRST, 0, start, start.size) is AaVideoAssembler.Result.Partial)
        val cfg = config(sps + pps)
        val complete = assembly.accept(AaVideoAssembler.ONLY, 1, cfg, cfg.size) as AaVideoAssembler.Result.Complete
        assertTrue(complete.replaced)
        assertTrue(complete.unit.configOnly)
        assertEquals(AaVideoAssembler.Result.Other, assembly.accept(AaVideoAssembler.ONLY, 0x8001, cfg, cfg.size))
    }

    @Test
    fun onlySuccessfullySubmittedUnitsCanRestoreReference() {
        val reference = AaVideoReference()
        assertFalse(reference.maySubmit(unit(delta)))
        assertFalse(reference.maySubmit(unit(idr)))
        assertTrue(reference.maySubmit(unit(sps)))
        // Submission failed, so even an inline PPS/IDR is not enough.
        assertFalse(reference.maySubmit(unit(pps + idr)))
        reference.submitted(unit(sps))
        assertTrue(reference.maySubmit(unit(pps + idr)))
        assertFalse(reference.synced)
        reference.submitted(unit(pps + idr))
        assertTrue(reference.synced)
        assertTrue(reference.maySubmit(unit(delta)))
        reference.lose()
        assertFalse(reference.maySubmit(unit(delta)))
        assertTrue(reference.maySubmit(unit(idr)))
        reference.reset()
        assertFalse(reference.maySubmit(unit(idr)))
        assertTrue(reference.maySubmit(unit(sps + pps + idr)))
    }

    @Test
    fun codecFallbackReleasesFailedInstancesAndSkipsCreationFailures() {
        val created = mutableListOf<String>()
        val released = mutableListOf<String>()
        val failures = mutableListOf<String?>()
        val result = firstConfiguredAaCodec(
            listOf("missing", "hardware", "software"),
            { name ->
                val selected = requireNotNull(name)
                if (selected == "missing") throw IllegalStateException("unavailable")
                created += selected
                selected
            },
            { candidate -> if (candidate == "hardware") throw IllegalArgumentException("profile") },
            { released += it },
            { name, _ -> failures += name },
        )
        assertEquals("software", result)
        assertEquals(listOf("hardware", "software"), created)
        assertEquals(listOf("hardware"), released)
        assertEquals(listOf("missing", "hardware"), failures)
        assertNotNull(result)
    }
}
