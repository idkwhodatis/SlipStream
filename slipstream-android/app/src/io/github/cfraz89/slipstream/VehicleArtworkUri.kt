package io.github.cfraz89.slipstream

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.OperationCanceledException
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.ByteArrayOutputStream
import java.io.FileDescriptor
import java.io.InputStream
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val URI_LIMIT = 4096
internal const val ARTWORK_ENCODED_LIMIT = 4 * 1024 * 1024
private const val IMAGE_SIDE_LIMIT = 16_384
private const val IMAGE_PIXEL_LIMIT = 64L * 1024 * 1024
private const val DECODE_SIDE = 512
internal const val VEHICLE_ARTWORK_SIDE = 256
private const val URI_TIMEOUT_MS = 3_000L
private const val URI_REVALIDATE_MS = 120_000L
private const val URI_POLL_MS = 100

internal sealed interface VehicleArtworkSource {
    data class Embedded(val bitmap: Bitmap, val generation: Int) : VehicleArtworkSource
    data class Provider(val uris: List<Uri>, val generation: Long = 0) : VehicleArtworkSource
}

internal fun vehicleArtworkSource(image: Bitmap?, metadata: MediaMetadata?): VehicleArtworkSource? =
    image?.takeUnless { it.isRecycled }?.let { VehicleArtworkSource.Embedded(it, it.generationId) }
        ?: metadata?.let(::vehicleArtworkUris)?.takeIf { it.isNotEmpty() }?.let { VehicleArtworkSource.Provider(it) }

/** A stable provider URI may change content or gain a grant. Recheck only on the slow reconciliation clock. */
internal class VehicleArtworkUriRevalidation {
    private var identity: VehicleArtworkIdentity? = null
    private var uris: List<Uri>? = null
    private var generation = 0L
    private var nextRevalidation = 0L

    fun select(track: VehicleArtworkIdentity?, candidate: VehicleArtworkSource?, reconcile: Boolean, now: Long): VehicleArtworkSource? {
        if (identity != track) {
            identity = track
            uris = null
        }
        if (candidate !is VehicleArtworkSource.Provider || track == null) {
            // A URI withdrawn and later advertised can acquire a fresh media-session grant
            // or point at new content. Treat reappearance as a new advertisement, even
            // for the same track and before the periodic revalidation deadline.
            uris = null
            return candidate
        }
        if (uris != candidate.uris || (reconcile && now >= nextRevalidation)) {
            uris = candidate.uris
            generation++
            nextRevalidation = now + URI_REVALIDATE_MS
        }
        return candidate.copy(generation = generation)
    }
}

/** Only provider artwork explicitly advertised by the selected media session, with its existing grants. */
internal fun vehicleArtworkUris(metadata: MediaMetadata): List<Uri> = listOf(
    MediaMetadata.METADATA_KEY_ART_URI, MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
    MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI,
).mapNotNull { key ->
    runCatching { metadata.getString(key) }.getOrNull()?.let(::vehicleArtworkUri)
}.distinct()

internal fun vehicleArtworkUri(value: String): Uri? {
    if (value.isEmpty() || value.length > URI_LIMIT) return null
    val uri = Uri.parse(value)
    return uri.takeIf {
        it.scheme == ContentResolver.SCHEME_CONTENT && it.isHierarchical &&
            !it.authority.isNullOrBlank() && it.userInfo == null
    }
}

/** Bound even a provider with an unknown or dishonest declared length. */
internal fun readArtworkBytes(input: InputStream, signal: CancellationSignal, limit: Int,
    declaredLength: Long = -1L, poll: (() -> Int)? = null,
    cancelled: () -> Boolean = { false }): ByteArray? {
    if (limit !in 1..ARTWORK_ENCODED_LIMIT || declaredLength == 0L || declaredLength > limit) return null
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (declaredLength < 0L || output.size() < declaredLength) {
        checkArtworkCancellation(signal, cancelled)
        if (poll != null && !awaitArtworkReadable(signal, cancelled, poll)) return null
        val remaining = if (declaredLength < 0L) limit - output.size() + 1
            else declaredLength.toInt() - output.size()
        val count = input.read(buffer, 0, minOf(buffer.size, remaining))
        if (count < 0) {
            if (declaredLength >= 0L) return null
            break
        }
        if (count == 0 || count > limit - output.size()) return null
        output.write(buffer, 0, count)
    }
    checkArtworkCancellation(signal, cancelled)
    return output.toByteArray().takeIf { it.isNotEmpty() }
}

/** Provider cancellation only covers opening the FD. Pipes may remain open without producing
 * any data; poll the transferred, single-consumer read FD instead of blocking inside read().
 * Do not change O_NONBLOCK on this FD: its file status flags may be shared with the provider. */
internal fun awaitArtworkReadable(signal: CancellationSignal, cancelled: () -> Boolean, poll: () -> Int): Boolean {
    while (true) {
        checkArtworkCancellation(signal, cancelled)
        val events = try { poll() } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EINTR) continue
            return false
        }
        checkArtworkCancellation(signal, cancelled)
        if (events and (OsConstants.POLLERR or OsConstants.POLLNVAL) != 0) return false
        if (events and (OsConstants.POLLIN or OsConstants.POLLHUP) != 0) return true
    }
}

private fun artworkStreamPoll(fd: FileDescriptor): () -> Int {
    val entry = StructPollfd().apply { this.fd = fd; events = OsConstants.POLLIN.toShort() }
    val entries = arrayOf(entry)
    return {
        entry.revents = 0
        if (Os.poll(entries, URI_POLL_MS) > 0) entry.revents.toInt() else 0
    }
}

internal fun artworkSampleSize(width: Int, height: Int): Int? {
    if (width !in 1..IMAGE_SIDE_LIMIT || height !in 1..IMAGE_SIDE_LIMIT ||
        width.toLong() * height > IMAGE_PIXEL_LIMIT
    ) return null
    var sample = 1
    while (maxOf(width, height) > DECODE_SIDE * sample) sample *= 2
    return sample
}

internal fun decodeVehicleArtwork(bytes: ByteArray): Bitmap? {
    if (bytes.isEmpty() || bytes.size > ARTWORK_ENCODED_LIMIT) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val sample = artworkSampleSize(bounds.outWidth, bounds.outHeight) ?: return null
    val options = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.ARGB_8888
        inSampleSize = sample
        inScaled = false
    }
    val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
    if (image.width > DECODE_SIDE || image.height > DECODE_SIDE) {
        image.recycle()
        return null
    }
    return image
}

private fun checkArtworkCancellation(signal: CancellationSignal, cancelled: () -> Boolean) {
    if (cancelled()) throw OperationCanceledException()
    signal.throwIfCanceled()
}

internal fun readVehicleArtwork(resolver: ContentResolver, uri: Uri, signal: CancellationSignal,
    cancelled: () -> Boolean = { false }): Bitmap? {
    // Validate here too: no direct File access, network requests or permission escalation.
    if (vehicleArtworkUri(uri.toString()) == null) return null
    return runCatching {
        checkArtworkCancellation(signal, cancelled)
        val bytes = resolver.openAssetFileDescriptor(uri, "r", signal)?.use { descriptor ->
            if (descriptor.length > ARTWORK_ENCODED_LIMIT) return@use null
            val streamed = descriptor.parcelFileDescriptor.statSize < 0L
            // AutoCloseInputStream's constructor skips the asset offset. Never let it
            // perform a potentially blocking skip on an unseekable provider stream.
            if (streamed && descriptor.startOffset != 0L) return@use null
            val poll = if (streamed) artworkStreamPoll(descriptor.fileDescriptor) else null
            descriptor.createInputStream().use { input ->
                readArtworkBytes(input, signal, ARTWORK_ENCODED_LIMIT, descriptor.declaredLength, poll, cancelled)
            }
        } ?: return@runCatching null
        checkArtworkCancellation(signal, cancelled)
        decodeVehicleArtwork(bytes)
    }.getOrNull()
}

internal fun scaleVehicleArtwork(image: Bitmap): Bitmap {
    val factor = minOf(1.0, VEHICLE_ARTWORK_SIDE.toDouble() / maxOf(image.width, image.height))
    return Bitmap.createScaledBitmap(
        image, (image.width * factor).toInt().coerceAtLeast(1),
        (image.height * factor).toInt().coerceAtLeast(1), true,
    )
}

internal fun compressVehicleArtwork(bitmap: Bitmap): ByteArray? =
    ByteArrayOutputStream().use { output ->
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 82, output)) return@use null
        output.toByteArray().takeIf { it.size in 1..128 * 1024 }
    }

/**
 * Provider I/O is isolated from the embedded bitmap encoder. Even an unresponsive provider
 * can occupy at most one process-wide worker plus a bounded latest-request queue.
 */
internal class VehicleArtworkUriLoader(private val resolver: ContentResolver, private val handler: Handler) {
    companion object {
        private val worker = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            LinkedBlockingDeque<Runnable>(1), ThreadPoolExecutor.DiscardOldestPolicy())
        // A remote provider may block cancellation itself. Never send that Binder call on
        // the projection handler or create an unbounded number of cancellation threads.
        private val canceller = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            LinkedBlockingDeque<Runnable>(1), ThreadPoolExecutor.DiscardOldestPolicy())
    }

    private var request: Request? = null

    fun load(uris: List<Uri>, complete: (ByteArray?) -> Unit) {
        cancel()
        request = Request(resolver, handler, uris, complete).also { it.start() }
    }

    fun cancel() {
        request?.cancel()
        request = null
    }

    private class Request(
        private val resolver: ContentResolver, private val handler: Handler, private val uris: List<Uri>,
        private var completion: ((ByteArray?) -> Unit)?,
    ) {
        private val signal = CancellationSignal()
        private val cancelled = AtomicBoolean()
        private val deadline = SystemClock.elapsedRealtime() + URI_TIMEOUT_MS
        private fun expired() = cancelled.get() || SystemClock.elapsedRealtime() >= deadline
        private val timeout = Runnable { finish(null, abort = true) }
        private val task = Runnable {
            val result = runCatching {
                uris.firstNotNullOfOrNull { uri ->
                    checkArtworkCancellation(signal, ::expired)
                    runCatching { encode(uri) }.getOrNull()
                }
            }.getOrNull()
            if (!cancelled.get()) handler.post { finish(result.takeUnless { expired() }, abort = false) }
        }

        private fun encode(uri: Uri): ByteArray? {
            val image = readVehicleArtwork(resolver, uri, signal, ::expired) ?: return null
            return try {
                checkArtworkCancellation(signal, ::expired)
                val scaled = scaleVehicleArtwork(image)
                try {
                    checkArtworkCancellation(signal, ::expired)
                    compressVehicleArtwork(scaled)
                } finally {
                    if (scaled !== image) scaled.recycle()
                }
            } finally {
                image.recycle()
            }
        }

        fun start() {
            if (handler.postDelayed(timeout, URI_TIMEOUT_MS)) worker.execute(task)
            else cancel()
        }

        fun cancel() {
            if (completion == null) return
            completion = null
            cancelled.set(true)
            handler.removeCallbacks(timeout)
            // A queued request needs no Binder call. An active request cooperatively sees
            // the atomic gate even if signalling cancellation to its provider takes time.
            if (!worker.remove(task)) canceller.execute { runCatching { signal.cancel() } }
        }

        private fun finish(result: ByteArray?, abort: Boolean) {
            val callback = completion ?: return
            if (abort) cancel() else {
                completion = null
                handler.removeCallbacks(timeout)
            }
            callback(result)
        }
    }
}
