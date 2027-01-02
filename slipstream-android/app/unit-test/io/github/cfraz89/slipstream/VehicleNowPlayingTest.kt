package io.github.cfraz89.slipstream

import android.media.session.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleNowPlayingTest {
    @Test
    fun elapsedTimeFollowsSpeedAndStopsAtTheEnd() {
        assertEquals(4_000L, vehiclePosition(1_000, 500, 2_500, 1.5f, true, 0))
        assertEquals(2_100L, vehiclePosition(1_000, 500, 2_500, 1f, true, 2_100))
        assertEquals(1_000L, vehiclePosition(1_000, 500, 2_500, 1f, false, 0))
        assertEquals(0L, vehiclePosition(-1, 500, 2_500, 1f, true, 0))
        assertEquals(1_000L, vehiclePosition(1_000, 0, 2_500, 1f, true, 0))
        assertEquals(1_000L, vehiclePosition(1_000, 2_500, 500, 1f, true, 0))
    }

    @Test
    fun bridgeCannotHideTheOriginalPlayerOrASecondTitledSession() {
        val original = VehicleTrack(title = "Example", status = 1, packageName = "test.music")
        val mirror = original.copy(packageName = "com.gululu.aamediamate")
        val paused = original.copy(status = 2)
        assertEquals(original, selectVehicleTrack(listOf(paused, mirror, original)))
        assertEquals(original, selectVehicleTrack(listOf(mirror.copy(title = ""), original)))
        assertEquals(mirror, selectVehicleTrack(listOf(paused, mirror)))
        assertEquals(paused, selectVehicleTrack(listOf(paused)))
        assertEquals(VehicleTrack(), selectVehicleTrack(emptyList()))
    }

    @Test
    fun mapsSessionStatesToVehiclePlayback() {
        assertEquals(1, vehicleStatus(PlaybackState.STATE_PLAYING))
        assertEquals(2, vehicleStatus(PlaybackState.STATE_PAUSED))
        assertEquals(2, vehicleStatus(PlaybackState.STATE_BUFFERING))
        assertEquals(0, vehicleStatus(PlaybackState.STATE_STOPPED))
        assertEquals(0, vehicleStatus(null))
    }

    @Test
    fun positionTicksDoNotRereadMetadataUntilInvalidated() {
        val cache = VehicleMetadataCache<String>()
        var reads = 0
        var next: String? = "first"
        fun read() = cache.read { reads++; next }
        assertEquals("first", read())
        repeat(100) { assertEquals("first", read()) }
        assertEquals(1, reads)
        next = "second"
        repeat(2) { cache.invalidate() }
        assertEquals("second", read())
        assertEquals(2, reads)
        next = null
        cache.invalidate()
        assertNull(read())
        assertTrue(cache.retryPending)
        assertNull(read())
        assertFalse(cache.retryPending)
        repeat(100) { assertNull(read()) }
        assertEquals(4, reads)
        cache.invalidate()
        assertNull(read())
        next = "arrived late"
        assertEquals("arrived late", read())
        assertEquals(6, reads)
        assertFalse(cache.retryPending)
    }

    @Test
    fun callbacksAndPositionTicksCannotPostponeIdleReconciliation() {
        val poll = VehicleNowPlayingPoll()
        assertTrue(poll.reconcile(1_000L))
        assertEquals(30_000L, poll.delay(1_000L, playing = false, metadataAwaited = false))
        assertEquals(5_000L, poll.delay(1_000L, playing = true, metadataAwaited = false))
        assertEquals(1_000L, poll.delay(1_000L, playing = true, metadataAwaited = true))
        for (now in 1_100L..30_900L step 100L) assertFalse(poll.reconcile(now))
        assertEquals(100L, poll.delay(30_900L, playing = false, metadataAwaited = false))
        assertEquals(100L, poll.delay(30_900L, playing = true, metadataAwaited = true))
        assertTrue(poll.reconcile(31_000L))
        assertEquals(30_000L, poll.delay(31_000L, playing = false, metadataAwaited = false))
    }

    @Test
    fun reconciliationRecoversMissedMetadataCallbacksAndReadyNull() {
        val poll = VehicleNowPlayingPoll()
        val cache = VehicleMetadataCache<String>()
        var reads = 0
        var actual: String? = null
        fun update(now: Long): String? {
            if (poll.reconcile(now)) cache.invalidate()
            return cache.read { reads++; actual }
        }
        assertNull(update(0L))
        assertNull(update(1_000L))
        assertFalse(cache.retryPending)
        actual = "track appeared without callback"
        assertNull(update(29_999L))
        assertEquals(2, reads)
        assertEquals("track appeared without callback", update(30_000L))
        actual = "next track without callback"
        repeat(5) { assertEquals("track appeared without callback", update(35_000L + it * 5_000L)) }
        assertEquals(3, reads)
        assertEquals("next track without callback", update(60_000L))
        assertEquals(4, reads)
        cache.invalidate()
        actual = "callback track"
        assertEquals("callback track", update(60_100L))
        assertEquals(5, reads)
        assertEquals(29_900L, poll.delay(60_100L, playing = false, metadataAwaited = false))
    }

    @Test
    fun reconciliationRetriesUnavailableMetadataWithoutFastRetryLoop() {
        val poll = VehicleNowPlayingPoll()
        val cache = VehicleMetadataCache<String>()
        var available = false
        var reads = 0
        fun update(now: Long): Result<String?> = runCatching {
            if (poll.reconcile(now)) cache.invalidate()
            cache.read { reads++; check(available); "recovered" }
        }
        assertTrue(update(0L).isFailure)
        assertTrue(cache.retryPending)
        assertTrue(update(1_000L).isFailure)
        assertFalse(cache.retryPending)
        assertNull(update(5_000L).getOrThrow())
        assertEquals(2, reads)
        available = true
        assertEquals("recovered", update(30_000L).getOrThrow())
        assertEquals(3, reads)
    }

    private val song = VehicleArtworkIdentity("session", "player", "id", "title", "artist", "album")

    @Test
    fun sameTrackKeepsArtworkThroughMissingMetadataAndOnlyPublishesNewBytes() {
        val selection = VehicleArtworkSelection<String>()
        val first = requireNotNull(selection.select(song, "image1"))
        val cover = byteArrayOf(1, 2, 3)
        assertNull(selection.select(song, "image1"))
        assertNull(selection.select(song, null))
        assertTrue(selection.complete(first, cover))
        assertSame(cover, selection.bytes)
        assertNull(selection.select(song, null))
        assertNull(selection.select(song, "image1"))
        val refresh = requireNotNull(selection.select(song, "new parcel of same cover"))
        assertFalse(selection.complete(refresh, cover.copyOf()))
        assertSame(cover, selection.bytes)
        val replacement = requireNotNull(selection.select(song, "new cover"))
        assertFalse(selection.complete(refresh, byteArrayOf(4)))
        val newCover = byteArrayOf(5)
        assertTrue(selection.complete(replacement, newCover))
        assertSame(newCover, selection.bytes)
    }

    @Test
    fun trackAndSessionChangesClearOldArtAndRejectLateResults() {
        val selection = VehicleArtworkSelection<String>()
        val first = requireNotNull(selection.select(song, "image1"))
        assertTrue(selection.complete(first, byteArrayOf(1)))
        val pending = requireNotNull(selection.select(song, "image2"))
        val next = song.copy(mediaId = "different media with same title")
        assertNull(selection.select(next, null))
        assertNull(selection.bytes)
        assertFalse(selection.complete(pending, byteArrayOf(2)))
        val nextArt = requireNotNull(selection.select(next, "image2"))
        assertTrue(selection.complete(nextArt, byteArrayOf(3)))
        val anotherSession = requireNotNull(selection.select(next.copy(session = "new session"), "image2"))
        assertNull(selection.bytes)
        assertFalse(selection.complete(nextArt, byteArrayOf(4)))
        assertNull(selection.select(null, null))
        assertFalse(selection.complete(anotherSession, byteArrayOf(3)))
    }

    @Test
    fun withdrawnUriAndOutOfOrderEmbeddedCompletionCannotReplaceCurrentArt() {
        val selection = VehicleArtworkSelection<String>()
        val uri = requireNotNull(selection.select(song, "content://art/cover"))
        assertTrue(selection.isPending(uri))
        assertNull(selection.select(song, null))
        selection.abandon(uri)
        assertFalse(selection.isPending(uri))
        assertFalse(selection.complete(uri, byteArrayOf(1)))
        assertNull(selection.bytes)
        val replacement = requireNotNull(selection.select(song, "content://art/cover"))
        val embedded = requireNotNull(selection.select(song, "new embedded"))
        assertFalse(selection.isPending(replacement))
        assertTrue(selection.isPending(embedded))
        assertFalse(selection.complete(replacement, byteArrayOf(2)))
        val cover = byteArrayOf(3)
        assertTrue(selection.complete(embedded, cover))
        val fallback = requireNotNull(selection.select(song, "content://art/cover"))
        selection.abandon(fallback)
        assertSame(cover, selection.bytes)
        assertFalse(selection.complete(fallback, byteArrayOf(4)))
        assertNull(selection.select(song.copy(mediaId = "new"), null))
        assertNull(selection.bytes)
    }

    @Test
    fun identicalPixelsFromDifferentBitmapsReuseJpegWithoutSuppressingNewCovers() {
        val cache = VehicleArtworkContentCache<ByteArray>()
        var encodes = 0
        fun encode(pixels: ByteArray, fail: Boolean = false) = cache.encode(pixels, { a, b -> a.contentEquals(b) }) {
            encodes++
            if (fail) null else byteArrayOf(encodes.toByte())
        }
        val first = encode(byteArrayOf(1, 2))
        repeat(100) { assertSame(first, encode(byteArrayOf(1, 2))) }
        assertEquals(1, encodes)
        assertNull(encode(byteArrayOf(2, 3), fail = true))
        assertSame(first, encode(byteArrayOf(1, 2)))
        val second = requireNotNull(encode(byteArrayOf(2, 3)))
        assertEquals(3, encodes)
        assertSame(second, encode(byteArrayOf(2, 3)))
        assertEquals(3, encodes)
    }

    @Test
    fun transientEncodeFailureAllowsOneRetryWithoutRepeatedPositionTickEncodes() {
        val selection = VehicleArtworkSelection<String>()
        val first = requireNotNull(selection.select(song, "image"))
        assertFalse(selection.complete(first, null))
        assertTrue(selection.retryPending)
        val retry = requireNotNull(selection.select(song, "image"))
        assertFalse(selection.retryPending)
        assertNull(selection.select(song, "image"))
        assertFalse(selection.complete(first, byteArrayOf(1)))
        assertFalse(selection.complete(retry, null))
        assertFalse(selection.retryPending)
        repeat(100) { assertNull(selection.select(song, "image")) }
        val fresh = requireNotNull(selection.select(song, "new bitmap revision"))
        assertFalse(selection.complete(fresh, null))
        val freshRetry = requireNotNull(selection.select(song, "new bitmap revision"))
        assertTrue(selection.complete(freshRetry, byteArrayOf(2)))
        assertNull(selection.select(song, "new bitmap revision"))
    }
}
