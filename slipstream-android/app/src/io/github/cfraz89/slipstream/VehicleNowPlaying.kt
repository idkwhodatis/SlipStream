package io.github.cfraz89.slipstream

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal data class VehicleTrack(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val app: String = "",
    val packageName: String = "",
    val durationMs: Long = 0,
    val elapsedMs: Long = 0,
    val status: Int = 0,
    val artwork: ByteArray? = null,
) {
    fun publish(handle: Long) {
        Native.nowPlaying(handle, title, artist, album, app, packageName, durationMs, elapsedMs, status, artwork ?: ByteArray(0))
    }
}

internal fun vehiclePosition(
    position: Long, updated: Long, now: Long, speed: Float, playing: Boolean, duration: Long,
): Long {
    if (position < 0L) return 0L
    val delta = if (playing && updated in 1..now && speed.isFinite()) (now - updated) * speed.toDouble() else 0.0
    val end = if (duration > 0) duration else Long.MAX_VALUE
    return (position + delta).toLong().coerceIn(0, end)
}

internal fun vehicleStatus(state: Int?): Int = when (state) {
    PlaybackState.STATE_PLAYING, PlaybackState.STATE_FAST_FORWARDING, PlaybackState.STATE_REWINDING -> 1
    PlaybackState.STATE_PAUSED, PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> 2
    else -> 0
}

internal fun selectVehicleTrack(tracks: List<VehicleTrack>): VehicleTrack {
    val playing = tracks.filter { it.status == 1 && it.title.isNotBlank() }
    val first = playing.firstOrNull()
        ?: return tracks.firstOrNull { it.status == 2 && it.title.isNotBlank() } ?: VehicleTrack()
    // MediaMate can mirror the same source as a second playing session.
    if (first.packageName == "com.gululu.aamediamate") {
        return playing.firstOrNull { it.packageName != first.packageName && it.title == first.title } ?: first
    }
    return first
}

/** Reuse the launcher's media-session access. Only active during an AutoKit projection. */
internal class VehicleNowPlaying(
    private val context: Context,
    private val handler: Handler,
    private val publish: (VehicleTrack) -> Unit,
) {
    private val sessions = context.getSystemService(MediaSessionManager::class.java)
    private val listener = ComponentName(context, "io.github.cfraz89.slipstream.launcher.MediaListener")
    private var active = false
    private var last: VehicleTrack? = null
    private val encoder = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
        LinkedBlockingDeque<Runnable>(1), ThreadPoolExecutor.DiscardOldestPolicy())
    private var artworkKey: Pair<List<String>, Int>? = null
    private var artIdentity: List<String>? = null
    private var art: ByteArray? = null
    private var artRevision = 0L
    private val watched = mutableMapOf<android.media.session.MediaSession.Token, MediaController>()
    private val changed = MediaSessionManager.OnActiveSessionsChangedListener { schedule() }
    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = schedule()
        override fun onPlaybackStateChanged(state: PlaybackState?) = schedule()
        override fun onSessionDestroyed() = schedule()
    }
    private val update = Runnable { read() }
    private var scheduled = false

    fun start() {
        if (active) return
        try {
            sessions.addOnActiveSessionsChangedListener(changed, listener, handler)
            active = true
            Log.i("slipstream", "AutoKit Now Playing listener connected")
            schedule()
        } catch (e: RuntimeException) {
            Log.w("slipstream", "Now Playing unavailable. Check notification access (${e.javaClass.simpleName})")
            publish(VehicleTrack())
        }
    }

    fun stop() {
        if (!active) return
        active = false
        handler.removeCallbacks(update)
        scheduled = false
        runCatching { sessions.removeOnActiveSessionsChangedListener(changed) }
        for (player in watched.values) runCatching { player.unregisterCallback(callback) }
        watched.clear()
        last = null
        artworkKey = null
        artIdentity = null
        art = null
        artRevision++
        encoder.shutdownNow()
    }

    private fun schedule() {
        if (!active || scheduled) return
        // Coalesce a track change and the playback callback that normally follows.
        handler.removeCallbacks(update)
        scheduled = handler.postDelayed(update, 180L)
    }

    private fun read() {
        scheduled = false
        if (!active) return
        val track = try {
            currentTrack()
        } catch (e: RuntimeException) {
            Log.w("slipstream", "Now Playing read failed (${e.javaClass.simpleName})")
            if (e is SecurityException) stop()
            VehicleTrack()
        }
        if (track != last) {
            if (last == null || last?.status != track.status || last?.title != track.title ||
                last?.packageName != track.packageName) {
                Log.i("slipstream", "Now Playing snapshot status=${track.status} hasTitle=${track.title.isNotBlank()}")
            }
            last = track
            publish(track)
        }
        // A playing controller doesn't announce elapsed position changes.
        if (active && track.status == 1) handler.postDelayed(update, 5_000L)
    }

    private fun currentTrack(): VehicleTrack {
        val players = sessions.getActiveSessions(listener)
        val tokens = players.map { it.sessionToken }.toSet()
        for (obsolete in watched.keys - tokens) watched.remove(obsolete)?.unregisterCallback(callback)
        val samples = players.mapNotNull { candidate ->
            val player = watched.getOrPut(candidate.sessionToken) {
                candidate.registerCallback(callback, handler)
                candidate
            }
            val metadata = player.metadata ?: return@mapNotNull null
            trackFor(player, metadata)?.let { it to metadata }
        }
        val selected = selectVehicleTrack(samples.map { it.first })
        val own = samples.firstOrNull { it.first === selected }?.second
        fun bitmap(metadata: MediaMetadata?): Bitmap? = listOf(
            MediaMetadata.METADATA_KEY_ART, MediaMetadata.METADATA_KEY_ALBUM_ART,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON,
        ).firstNotNullOfOrNull { key -> runCatching { metadata?.getBitmap(key)?.takeUnless { it.isRecycled } }.getOrNull() }
        val image = bitmap(own) ?: if (selected.title.isNotBlank() && selected.artist.isNotBlank()) {
            samples.firstNotNullOfOrNull { (track, metadata) ->
                bitmap(metadata).takeIf { track.title == selected.title && track.artist == selected.artist &&
                    track.album == selected.album && track.packageName == "com.gululu.aamediamate" }
            }
        } else null
        val identity = listOf(selected.packageName, selected.title, selected.artist, selected.album)
        val key = image?.let { identity to it.generationId }
        if (identity != artIdentity || key != artworkKey) {
            // Keep the current track's cover while its bitmap is re-encoded, but
            // never show an earlier track's cover on a different track.
            if (identity != artIdentity) art = null
            artIdentity = identity
            artworkKey = key
            val revision = ++artRevision
            if (image == null) Log.i("slipstream", "Now Playing has no embedded artwork")
            if (image != null) encoder.execute {
                val bytes = runCatching {
                    val factor = minOf(1.0, 256.0 / maxOf(image.width, image.height))
                    val resized = Bitmap.createScaledBitmap(image,
                        (image.width * factor).toInt().coerceAtLeast(1),
                        (image.height * factor).toInt().coerceAtLeast(1), true)
                    ByteArrayOutputStream().use { out ->
                        if (!resized.compress(Bitmap.CompressFormat.JPEG, 82, out)) null
                        else out.toByteArray().takeIf { it.size in 1..128 * 1024 }
                    }
                }.getOrNull()
                handler.post {
                    if (active && revision == artRevision) {
                        val previous = art
                        if (bytes != null && (previous == null || !bytes.contentEquals(previous))) art = bytes
                        Log.i("slipstream", "Now Playing artwork available=" + (bytes != null))
                        // Publish new bytes for the already-selected track directly.
                        // Re-reading Binder metadata here can create a fresh bitmap
                        // generation and re-trigger compression indefinitely.
                        val snapshot = last
                        if (snapshot != null && snapshot.artwork !== art) {
                            val updated = snapshot.copy(artwork = art)
                            last = updated
                            publish(updated)
                        }
                    }
                }
            }
        }
        return selected.copy(artwork = art)
    }

    private fun trackFor(player: MediaController, metadata: MediaMetadata): VehicleTrack? {
        val state = player.playbackState ?: return null
        val status = vehicleStatus(state.state)
        if (status == 0) return null
        fun value(key: String) = metadata.getText(key)?.toString()?.trim().orEmpty().take(256)
        val title = value(MediaMetadata.METADATA_KEY_TITLE).ifBlank { value(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) }
        if (title.isBlank()) return null
        val artist = value(MediaMetadata.METADATA_KEY_ARTIST)
            .ifBlank { value(MediaMetadata.METADATA_KEY_ALBUM_ARTIST) }
            .ifBlank { value(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE) }
        val duration = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION).coerceAtLeast(0L)
        val pkg = player.packageName
        val app = last?.takeIf { it.packageName == pkg }?.app ?: runCatching {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
        return VehicleTrack(
            title, artist, value(MediaMetadata.METADATA_KEY_ALBUM), app, pkg, duration,
            vehiclePosition(state.position, state.lastPositionUpdateTime, SystemClock.elapsedRealtime(),
                state.playbackSpeed, status == 1, duration),
            status,
        )
    }
}
