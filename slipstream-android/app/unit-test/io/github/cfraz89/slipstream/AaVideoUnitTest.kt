package io.github.cfraz89.slipstream

import io.github.cfraz89.slipstream.aa.AaCadence
import io.github.cfraz89.slipstream.aa.AaCodecChoices
import io.github.cfraz89.slipstream.aa.AaDecoderDemand
import io.github.cfraz89.slipstream.aa.AaVideoAssembler
import io.github.cfraz89.slipstream.aa.AaVideoReference
import io.github.cfraz89.slipstream.aa.AaVideoUnit
import io.github.cfraz89.slipstream.aa.AapMessage
import io.github.cfraz89.slipstream.aa.Channel
import io.github.cfraz89.slipstream.aa.completeAapWrap
import io.github.cfraz89.slipstream.aa.firstConfiguredAaCodec
import io.github.cfraz89.slipstream.aa.validAapCiphertextLength
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status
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
    fun sourceClockCountsPicturesAndNeverSubtractsAcrossWrapOrMissingHeader() {
        val cadence = AaCadence()
        cadence.picture(ULong.MAX_VALUE - 10u)
        cadence.picture(ULong.MAX_VALUE)
        assertEquals(10uL, cadence.take().max)
        cadence.picture(0uL)
        cadence.picture(50uL)
        cadence.picture(50uL)
        val afterWrap = cadence.take()
        assertEquals(1L, afterWrap.epoch)
        assertEquals(50uL, afterWrap.min)
        assertEquals(1L, afterWrap.duplicates)
        cadence.picture(null)
        cadence.picture(1000uL)
        val afterMissing = cadence.take()
        assertEquals(7L, afterMissing.pictures)
        assertEquals(6L, afterMissing.timed)
        assertEquals(2L, afterMissing.epoch)
        assertNull(afterMissing.min)
        assertEquals(1L, afterMissing.missing)
        cadence.picture(1020uL)
        assertEquals(20uL, cadence.take().min)
    }

    @Test
    fun sourceTimestampIsReadOnlyFromNormalDataHeader() {
        val assembly = AaVideoAssembler(64)
        val timed = frame(delta)
        timed[9] = 42
        val result = assembly.accept(AaVideoAssembler.ONLY, 0, timed, timed.size) as AaVideoAssembler.Result.Complete
        assertEquals(42uL, result.unit.sourceTimestamp)
        val configured = config(sps)
        val result2 = assembly.accept(AaVideoAssembler.ONLY, 1, configured, configured.size) as AaVideoAssembler.Result.Complete
        assertNull(result2.unit.sourceTimestamp)
    }

    @Test
    fun ambiguousDataHeaderDoesNotInventSourceClock() {
        val assembly = AaVideoAssembler(64)
        // Both the normal and compatibility offsets have an Annex B prefix.
        // Keep the existing decoder offset, but do not interpret the initial
        // Annex B bytes as a timestamp for the cadence diagnostics.
        val ambiguous = byteArrayOf(0, 0, 0, 0, 0, 1, 0x41, 4, 5, 6) + delta
        val result = assembly.accept(AaVideoAssembler.ONLY, 0, ambiguous, ambiguous.size) as AaVideoAssembler.Result.Complete
        assertEquals(10, result.unit.offset)
        assertTrue(result.unit.hasPicture)
        assertNull(result.unit.sourceTimestamp)
        val untimed = byteArrayOf(0, 0) + idr
        val alternate = assembly.accept(AaVideoAssembler.ONLY, 0, untimed, untimed.size) as AaVideoAssembler.Result.Complete
        assertEquals(2, alternate.unit.offset)
        assertNull(alternate.unit.sourceTimestamp)
    }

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
        assertTrue(assembly.accept(AaVideoAssembler.FIRST, 0, first, first.size, (10 + bytes.size).toLong()) is AaVideoAssembler.Result.Partial)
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
        assertTrue(assembler.accept(AaVideoAssembler.FIRST, 0, first, first.size, (10 + idr.size).toLong()) is AaVideoAssembler.Result.Partial)
        val last = byteArrayOf(1, 0x65, 3)
        val result = assembler.accept(AaVideoAssembler.LAST, 0, last, last.size) as AaVideoAssembler.Result.Complete
        assertArrayEquals(idr, result.unit.bytes.copyOfRange(result.unit.offset, result.unit.offset + result.unit.size))
    }

    @Test
    fun orphanMalformedOverflowAndReplacedUnitsCannotCarryReferences() {
        val assembly = AaVideoAssembler(16)
        val start = frame(sps + pps)
        assertTrue(assembly.accept(AaVideoAssembler.MIDDLE, 0, delta, delta.size) is AaVideoAssembler.Result.Invalid)
        assertTrue(assembly.accept(AaVideoAssembler.FIRST, 0, start, start.size, (start.size + idr.size).toLong()) is AaVideoAssembler.Result.Partial)
        assertTrue(assembly.accept(AaVideoAssembler.LAST, 0, idr + delta, idr.size + delta.size) is AaVideoAssembler.Result.Invalid)
        assertTrue(assembly.accept(AaVideoAssembler.LAST, 0, idr, idr.size) is AaVideoAssembler.Result.Invalid)
        assertTrue(assembly.accept(AaVideoAssembler.FIRST, 0, frame(byteArrayOf(1, 2, 3, 4)), 14, 13L) is AaVideoAssembler.Result.Invalid)
        assertTrue(assembly.accept(AaVideoAssembler.LAST, 0, idr, idr.size) is AaVideoAssembler.Result.Invalid)
        assertTrue(assembly.accept(AaVideoAssembler.FIRST, 0, start, start.size, (start.size + idr.size).toLong()) is AaVideoAssembler.Result.Partial)
        val cfg = config(sps + pps)
        val complete = assembly.accept(AaVideoAssembler.ONLY, 1, cfg, cfg.size) as AaVideoAssembler.Result.Complete
        assertTrue(complete.replaced)
        assertTrue(complete.unit.configOnly)
        assertEquals(AaVideoAssembler.Result.Other, assembly.accept(AaVideoAssembler.ONLY, 0x8001, cfg, cfg.size))
    }

    @Test
    fun declaredPlaintextLengthRejectsAnOtherwiseValidTruncatedIdr() {
        val assembler = AaVideoAssembler(64)
        val intended = idr + byteArrayOf(5, 6, 7, 8, 9)
        val first = frame(intended.copyOfRange(0, 4))
        val last = intended.copyOfRange(7, 10)
        assertNotNull(AaVideoUnit.inspect(intended.copyOfRange(0, 4) + last, 0, 7))
        assertTrue(assembler.accept(9, 0, first, first.size, (10 + intended.size).toLong()) is AaVideoAssembler.Result.Partial)
        assertTrue(assembler.accept(10, AapMessage.UNTYPED, last, last.size) is AaVideoAssembler.Result.Invalid)
        assertTrue(assembler.accept(10, AapMessage.UNTYPED, last, last.size) is AaVideoAssembler.Result.Invalid)
        // A new message after an abandoned fragment can still establish a complete frame.
        val fresh = frame(sps + pps + idr)
        assertTrue(assembler.accept(11, 0, fresh, fresh.size) is AaVideoAssembler.Result.Complete)
    }

    @Test
    fun advertisedSizeIsUnsignedBoundedAndIncludesHeader() {
        val assembler = AaVideoAssembler(16)
        val first = frame(idr)
        assertEquals(4_294_967_295L, AapMessage.getUnsignedInt(ByteArray(4) { -1 }, 0))
        assertTrue(assembler.accept(9, 0, first, first.size, 4_294_967_295L) is AaVideoAssembler.Result.Invalid)
        assertTrue(assembler.accept(9, 0, first, first.size, idr.size.toLong()) is AaVideoAssembler.Result.Invalid)
        assertTrue(assembler.accept(9, 0, first, first.size) is AaVideoAssembler.Result.Invalid)
        assertTrue(assembler.accept(9, 0, first, first.size, 26L) is AaVideoAssembler.Result.Partial)
        assertTrue(assembler.accept(10, AapMessage.UNTYPED, ByteArray(12), 12) is AaVideoAssembler.Result.Invalid)
    }

    @Test
    fun decryptedContinuationDoesNotReadTypeAndSingleByteTailCompletesMessage() {
        val assembler = AaVideoAssembler(64)
        val whole = frame(sps + pps + idr)
        val firstBytes = whole.copyOfRange(0, whole.size - 1)
        val lastBytes = whole.copyOfRange(whole.size - 1, whole.size)
        val first = AapMessage.decrypted(Channel.VIDEO, AaVideoAssembler.FIRST, firstBytes, whole.size.toLong())
        assertTrue(first.isMediaStart)
        assertFalse(first.isContinuation)
        assertEquals(whole.size.toLong(), first.totalPlaintextSize)
        fun accept(m: AapMessage) = assembler.accept(m.flags.toInt(), m.type, m.data, m.size, m.totalPlaintextSize)
        assertTrue(accept(first) is AaVideoAssembler.Result.Partial)
        val last = AapMessage.decrypted(Channel.VIDEO, AaVideoAssembler.LAST, lastBytes, null)
        assertEquals(AapMessage.UNTYPED, last.type)
        assertEquals(0, last.dataOffset)
        assertTrue(last.isContinuation)
        assertFalse(last.isMediaStart)
        val completed = accept(last) as AaVideoAssembler.Result.Complete
        assertArrayEquals(sps + pps + idr, completed.unit.bytes.copyOfRange(completed.unit.offset, completed.unit.offset + completed.unit.size))
        for (type in 0..1) {
            val middle = AapMessage.decrypted(Channel.VIDEO, AaVideoAssembler.MIDDLE, byteArrayOf(0, type.toByte()), null)
            assertEquals(AapMessage.UNTYPED, middle.type)
            assertFalse(middle.isMediaStart)
        }
        assertTrue(AapMessage.decrypted(Channel.VIDEO, AaVideoAssembler.ONLY, whole, null).isMediaStart)
    }

    @Test
    fun plaintextHeaderMayBeSplitAndOtherChannelControlDoesNotChangeAssembly() {
        val assembler = AaVideoAssembler(64)
        val whole = frame(idr)
        val first = whole.copyOfRange(0, 3)
        val last = whole.copyOfRange(3, whole.size)
        assertTrue(assembler.accept(9, 0, first, first.size, whole.size.toLong()) is AaVideoAssembler.Result.Partial)
        assertEquals(AaVideoAssembler.Result.Other, assembler.accept(11, 0x8001, byteArrayOf(0x80.toByte(), 1), 2))
        val complete = assembler.accept(10, AapMessage.UNTYPED, last, last.size) as AaVideoAssembler.Result.Complete
        assertTrue(complete.unit.hasIdr)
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

    @Test
    fun staleOutputOnAnIdleScreenDoesNotRestartOnTheFirstNewPicture() {
        val demand = AaDecoderDemand(3_000L)
        demand.input(0L)
        demand.output()
        assertFalse(demand.stalled(10_000L))
        demand.input(10_000L)
        assertFalse(demand.stalled(10_010L))
        // The still screen can follow an input that has no corresponding output, too.
        demand.input(20_000L)
        assertFalse(demand.stalled(20_010L))
        for (now in 20_500L..22_500L step 500L) {
            demand.input(now)
            assertFalse(demand.stalled(now))
        }
        demand.input(23_000L)
        assertTrue(demand.stalled(23_000L))
        demand.output()
        assertFalse(demand.stalled(23_010L))
        demand.input(23_500L)
        assertFalse(demand.stalled(23_510L))
    }

    @Test
    fun separatedPictureBurstsDoNotAccumulateStallTime() {
        val demand = AaDecoderDemand(3_000L)
        for (now in 0L..10_000L step 1_000L) {
            demand.input(now)
            assertFalse(demand.stalled(now))
            assertFalse(demand.stalled(now + 999L))
        }
    }

    @Test
    fun codecWithAnUnusableInputSlotIsNotSelectedAgain() {
        val choices = AaCodecChoices(listOf("hardware", "software"))
        assertEquals(listOf("hardware", "software"), choices.available())
        choices.reject("hardware")
        val tried = mutableListOf<String>()
        val selected = firstConfiguredAaCodec(
            choices.available(), { requireNotNull(it).also(tried::add) }, {}, {}, { _, _ -> },
        )
        assertEquals("software", selected)
        assertEquals(listOf("software"), tried)
        choices.reject("software")
        assertTrue(choices.available().isEmpty())
        val fallback = AaCodecChoices(emptyList())
        assertEquals(listOf<String?>(null), fallback.available())
        fallback.reject(null)
        assertTrue(fallback.available().isEmpty())
    }

    @Test
    fun aapEncryptedFrameLengthAndWrapRequireCompleteTlsRecord() {
        assertFalse(validAapCiphertextLength(0))
        assertFalse(validAapCiphertextLength(-1))
        assertTrue(validAapCiphertextLength(1))
        assertTrue(validAapCiphertextLength(65535))
        assertFalse(validAapCiphertextLength(65536))

        fun complete(status: Status, consumed: Int, produced: Int) = completeAapWrap(
            SSLEngineResult(status, HandshakeStatus.NOT_HANDSHAKING, consumed, produced), 100,
        )
        assertTrue(complete(Status.OK, 100, 140))
        assertFalse(complete(Status.OK, 99, 140))
        assertFalse(complete(Status.OK, 100, 0))
        assertFalse(complete(Status.OK, 100, 65536))
        assertFalse(complete(Status.CLOSED, 100, 140))
        assertFalse(complete(Status.BUFFER_OVERFLOW, 0, 0))
    }
}
