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
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
        assertEquals(listOf("cover", "deny", "missing", "huge"), provider.opened)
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
            val length = if (uri.lastPathSegment == "huge") ARTWORK_ENCODED_LIMIT.toLong() + 1 else file.length()
            return AssetFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), 0, length)
        }
    }
}
