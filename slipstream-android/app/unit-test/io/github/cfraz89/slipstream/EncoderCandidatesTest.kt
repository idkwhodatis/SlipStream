package io.github.cfraz89.slipstream

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class EncoderCandidatesTest {
    private data class Codec(val name: String?)
    private class Factory : EncoderCandidates<Codec, MutableList<String>> {
        val created = mutableListOf<String?>()
        val attempts = mutableListOf<Pair<String?, List<String>>>()
        val released = mutableListOf<Codec>()
        var owned: Codec? = null
        var createFailure: String? = null
        var prepareFailure: String? = null
        var configureFailure: (Codec, List<String>) -> Boolean = { _, _ -> false }
        var releaseFailure = false

        override fun format() = mutableListOf("latency", "priority")
        override fun create(name: String?): Codec {
            created += name
            if (name == createFailure) throw IOException("native factory refused")
            return Codec(name)
        }
        override fun own(codec: Codec?) { owned = codec }
        override fun prepare(codec: Codec, format: MutableList<String>) {
            assertSame(codec, owned)
            if (codec.name == prepareFailure) error("profile unavailable")
        }
        override fun configure(codec: Codec, format: MutableList<String>) {
            assertSame(codec, owned)
            attempts += codec.name to format.toList()
            if (configureFailure(codec, format)) error("configure refused")
        }
        override fun release(codec: Codec) {
            assertSame(codec, owned)
            if (releaseFailure) error("release failed")
            released += codec
        }
        override fun refused(
            name: String?, codec: Codec?, format: MutableList<String>, failure: Exception, first: Boolean,
        ) {}
        override fun drop(format: MutableList<String>, key: String) { format.remove(key) }
        override fun retry(name: String?, key: String) {}
    }

    @Test
    fun creationAndProfileErrorsAdvanceToNextCandidate() {
        val f = Factory().apply {
            createFailure = "vanished"
            prepareFailure = "bad profile"
        }
        val selected = f.select(listOf("vanished", "bad profile", "software"), listOf("latency", "priority"))
        assertEquals(listOf("vanished", "bad profile", "software"), f.created)
        assertEquals(listOf(Codec("bad profile")), f.released)
        assertEquals(listOf("software" to listOf("latency", "priority")), f.attempts)
        assertSame(selected, f.owned)
    }

    @Test
    fun configureRetriesDropOnlyOptionalKeysAndResetFormatForNextCodec() {
        val f = Factory().apply { configureFailure = { codec, _ -> codec.name == "hardware" } }
        val selected = f.select(listOf("hardware", "software"), listOf("latency", "priority"))
        assertEquals(
            listOf(
                "hardware" to listOf("latency", "priority"),
                "hardware" to listOf("priority"),
                "hardware" to emptyList(),
                "software" to listOf("latency", "priority"),
            ),
            f.attempts,
        )
        assertEquals(List(3) { Codec("hardware") }, f.released)
        assertSame(selected, f.owned)
    }

    @Test
    fun uncertainReleaseRetainsCodecForStreamRetirementAndStopsSearch() {
        val f = Factory().apply {
            prepareFailure = "hardware"
            releaseFailure = true
        }
        val failure = assertThrows(IllegalStateException::class.java) {
            f.select(listOf("hardware", "software"), listOf("latency"))
        }
        assertEquals("release failed", failure.message)
        assertEquals(listOf("hardware"), f.created)
        assertEquals(Codec("hardware"), f.owned)
        assertEquals(emptyList<Codec>(), f.released)
    }

    @Test
    fun allCreationFailuresPropagateRuntimeErrorCompatibleWithStreamStartup() {
        val f = Factory().apply { createFailure = "hardware" }
        val failure = assertThrows(IllegalStateException::class.java) {
            f.select(listOf("hardware"), emptyList())
        }
        assertEquals(IOException::class.java, failure.cause?.javaClass)
        assertNull(f.owned)
    }
}
