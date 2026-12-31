package io.github.cfraz89.slipstream

import android.media.session.PlaybackState
import org.junit.Assert.assertEquals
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
}
