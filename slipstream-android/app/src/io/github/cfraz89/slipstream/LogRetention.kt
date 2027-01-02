package io.github.cfraz89.slipstream

import android.util.Log
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit

/** Two independently rotated system rings, sharing the original four-file budget. */
internal object LogRetention {
    const val PARTS_PER_RING = 4
    private const val KB = 1024L
    private const val RAW_SUFFIX = ""
    private const val CRITICAL_SUFFIX = ".critical"

    // Low-volume projection/transport/codec events at INFO. More verbose framework
    // and unrelated application warnings remain in the recent raw ring.
    private val criticalTags = listOf(
        "slipstream:I", "AndroidRuntime:W", "ActivityManager:I", "ActivityTaskManager:I",
        "WindowManager:I", "PowerManagerService:I", "DisplayManagerService:I", "DisplayDeviceRepository:I",
        "KeyguardViewMediator:I", "WifiClientModeImpl:I", "WifiNetworkFactory:I", "WifiConnectivityManager:I",
        "WifiNative:I", "WifiConfigManager:W", "ConnectivityService:I", "BluetoothAdapter:I",
        "BluetoothManagerService:I", "AdapterService:I", "btm_acl:W", "UserServiceManager:I",
        "MediaCodec:I", "CCodec:I", "CCodecConfig:W", "CCodecBufferChannel:W",
        "GraphicBufferSource:W", "Codec2Client:W", "AudioTrack:W", "AudioRecord:W", "AudioFlinger:W",
        "DisplayMetricsGuard:I", "DisplayUtils:I",
        // Exact logcat tags, not wildcards. Avoid retaining unrelated notification content.
        "GH.PreflightManager:I", "GH.GHLifetimeManager:I", "GH.CarClientManager:I",
        "GH.CarControlManager:I", "GH.ConnBroadcast:I", "GH.MediaBCConnection:I",
        "GH.MediaPackageInfo:W", "GH.GhMediaPlayback:W", "GH.OverlayStateLD:W",
        "CAR.SERVICE:I", "CAR.PROJECTION.PRES:I", "CAR.AUTH:W", "CAR.VALIDATOR:W",
        "CAR.GAL.GAL.LITE:W", "CAR.GAL.SECURITY.LITE:W", "CAR.LITE.LITE:W", "CAR.XFER.LITE:W",
        "CAR.AUDIO:W", "CAR.AUDIO.FOCUS:I", "CAR.AUDIO.Policy:W", "CAR.INPUT:W", "CAR.BT:W",
    )

    internal data class Ring(val base: File, val fileKb: Int, val filters: List<String>) {
        val files get() = rotations(base, PARTS_PER_RING)

        fun command() = listOf(
            "logcat", "-b", "main,system,crash", "-v", "time", "-T", "1",
            "-f", base.path, "-r", fileKb.toString(), "-n", (PARTS_PER_RING - 1).toString(),
        ) + filters
    }

    fun rings(base: File, legacyFileKb: Int): List<Ring> {
        if (legacyFileKb <= 0) return emptyList()
        // Keep a short raw warning context even for a tiny legacy caller's budget.
        val rawKb = (legacyFileKb / 4).coerceAtLeast(1)
        val criticalKb = legacyFileKb - rawKb
        return listOf(
            Ring(base, rawKb, listOf("*:W")),
            Ring(File(base.path + CRITICAL_SUFFIX), criticalKb, listOf("*:S") + criticalTags),
        ).filter { it.fileKb > 0 }
    }

    fun rotations(base: File, count: Int): List<File> =
        List(count) { part -> if (part == 0) base else File(base.path + ".$part") }

    /** The legacy AIDL's part numbers 0..3 still address the original raw ring. */
    fun systemParts(base: File): List<File> =
        listOf(RAW_SUFFIX, CRITICAL_SUFFIX).flatMap { rotations(File(base.path + it), PARTS_PER_RING) }

    val zipNames = listOf("slipstream-system.log", "slipstream-system-critical.log")
        .flatMap { rotations(File(it), PARTS_PER_RING).map(File::getName) }

    /** Trim only on startup/resize after writers retire, not while logcat rotates. */
    @Throws(IOException::class)
    fun trim(files: List<File>, fileKb: Int) {
        val limit = fileKb.toLong() * KB
        for (file in files) {
            if (file.length() <= limit) continue
            // Preserve the most recent complete lines. Replace atomically instead
            // of mutating a file that an already-open report may be reading.
            val temporary = Files.createTempFile(file.absoluteFile.parentFile!!.toPath(), trimPrefix(file), ".tmp")
            try {
                RandomAccessFile(file, "r").use { input ->
                    val length = input.length()
                    val start = (length - limit).coerceAtLeast(0L)
                    val buffer = ByteArray(8192)
                    // Find the last complete line, scanning backwards in blocks.
                    // A process stopped halfway through a line must not turn that
                    // fragment into an exported log entry.
                    val end = completeLineEnd(input, start, length, buffer)
                    if (start > 0L) {
                        input.seek(start - 1)
                        if (input.read() != '\n'.code) {
                            while (input.filePointer < end && input.read() != '\n'.code) {
                                // Discard a partial first line.
                            }
                        }
                    } else input.seek(start)
                    Files.newOutputStream(temporary).use { output ->
                        while (input.filePointer < end) {
                            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), end - input.filePointer).toInt())
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                }
                Files.move(temporary, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
    }

    private fun trimPrefix(file: File) = ".${file.name}-trim-"

    /** A service killed between writing and rename leaves an uncounted temporary file. */
    @Throws(IOException::class)
    fun cleanTemporaryFiles(files: List<File>) {
        val first = files.firstOrNull() ?: return
        val prefixes = files.map(::trimPrefix)
        val parent = first.absoluteFile.parentFile ?: return
        parent.listFiles()?.forEach { file ->
            if (file.name.endsWith(".tmp") && prefixes.any { file.name.startsWith(it) }) {
                Files.deleteIfExists(file.toPath())
            }
        }
    }

    private fun completeLineEnd(input: RandomAccessFile, start: Long, length: Long, buffer: ByteArray): Long {
        var end = length
        while (end > start) {
            val from = (end - buffer.size).coerceAtLeast(start)
            input.seek(from)
            val count = (end - from).toInt()
            input.readFully(buffer, 0, count)
            for (i in count - 1 downTo 0) if (buffer[i] == '\n'.code.toByte()) return from + i + 1
            end = from
        }
        return start
    }
}

/**
 * The built-in shell server and Shizuku can overlap during handover. Never
 * signal or modify a shared ring while another live service owns its lease.
 * Keep the file itself (even after release): deleting it races with an opener
 * that already holds the old inode.
 */
internal class SystemLogLease(base: File) {
    companion object {
        // POSIX record locks belong to the process, so closing a second
        // descriptor to this inode can release an existing lock. Avoid even
        // opening another channel for the same path within this JVM.
        private val localOwners = mutableMapOf<String, SystemLogLease>()
    }

    private val file = File(base.path + ".owner.lock").absoluteFile
    private val path = file.path
    private var channel: FileChannel? = null
    private var lock: FileLock? = null

    @Throws(IOException::class)
    fun acquire(): Boolean = synchronized(localOwners) {
        if (lock?.isValid == true) return@synchronized true
        if (localOwners[path] != null) return@synchronized false
        val next = FileChannel.open(file.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        try {
            val acquired = try { next.tryLock() } catch (_: OverlappingFileLockException) { null }
            if (acquired == null) return@synchronized false
            channel = next
            lock = acquired
            localOwners[path] = this
            true
        } finally {
            if (channel !== next) next.close()
        }
    }

    fun release() = synchronized(localOwners) {
        // Closing the channel releases its lock even if FileLock.release throws.
        val previous = channel
        lock = null
        channel = null
        try {
            previous?.close()
        } finally {
            if (localOwners[path] === this) localOwners.remove(path)
        }
    }
}

/** Owns both shell logcat subprocesses. Old shell servers can leave orphan logcat writers. */
internal class SystemLogCapture(
    private val base: File,
    private val launch: (List<String>) -> Process = { command ->
        ProcessBuilder(command).redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
    },
    private val retireOrphans: () -> Boolean = { LogcatProcesses.retireOrphans(base) },
    private val warning: (String, Exception?) -> Unit = { message, error -> Log.w("slipstream", message, error) },
) {
    private val writers = mutableListOf<Process>()
    private var fileKb = 0
    private var runningKb = 0
    val files = LogRetention.systemParts(base)
    private val lease = SystemLogLease(base)
    private var closed = false

    @Synchronized
    fun configure(on: Boolean, legacyFileKb: Int) {
        if (closed || !acquireLease()) return
        try {
            fileKb = if (on) legacyFileKb.coerceAtLeast(0) else 0
            if (fileKb > 0 && fileKb == runningKb &&
                writers.size == LogRetention.rings(base, fileKb).size && writers.all { it.isAlive }
            ) return
            if (stopForRestart()) start()
        } finally {
            releaseIdleLease()
        }
    }

    @Synchronized
    fun clear() {
        if (closed || !acquireLease()) return
        try {
            if (!stopForRestart()) return
            LogRetention.cleanTemporaryFiles(files)
            files.forEach { Files.deleteIfExists(it.toPath()) }
            start()
        } catch (e: IOException) {
            warning("Couldn't clear the system log", e)
        } finally {
            releaseIdleLease()
        }
    }

    /** Service destruction may overlap its replacement. Stop only our own
     * processes, never globally signal this path after the new service starts. */
    @Synchronized
    fun shutdown() {
        closed = true
        fileKb = 0
        retireOwned()
        if (writers.isNotEmpty()) warning("Owned system log writer did not retire", null)
        releaseIdleLease()
    }

    private fun acquireLease(): Boolean {
        try {
            // Handover is normally released before selecting the next backend.
            // Allow a short overlap without ever killing its live writer.
            repeat(10) {
                if (lease.acquire()) return true
                Thread.sleep(50L)
            }
            warning("Another shell service owns the system log; not modifying it", null)
        } catch (e: IOException) {
            warning("Couldn't acquire the system log lease", e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return false
    }

    private fun releaseIdleLease() {
        if (writers.any { it.isAlive }) return
        try { lease.release() } catch (e: IOException) {
            warning("Couldn't release the system log lease", e)
        }
    }

    private fun retireOwned() {
        runningKb = 0
        writers.removeAll { LogcatProcesses.retire(it) }
    }

    private fun stopForRestart(): Boolean {
        // Even if a known child fails to retire, try the orphan cleanup before
        // declining a replacement. Never start a second writer on its path.
        retireOwned()
        val orphansRetired = retireOrphans()
        writers.removeAll { !it.isAlive }
        val stopped = writers.isEmpty() && orphansRetired
        if (!stopped) warning("Previous system log writers did not retire; not restarting", null)
        return stopped
    }

    private fun start() {
        if (fileKb <= 0) return
        try {
            val rings = LogRetention.rings(base, fileKb)
            LogRetention.cleanTemporaryFiles(files)
            // Older installations may have filled the whole system budget with
            // raw files. Trim before assigning part of it to critical history.
            // A one-KB legacy caller has no space for a critical ring. Remove only
            // the now-unallocated files, not the retained raw history.
            for (file in files - rings.flatMap { it.files }.toSet()) Files.deleteIfExists(file.toPath())
            for (ring in rings) LogRetention.trim(ring.files, ring.fileKb)
            for (ring in rings) writers += launch(ring.command())
            runningKb = fileKb
        } catch (e: IOException) {
            warning("No system log", e)
            // A partial start must not leave a live writer beside the next attempt.
            // Only already-launched owned processes can be affected by this
            // failure; do not signal another service's newly launched writers.
            retireOwned()
        }
    }
}

/** A single unprivileged app logcat, with the same retire-before-trim rule as the shell rings. */
internal class AppLogCapture(
    private val base: File,
    count: Int,
    private val launch: (List<String>) -> Process = { command ->
        ProcessBuilder(command).redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
    },
    private val warning: (String, Exception?) -> Unit = { message, error -> Log.w("slipstream", message, error) },
) {
    val files = LogRetention.rotations(base, count)
    private var writer: Process? = null
    private var runningKb = 0

    fun configure(fileKb: Int) {
        if (fileKb > 0 && fileKb == runningKb && writer?.isAlive == true) return
        if (!stop() || fileKb <= 0) return
        try {
            LogRetention.cleanTemporaryFiles(files)
            LogRetention.trim(files, fileKb)
            writer = launch(listOf(
                "logcat", "-v", "time", "-T", "1", "-f", base.path,
                "-r", fileKb.toString(), "-n", (files.size - 1).toString(), "*:I", "slipstream:D",
            ))
            runningKb = fileKb
        } catch (e: IOException) {
            warning("No app log file", e)
        }
    }

    fun stop(): Boolean {
        val previous = writer ?: return true
        if (!LogcatProcesses.retire(previous)) {
            warning("Previous app log writer did not retire; not modifying its files", null)
            return false
        }
        writer = null
        runningKb = 0
        return true
    }

    fun clear(): Boolean {
        if (!stop()) return false
        try {
            LogRetention.cleanTemporaryFiles(files)
            files.forEach { Files.deleteIfExists(it.toPath()) }
            return true
        } catch (e: IOException) {
            warning("Couldn't clear the app log", e)
            return false
        }
    }
}

internal object LogcatProcesses {
    private const val RETIRE_MS = 500L
    private const val ORPHAN_ROUNDS = 5

    fun retire(process: Process): Boolean = try {
        if (process.isAlive) {
            process.destroy()
            if (!process.waitFor(RETIRE_MS, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                process.waitFor(RETIRE_MS, TimeUnit.MILLISECONDS)
            }
        }
        !process.isAlive
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    fun retireOrphans(base: File): Boolean {
        return try {
            // Match logcat's executable and its exact output path, not other processes
            // that merely mention the log name. Include the old and critical ring.
            val path = base.path.replace(".", "\\.")
            val pattern = "(^|/)logcat[[:space:]].*[[:space:]]$path(\\.critical)?([[:space:]]|$)"
            var retired = false
            repeat(ORPHAN_ROUNDS) {
                if (!retired) {
                    val killer = ProcessBuilder("pkill", "-9", "-f", pattern)
                        .redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
                    if (!killer.waitFor(RETIRE_MS, TimeUnit.MILLISECONDS)) {
                        killer.destroyForcibly()
                        return false
                    }
                    // 1 means no matching writer. After signaling, verify absence.
                    when (killer.exitValue()) {
                        1 -> retired = true
                        0 -> Thread.sleep(50L)
                        else -> return false
                    }
                }
            }
            retired
        } catch (e: IOException) {
            Log.w("slipstream", "Couldn't retire previous logcat writers", e)
            false
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }
}

/** Missing entries are expected when logcat rotates or a capture is removed mid-export.
 * Do not turn an ordinary rename into a failed report, or reopen a moved path while
 * writing the ZIP. All opened streams are closed even when writing fails. */
internal fun withReportInputs(files: List<File>, consume: (List<Pair<String, InputStream>>) -> Unit) {
    val inputs = mutableListOf<Pair<String, InputStream>>()
    try {
        for (file in files) {
            try {
                inputs += file.name to file.inputStream()
            } catch (_: FileNotFoundException) {
                // Removed/rotated after enumeration. Preserve the other entries.
            }
        }
        consume(inputs)
    } finally {
        for ((_, input) in inputs) runCatching { input.close() }
    }
}
