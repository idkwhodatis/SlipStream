package io.github.cfraz89.slipstream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PcmBlockDecoderTest {
    @Test
    fun repeatedBlocksRewindAndReuseTheSameSamples() {
        val decoder = PcmBlockDecoder(3)
        val writer = ByteBuffer.wrap(decoder.bytes).order(ByteOrder.nativeOrder()).asShortBuffer()
        writer.put(shortArrayOf(0, 32767, -32768))
        val first = decoder.decode()
        assertArrayEquals(shortArrayOf(0, 32767, -32768), first)
        writer.rewind()
        writer.put(shortArrayOf(-2, 1000, 22))
        val second = decoder.decode()
        assertSame(first, second)
        assertArrayEquals(shortArrayOf(-2, 1000, 22), second)
    }
}
