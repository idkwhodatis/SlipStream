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

/** Fixed reconciliation deadline, independent of the faster playback and callback updates. */
internal class VehicleNowPlayingPoll {
    private var reconciliationAt = 0L

    fun reconcile(now: Long): Boolean {
        if (now < reconciliationAt) return false
        reconciliationAt = now + 30_000L
        return true
    }

    fun delay(now: Long, playing: Boolean, metadataAwaited: Boolean): Long {
        val deadline = (reconciliationAt - now).coerceAtLeast(0L)
        return when {
            metadataAwaited -> minOf(deadline, 1_000L)
            playing -> minOf(deadline, 5_000L)
            else -> deadline
        }
    }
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

    fun isPending(request: Long): Boolean =
        request == revision && (state == Encode.PENDING || state == Encode.RETRYING)

    /** URI metadata was withdrawn before the provider read completed. Keep only already-published art. */
    fun abandon(request: Long) {
        if (!isPending(request)) return
        source = null
        revision++
        state = Encode.READY
    }

    fun complete(request: Long, result: ByteArray?): Boolean {
        if (!isPending(request)) return false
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
    private val poll = VehicleNowPlayingPoll()
    private var listenerRegistered = false
    private var listenerFailure: String? = null
    private var readFailure: String? = null
    private var sessionListRetry = false
    private var last: VehicleTrack? = null
    private val encoder = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
        LinkedBlockingDeque<Runnable>(1), ThreadPoolExecutor.DiscardOldestPolicy())
    private val uriRevalidation = VehicleArtworkUriRevalidation()
    private val uriLoader = VehicleArtworkUriLoader(context.applicationContext.contentResolver, handler)
    private var uriRevision: Long? = null
    private data class MetadataSnapshot(val value: MediaMetadata, val image: Bitmap?)
    private data class Sample(val player: MediaController, val track: VehicleTrack, val metadata: MetadataSnapshot)
    private val artwork = VehicleArtworkSelection<VehicleArtworkSource>()
    private val encodedArtwork = VehicleArtworkContentCache<Bitmap>()
    private data class EncodedArtwork(val revision: Long, val bytes: ByteArray?)
    private var pendingArtwork: EncodedArtwork? = null
    private val watched = mutableMapOf<MediaSession.Token, WatchedPlayer>()
    private val changed = MediaSessionManager.OnActiveSessionsChangedListener { schedule() }

    private inner class WatchedPlayer(val player: MediaController) {
        val metadata = VehicleMetadataCache<MetadataSnapshot>()
        private var callbackRegistered = false
        private var callbackFailure: String? = null
        private var sampleFailure: String? = null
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

        fun register() {
            if (callbackRegistered || destroyed) return
            try {
                player.registerCallback(callback, handler)
                callbackRegistered = true
                callbackFailure = null
            } catch (e: RuntimeException) {
                val failure = e.javaClass.simpleName
                if (callbackFailure != failure) Log.w("slipstream", "Now Playing callback unavailable ($failure)")
                callbackFailure = failure
            }
        }

        fun unregister() {
            runCatching { player.unregisterCallback(callback) }
        }

        fun sample(reconcile: Boolean): Sample? {
            if (destroyed) return null
            if (reconcile) metadata.invalidate()
            return try {
                val data = metadata.read {
                    player.metadata?.let { MetadataSnapshot(it, embeddedArtwork(it)) }
                }
                val track = data?.let { trackFor(player, it.value) }
                sampleFailure = null
                if (data != null && track != null) Sample(player, track, data) else null
            } catch (e: RuntimeException) {
                val failure = e.javaClass.simpleName
                if (sampleFailure != failure) Log.w("slipstream", "Now Playing controller read failed ($failure)")
                sampleFailure = failure
                null
            }
        }
    }
    private val update = Runnable { read() }
    private var scheduled = false

    fun start() {
        if (active) return
        active = true
        schedule()
    }

    private fun registerListener() {
        if (listenerRegistered) return
        try {
            sessions.addOnActiveSessionsChangedListener(changed, listener, handler)
            listenerRegistered = true
            listenerFailure = null
            Log.i("slipstream", "AutoKit Now Playing listener connected")
        } catch (e: RuntimeException) {
            val failure = e.javaClass.simpleName
            if (listenerFailure != failure) Log.w("slipstream", "Now Playing unavailable. Check notification access ($failure)")
            listenerFailure = failure
        }
    }

    fun stop() {
        if (!active) return
        active = false
        handler.removeCallbacks(update)
        scheduled = false
        runCatching { sessions.removeOnActiveSessionsChangedListener(changed) }
        listenerRegistered = false
        for (entry in watched.values) entry.unregister()
        watched.clear()
        last = null
        artwork.select(null, null)
        cancelUriArtwork()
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
        val reconcile = poll.reconcile(SystemClock.elapsedRealtime())
        if (reconcile || sessionListRetry) registerListener()
        val selected = try {
            currentTrack(reconcile || readFailure != null).also {
                readFailure = null
                sessionListRetry = false
            }
        } catch (e: RuntimeException) {
            val failure = e.javaClass.simpleName
            if (readFailure != failure) Log.w("slipstream", "Now Playing read failed ($failure)")
            sessionListRetry = readFailure == null
            readFailure = failure
            // Notification access can be revoked and restored while projection remains active.
            runCatching { sessions.removeOnActiveSessionsChangedListener(changed) }
            listenerRegistered = false
            for (entry in watched.values) entry.unregister()
            watched.clear()
            artwork.select(null, null)
            cancelUriArtwork()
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
            val metadataAwaited = sessionListRetry || watched.values.any { !it.destroyed && it.metadata.retryPending }
            // A playing controller doesn't announce elapsed position changes. Even idle sessions
            // can miss media callbacks, so keep the reconciliation deadline while projected.
            handler.postDelayed(update, poll.delay(SystemClock.elapsedRealtime(), track.status == 1, metadataAwaited))
        }
    }

    private fun currentTrack(reconcile: Boolean): VehicleTrack {
        val players = sessions.getActiveSessions(listener)
        val tokens = players.map { it.sessionToken }.toSet()
        for (obsolete in watched.keys - tokens) watched.remove(obsolete)?.unregister()
        val samples = players.mapNotNull { candidate ->
            val entry = watched[candidate.sessionToken]?.also {
                if (reconcile) it.register()
            } ?: WatchedPlayer(candidate).also {
                watched[candidate.sessionToken] = it
                it.register()
            }
            entry.sample(reconcile)
        }
        val selected = selectVehicleTrack(samples.map { it.track })
        val own = samples.firstOrNull { it.track === selected }
        val image = own?.metadata?.image?.takeUnless { it.isRecycled }
            ?: fallbackArtwork(selected, samples)
        val identity = own?.let {
            VehicleArtworkIdentity(it.player.sessionToken, selected.packageName,
                it.metadata.value.getString(MediaMetadata.METADATA_KEY_MEDIA_ID).orEmpty().ifBlank {
                    it.metadata.value.getString(MediaMetadata.METADATA_KEY_MEDIA_URI).orEmpty()
                },
                selected.title, selected.artist, selected.album)
        }
        val source = uriRevalidation.select(identity, vehicleArtworkSource(image, own?.metadata?.value),
            reconcile, SystemClock.elapsedRealtime())
        val revision = artwork.select(identity, source)
        if (revision != null) {
            cancelUriArtwork()
            when (source) {
                is VehicleArtworkSource.Embedded -> encodeArtwork(source.bitmap, revision)
                is VehicleArtworkSource.Provider -> {
                    uriRevision = revision
                    uriLoader.load(source.uris) { onArtworkResult(revision, it) }
                }
                null -> Unit
            }
        } else if (source == null) {
            // A provider result must not publish after its URI was withdrawn.
            uriRevision?.let(artwork::abandon)
            cancelUriArtwork()
        }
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

    private fun cancelUriArtwork() {
        uriRevision = null
        uriLoader.cancel()
    }

    private fun encodeArtwork(image: Bitmap, revision: Long) {
        encoder.execute {
            val bytes = runCatching {
                val resized = scaleVehicleArtwork(image)
                // Keep stable software pixels, including when scaling returns the source bitmap.
                val pixels = if (resized.isMutable || resized.config != Bitmap.Config.ARGB_8888) {
                    resized.copy(Bitmap.Config.ARGB_8888, false)
                } else resized
                if (pixels == null) return@runCatching null
                encodedArtwork.encode(pixels, { old, current ->
                    runCatching { old.sameAs(current) }.getOrDefault(false)
                }) { bitmap ->
                    compressVehicleArtwork(bitmap).also {
                        Log.i("slipstream", "Now Playing artwork available=" + (it != null))
                    }
                }
            }.getOrNull()
            handler.post { onArtworkResult(revision, bytes) }
        }
    }

    private fun onArtworkResult(revision: Long, bytes: ByteArray?) {
        // URI and embedded work run on different executors. An obsolete completion must not
        // replace a newer result waiting for the coalesced metadata update.
        if (!active || !artwork.isPending(revision)) return
        if (scheduled) {
            pendingArtwork = EncodedArtwork(revision, bytes)
            return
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
