package io.github.cfraz89.slipstream

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.Pipe
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VehicleArtworkUriTest {
    private val authority = "art.test"
    private fun uri(path: String) = Uri.parse("content://$authority/$path")

    @Test
    fun embeddedBitmapWinsAndOnlyGrantedContentSchemeCandidatesAreConsidered() {
        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_ART_URI, "https://example.invalid/cover")
            .putString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI, uri("album").toString())
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI, uri("icon").toString())
            .build()
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        assertEquals(VehicleArtworkSource.Embedded(bitmap, bitmap.generationId), vehicleArtworkSource(bitmap, metadata))
        assertEquals(VehicleArtworkSource.Provider(listOf(uri("album"), uri("icon"))),
            vehicleArtworkSource(null, metadata))
        assertEquals(VehicleArtworkSource.Provider(listOf(uri("album"), uri("icon"))),
            vehicleArtworkSource(null, metadata))
        bitmap.recycle()
        assertEquals(VehicleArtworkSource.Provider(listOf(uri("album"), uri("icon"))),
            vehicleArtworkSource(bitmap, metadata))
        for (invalid in listOf("file:///tmp/file.jpg", "http://example.invalid/cover",
            "android.resource://app/12", "content:/not-an-authority", "content://",
            "content://10@art.test/cover", "content://art.test/" + "a".repeat(4096))
        ) assertNull(vehicleArtworkUri(invalid))
        val duplicate = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_ART_URI, uri("cover").toString())
            .putString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI, uri("cover").toString())
            .build()
        assertEquals(listOf(uri("cover")), vehicleArtworkUris(duplicate))
    }

    @Test
    fun stableProviderRechecksOnlyAfterLongCooldownOnReconciliation() {
        val state = VehicleArtworkUriRevalidation()
        val track = VehicleArtworkIdentity("session", "player", "media", "title", "artist", "album")
        val provider = VehicleArtworkSource.Provider(listOf(uri("cover")))
        val first = state.select(track, provider, true, 1)
        for (now in 1000L..120_000L step 1000L) {
            assertEquals(first, state.select(track, provider, true, now))
        }
        assertEquals(first, state.select(track, provider, false, 121_000))
        val refresh = state.select(track, provider, true, 121_000)
        assertTrue(first != refresh)
        assertEquals(refresh, state.select(track, provider, true, 151_000))
        val next = state.select(track.copy(mediaId = "next"), provider, false, 151_001)
        assertTrue(refresh != next)
    }

    @Test
    fun withdrawnAndReadvertisedProviderReopensEvenAfterFailedGrant() {
        val revalidation = VehicleArtworkUriRevalidation()
        val selection = VehicleArtworkSelection<VehicleArtworkSource>()
        val track = VehicleArtworkIdentity("session", "player", "media", "title", "artist", "album")
        val provider = VehicleArtworkSource.Provider(listOf(uri("cover")))
        fun candidate(now: Long) = revalidation.select(track, provider, false, now)
        val first = requireNotNull(selection.select(track, candidate(1)))
        assertFalse(selection.complete(first, null))
        val retry = requireNotNull(selection.select(track, candidate(2)))
        assertFalse(selection.complete(retry, null))
        assertNull(selection.select(track, candidate(3)))
        // Simulate media metadata withdrawing then restoring its URI permission.
        assertNull(selection.select(track, revalidation.select(track, null, false, 4)))
        val restored = requireNotNull(selection.select(track, candidate(5)))
        assertFalse(selection.complete(retry, byteArrayOf(9)))
        assertTrue(selection.complete(restored, byteArrayOf(1, 2)))
        assertArrayEquals(byteArrayOf(1, 2), selection.bytes)

        // Keep the last published art during a transient gap, but re-open the
        // restored source to refresh its content without waiting 120 seconds.
        assertNull(selection.select(track, revalidation.select(track, null, false, 6)))
        assertArrayEquals(byteArrayOf(1, 2), selection.bytes)
        val refreshed = requireNotNull(selection.select(track, candidate(7)))
        assertTrue(selection.complete(refreshed, byteArrayOf(3, 4)))
        assertArrayEquals(byteArrayOf(3, 4), selection.bytes)
    }

    @Test
    fun encodedBytesAndDecodedDimensionsAreBounded() {
        val signal = CancellationSignal()
        val bytes = byteArrayOf(1, 2, 3, 4)
        assertArrayEquals(bytes, readArtworkBytes(ByteArrayInputStream(bytes), signal, 4))
        assertNull(readArtworkBytes(ByteArrayInputStream(bytes), signal, 3))
        assertNull(readArtworkBytes(ByteArrayInputStream(byteArrayOf()), signal, 4))
        signal.cancel()
        val failure = runCatching { readArtworkBytes(ByteArrayInputStream(bytes), signal, 4) }.exceptionOrNull()
        assertTrue(failure is OperationCanceledException)
        val gate = runCatching {
            readArtworkBytes(ByteArrayInputStream(bytes), CancellationSignal(), 4) { true }
        }.exceptionOrNull()
        assertTrue(gate is OperationCanceledException)
        assertEquals(1, artworkSampleSize(512, 512))
        assertEquals(2, artworkSampleSize(513, 1))
        assertEquals(16, artworkSampleSize(8000, 8000))
        assertNull(artworkSampleSize(16_384, 16_384))
        assertNull(artworkSampleSize(16_385, 1))
        assertNull(artworkSampleSize(0, 512))
        assertNull(decodeVehicleArtwork(byteArrayOf(0, 0, 0)))
    }

    @Test
    fun declaredAssetLengthNeverReadsBeyondRangeOrWaitsForAnExtraEof() {
        val signal = CancellationSignal()
        val bytes = byteArrayOf(1, 2, 3, 4)
        var polls = 0
        val input = ByteArrayInputStream(bytes)
        assertArrayEquals(byteArrayOf(1, 2), readArtworkBytes(input, signal, 4, declaredLength = 2,
            poll = { polls++; OsConstants.POLLIN }))
        assertEquals(1, polls)
        assertEquals(3, input.read())
        assertNull(readArtworkBytes(ByteArrayInputStream(bytes), signal, 8, declaredLength = 5))
    }

    @Test
    fun readinessWaitCancelsStalledRealPipeAfterShortReadsWithoutEnteringBlockingRead() {
        // Robolectric's ParcelFileDescriptor pipe is backed by an ordinary file. Use the
        // JVM's actual OS-backed pipe/selector to exercise our readiness/read loop, not
        // that file-backed shadow. The Android Os.poll bridge still needs an on-device test.
        val pipe = Pipe.open()
        pipe.source().use { source ->
            pipe.sink().use { sink ->
                Selector.open().use { selector ->
                    source.configureBlocking(false)
                    source.register(selector, SelectionKey.OP_READ)
                    val signal = CancellationSignal()
                    sink.write(ByteBuffer.wrap(byteArrayOf(1, 2)))
                    var reads = 0
                    val input = object : InputStream() {
                        override fun read(): Int = error("Unexpected single byte read")
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            reads++
                            val count = source.read(ByteBuffer.wrap(b, off, len))
                            check(count > 0) { "Read attempted without data" }
                            return count
                        }
                    }
                    var timedOutPolls = 0
                    val failure = runCatching {
                        readArtworkBytes(input, signal, 8, poll = {
                            if (selector.select(25) == 0) {
                                if (++timedOutPolls == 2) signal.cancel()
                                0
                            } else {
                                selector.selectedKeys().clear()
                                OsConstants.POLLIN
                            }
                        })
                    }.exceptionOrNull()
                    assertTrue(failure is OperationCanceledException)
                    assertEquals(1, reads)
                    assertEquals(2, timedOutPolls)
                }
            }
        }
    }

    @Test
    fun actualContentResolverPathLoadsCoverAndRejectsMissingDeniedAndOversized() {
        val app = RuntimeEnvironment.getApplication()
        val file = File(app.cacheDir, "uri-cover.png")
        // A valid one-pixel PNG, independent of any network or external file.
        file.writeBytes(Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGP4z8DwHwAFAAH/iZk9HQAAAABJRU5ErkJggg==",
        ))
        val provider = CoverProvider(file)
        provider.attachInfo(app, ProviderInfo().apply { authority = this@VehicleArtworkUriTest.authority; exported = true })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        val signal = CancellationSignal()
        val cover = readVehicleArtwork(app.contentResolver, uri("cover"), signal)
        assertNotNull(cover)
        requireNotNull(cover)
        assertEquals(1, cover.width)
        assertEquals(1, cover.height)
        cover.recycle()
        assertNull(readVehicleArtwork(app.contentResolver, uri("deny"), signal))
        assertNull(readVehicleArtwork(app.contentResolver, uri("missing"), signal))
        assertNull(readVehicleArtwork(app.contentResolver, uri("huge"), signal))
        assertNull(readVehicleArtwork(app.contentResolver, Uri.parse("file:///tmp/cover"), signal))
        val offset = readVehicleArtwork(app.contentResolver, uri("offset"), signal)
        assertNotNull(offset)
        requireNotNull(offset).recycle()
        assertEquals(listOf("cover", "deny", "missing", "huge", "offset"), provider.opened)
    }

    private class CoverProvider(private val file: File) : ContentProvider() {
        val opened = mutableListOf<String?>()

        override fun onCreate() = true
        override fun getType(uri: Uri) = "image/png"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

        override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor? {
            opened += uri.lastPathSegment
            if (uri.lastPathSegment == "deny") throw SecurityException("No grant")
            if (uri.lastPathSegment == "missing") return null
            if (uri.lastPathSegment == "offset") {
                val container = File(file.parentFile, "padded-cover")
                container.writeBytes(byteArrayOf(10, 20, 30) + file.readBytes() + byteArrayOf(40, 50))
                return AssetFileDescriptor(ParcelFileDescriptor.open(container, ParcelFileDescriptor.MODE_READ_ONLY),
                    3, file.length())
            }
            val length = if (uri.lastPathSegment == "huge") ARTWORK_ENCODED_LIMIT.toLong() + 1 else file.length()
            return AssetFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), 0, length)
        }
    }
}
