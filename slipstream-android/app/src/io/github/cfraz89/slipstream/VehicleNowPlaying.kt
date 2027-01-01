package io.github.cfraz89.slipstream

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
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

/** Metadata callbacks invalidate this cache; elapsed-position ticks use its existing snapshot. */
internal class VehicleMetadataCache<T> {
    private enum class Refresh { DIRTY, RETRY, READY }
    private var refresh = Refresh.DIRTY
    private var snapshot: T? = null
    val retryPending: Boolean get() = refresh == Refresh.RETRY

    fun invalidate() { refresh = Refresh.DIRTY }

    fun read(load: () -> T?): T? {
        if (refresh != Refresh.READY) {
            val firstAttempt = refresh == Refresh.DIRTY
            refresh = Refresh.READY
            snapshot = null
            try {
                snapshot = load()
            } finally {
                // A controller may become active before it has published metadata.
                if (snapshot == null && firstAttempt) refresh = Refresh.RETRY
            }
        }
        return snapshot
    }
}

internal data class VehicleArtworkIdentity(
    val session: Any,
    val packageName: String,
    val mediaId: String,
    val title: String,
    val artist: String,
    val album: String,
)

/** Handler-owned selection; a missing image on the same track does not invalidate its cover. */
internal class VehicleArtworkSelection<K> {
    private enum class Encode { PENDING, RETRY, RETRYING, READY, FAILED }
    private var identity: VehicleArtworkIdentity? = null
    private var source: K? = null
    private var revision = 0L
    private var state = Encode.READY
    var bytes: ByteArray? = null
        private set
    val retryPending: Boolean get() = state == Encode.RETRY

    fun select(track: VehicleArtworkIdentity?, candidate: K?): Long? {
        if (identity != track) {
            identity = track
            source = null
            bytes = null
            revision++
            state = Encode.READY
        }
        if (track == null || candidate == null) return null
        if (source == candidate) {
            if (state != Encode.RETRY) return null
            state = Encode.RETRYING
        } else {
            source = candidate
            state = Encode.PENDING
        }
        return ++revision
    }

    fun complete(request: Long, result: ByteArray?): Boolean {
        if (request != revision || (state != Encode.PENDING && state != Encode.RETRYING)) return false
        state = if (result != null) Encode.READY else if (state == Encode.PENDING) Encode.RETRY else Encode.FAILED
        if (result == null || bytes?.contentEquals(result) == true) return false
        bytes = result
        return true
    }
}

/** Worker-owned memo of one immutable, encoder-sized image and its successful JPEG. */
internal class VehicleArtworkContentCache<T : Any> {
    private var previous: Pair<T, ByteArray>? = null

    fun encode(image: T, sameContent: (T, T) -> Boolean, compress: (T) -> ByteArray?): ByteArray? {
        previous?.let { (old, bytes) -> if (sameContent(old, image)) return bytes }
        return compress(image)?.also { previous = image to it }
    }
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
    private data class ArtworkSource(val bitmap: Bitmap, val generation: Int)
    private data class MetadataSnapshot(val value: MediaMetadata, val image: Bitmap?)
    private data class Sample(val player: MediaController, val track: VehicleTrack, val metadata: MetadataSnapshot)
    private val artwork = VehicleArtworkSelection<ArtworkSource>()
    private val encodedArtwork = VehicleArtworkContentCache<Bitmap>()
    private data class EncodedArtwork(val revision: Long, val bytes: ByteArray?)
    private var pendingArtwork: EncodedArtwork? = null
    private val watched = mutableMapOf<MediaSession.Token, WatchedPlayer>()
    private val changed = MediaSessionManager.OnActiveSessionsChangedListener { schedule() }

    private inner class WatchedPlayer(val player: MediaController) {
        val metadata = VehicleMetadataCache<MetadataSnapshot>()
        var destroyed = false
            private set
        private fun isWatched() = watched[player.sessionToken] === this
        val callback = object : MediaController.Callback() {
            override fun onMetadataChanged(metadata: MediaMetadata?) {
                if (!isWatched()) return
                this@WatchedPlayer.metadata.invalidate()
                schedule()
            }
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                if (isWatched()) schedule()
            }
            override fun onSessionDestroyed() {
                if (!isWatched()) return
                destroyed = true
                schedule()
            }
        }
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
        for (entry in watched.values) runCatching { entry.player.unregisterCallback(entry.callback) }
        watched.clear()
        last = null
        artwork.select(null, null)
        pendingArtwork = null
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
        val selected = try {
            currentTrack()
        } catch (e: RuntimeException) {
            Log.w("slipstream", "Now Playing read failed (${e.javaClass.simpleName})")
            artwork.select(null, null)
            if (e is SecurityException) stop()
            VehicleTrack()
        }
        // A callback may have arrived while an image was being encoded. Apply its result only
        // after reselecting against the refreshed metadata.
        pendingArtwork?.let {
            pendingArtwork = null
            artwork.complete(it.revision, it.bytes)
            if (artwork.retryPending) schedule()
        }
        val track = selected.copy(artwork = artwork.bytes)
        if (track != last) {
            if (last == null || last?.status != track.status || last?.title != track.title ||
                last?.packageName != track.packageName) {
                Log.i("slipstream", "Now Playing snapshot status=${track.status} hasTitle=${track.title.isNotBlank()}")
            }
            last = track
            publish(track)
        }
        if (active && !scheduled) {
            val metadataAwaited = watched.values.any { !it.destroyed && it.metadata.retryPending }
            // A playing controller doesn't announce elapsed position changes.
            if (metadataAwaited) handler.postDelayed(update, 1_000L)
            else if (track.status == 1) handler.postDelayed(update, 5_000L)
        }
    }

    private fun currentTrack(): VehicleTrack {
        val players = sessions.getActiveSessions(listener)
        val tokens = players.map { it.sessionToken }.toSet()
        for (obsolete in watched.keys - tokens) watched.remove(obsolete)?.let {
            runCatching { it.player.unregisterCallback(it.callback) }
        }
        val samples = players.mapNotNull { candidate ->
            val entry = watched.getOrPut(candidate.sessionToken) {
                WatchedPlayer(candidate).also { candidate.registerCallback(it.callback, handler) }
            }
            if (entry.destroyed) return@mapNotNull null
            val metadata = entry.metadata.read {
                entry.player.metadata?.let { MetadataSnapshot(it, embeddedArtwork(it)) }
            } ?: return@mapNotNull null
            trackFor(entry.player, metadata.value)?.let { Sample(entry.player, it, metadata) }
        }
        val selected = selectVehicleTrack(samples.map { it.track })
        val own = samples.firstOrNull { it.track === selected }
        val image = own?.metadata?.image?.takeUnless { it.isRecycled }
            ?: fallbackArtwork(selected, samples)
        val identity = own?.let {
            VehicleArtworkIdentity(it.player.sessionToken, selected.packageName,
                it.metadata.value.getString(MediaMetadata.METADATA_KEY_MEDIA_ID).orEmpty(),
                selected.title, selected.artist, selected.album)
        }
        val source = image?.let { ArtworkSource(it, it.generationId) }
        val revision = artwork.select(identity, source)
        if (revision != null && image != null) encodeArtwork(image, revision)
        return selected
    }

    private fun embeddedArtwork(metadata: MediaMetadata): Bitmap? = listOf(
        MediaMetadata.METADATA_KEY_ART, MediaMetadata.METADATA_KEY_ALBUM_ART,
        MediaMetadata.METADATA_KEY_DISPLAY_ICON,
    ).firstNotNullOfOrNull { key -> runCatching { metadata.getBitmap(key)?.takeUnless { it.isRecycled } }.getOrNull() }

    private fun fallbackArtwork(selected: VehicleTrack, samples: List<Sample>): Bitmap? {
        if (selected.title.isBlank() || selected.artist.isBlank()) return null
        return samples.firstNotNullOfOrNull { (_, track, metadata) ->
            if (track.title == selected.title && track.artist == selected.artist && track.album == selected.album &&
                track.packageName == "com.gululu.aamediamate") metadata.image?.takeUnless { it.isRecycled } else null
        }
    }

    private fun encodeArtwork(image: Bitmap, revision: Long) {
        encoder.execute {
            val bytes = runCatching {
                val factor = minOf(1.0, 256.0 / maxOf(image.width, image.height))
                val resized = Bitmap.createScaledBitmap(image,
                    (image.width * factor).toInt().coerceAtLeast(1),
                    (image.height * factor).toInt().coerceAtLeast(1), true)
                // Keep stable software pixels, including when scaling returns the source bitmap.
                val pixels = if (resized.isMutable || resized.config != Bitmap.Config.ARGB_8888) {
                    resized.copy(Bitmap.Config.ARGB_8888, false)
                } else resized
                if (pixels == null) return@runCatching null
                encodedArtwork.encode(pixels, { old, current ->
                    runCatching { old.sameAs(current) }.getOrDefault(false)
                }) { bitmap ->
                    ByteArrayOutputStream().use { out ->
                        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)) null
                        else out.toByteArray().takeIf { it.size in 1..128 * 1024 }
                    }.also { Log.i("slipstream", "Now Playing artwork available=" + (it != null)) }
                }
            }.getOrNull()
            handler.post {
                if (!active) return@post
                if (scheduled) {
                    pendingArtwork = EncodedArtwork(revision, bytes)
                    return@post
                }
                if (artwork.complete(revision, bytes)) {
                    val snapshot = last
                    if (snapshot != null && snapshot.artwork !== artwork.bytes) {
                        val updated = snapshot.copy(artwork = artwork.bytes)
                        last = updated
                        publish(updated)
                    }
                }
                if (artwork.retryPending) schedule()
            }
        }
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
