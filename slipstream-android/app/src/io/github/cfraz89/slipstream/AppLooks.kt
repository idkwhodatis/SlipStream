package io.github.cfraz89.slipstream

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.concurrent.thread

/** How apps last looked on the device's display, kept between sessions. */
object AppLooks {
    private const val TAG = "slipstream"
    private const val QUALITY = 80
    private val cache = LooksCache()

    private fun folder(context: Context) = File(context.noBackupFilesDir, "looks")

    /** From the display, else kept, else the phone's recents. */
    fun of(context: Context, app: String, owner: Shell.DisplayOwner? = Shell.displayOwner): Bitmap? =
        Shell.snapshot(app, owner) ?: BitmapFactory.decodeFile(cache.file(folder(context), app).path) ?: Shell.phoneSnapshot(app)

    fun keep(context: Context, app: String) {
        Shell.snapshot(app)?.let { save(context, app, it) }
    }

    fun save(context: Context, app: String, look: Bitmap, valid: () -> Boolean = { true }) {
        val write = cache.reserveIf(folder(context), app, valid) ?: return
        save(write, look)
    }

    /** Reserve the capture's place before handing off compression to the background. */
    fun keepAsync(context: Context, app: String, look: Bitmap, valid: () -> Boolean = { true }) {
        val write = cache.reserveIf(folder(context), app, valid) ?: return
        thread(name = "slipstream-look") { save(write, look) }
    }

    private fun save(write: LooksCache.Write, look: Bitmap) {
        try {
            cache.save(write) encode@{ stream ->
                // Compressing needs its pixels off the GPU.
                val pixels = look.copy(Bitmap.Config.ARGB_8888, false) ?: return@encode false
                try {
                    pixels.compress(Bitmap.CompressFormat.WEBP_LOSSY, QUALITY, stream)
                } finally {
                    pixels.recycle()
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "Couldn't keep ${write.file.name}'s look", e)
        }
    }

    /** Drops all but [apps]'. */
    fun retain(context: Context, apps: Set<String>, valid: () -> Boolean = { true }) {
        cache.retain(folder(context), apps, valid)
    }
}

/** A pending capture may publish only while it is the newest retained capture for its app. */
internal class LooksCache {
    class Write(val file: File)

    private val pending = mutableMapOf<File, Write>()
    private val activeParts = mutableSetOf<File>()

    fun file(folder: File, app: String) = File(folder, "$app.webp")

    @Synchronized
    fun reserve(folder: File, app: String): Write =
        Write(file(folder, app)).also { pending[it.file] = it }

    @Synchronized
    fun reserveIf(folder: File, app: String, valid: () -> Boolean): Write? =
        if (valid()) reserve(folder, app) else null

    /** Compression is outside the lock; only publication and retention serialize. */
    fun save(write: Write, encode: (OutputStream) -> Boolean) {
        var part: File? = null
        try {
            val temp = synchronized(this) {
                if (pending[write.file] !== write) return
                val folder = checkNotNull(write.file.parentFile)
                folder.mkdirs()
                File.createTempFile("look-", ".part", folder).also { activeParts.add(it) }
            }
            part = temp
            if (!temp.outputStream().use(encode)) throw IOException("Screenshot compression failed")
            synchronized<Unit>(this) {
                if (pending[write.file] === write) {
                    Files.move(temp.toPath(), write.file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        } finally {
            synchronized<Unit>(this) {
                part?.let {
                    it.delete()
                    activeParts.remove(it)
                }
                if (pending[write.file] === write) pending.remove(write.file)
            }
        }
    }

    @Synchronized
    fun retain(folder: File, apps: Set<String>, valid: () -> Boolean = { true }) {
        if (!valid()) return
        pending.keys.removeAll { it.parentFile == folder && it.nameWithoutExtension !in apps }
        folder.listFiles().orEmpty().forEach {
            when {
                it.extension == "webp" && it.nameWithoutExtension !in apps -> it.delete()
                it.extension == "part" && it !in activeParts -> it.delete()
                else -> Unit
            }
        }
    }
}
