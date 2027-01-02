package io.github.cfraz89.slipstream

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Zips the app log, the system log, device info and settings for a report. */
object LogBundle {
    private const val TAG = "slipstream"
    const val REPORT_EMAIL = "cfraz89@gmail.com"

    fun dir(context: Context) = File(context.cacheDir, "logs")

    /** Sends through [Reports] and returns null, else returns a share intent. Blocks. */
    @Synchronized
    fun send(context: Context, title: String, description: String, email: Boolean, video: Boolean): Intent? {
        val out = build(context, video)
        if (!email && Reports.on() && out.length() <= Reports.MAX_ATTACHMENT) {
            Reports.sendLogs(out, title, description)
            return null
        }
        val send = Intent(Intent.ACTION_SEND)
            .setType("application/zip")
            .putExtra(Intent.EXTRA_STREAM, LogsProvider.uriFor(out))
            .putExtra(Intent.EXTRA_SUBJECT, if (title.isEmpty()) "Slipstream issue report" else "Slipstream issue: $title")
            .putExtra(Intent.EXTRA_TEXT, "What happened, and roughly when:\n\n$description")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (isUpstreamBuild()) send.putExtra(Intent.EXTRA_EMAIL, arrayOf(REPORT_EMAIL))
        return Intent.createChooser(send, if (isUpstreamBuild()) "Send report" else "Share diagnostic logs")
    }

    @Synchronized
    fun clear(context: Context) {
        dir(context).listFiles()?.forEach { it.delete() }
    }

    private fun build(context: Context, video: Boolean): File {
        val dir = dir(context)
        dir.mkdirs()
        val external = context.getExternalFilesDir(null)
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        val out = File.createTempFile("slipstream-logs-$stamp-", ".zip", dir)
        var complete = false
        try {
            ZipOutputStream(FileOutputStream(out)).use { zip ->
                add(zip, "info.txt", info(context).toByteArray())
                external?.let { directory ->
                    // Open the oldest rotation first, before any ZIP compression. A live
                    // logcat rename cannot invalidate an already-open descriptor.
                    val rotations = LogRetention.rotations(File(directory, LogFiles.APP_LOG), Logging.APP_FILES)
                    withReportInputs(rotations.asReversed()) { inputs ->
                        for ((name, input) in inputs) addLog(zip, name, input)
                    }
                    if (video) {
                        val samples = directory.listFiles { _, name ->
                            name.startsWith(ScreenStream.SAMPLE_PREFIX)
                        }.orEmpty()
                        withReportInputs(samples.toList()) { inputs ->
                            for ((name, input) in inputs) {
                                zip.putNextEntry(ZipEntry("streams/$name"))
                                input.copyTo(zip)
                                zip.closeEntry()
                            }
                        }
                    }
                }
                // Streamed from the shell server: a shell copy makes MediaProvider abort.
                LogRetention.zipNames.forEachIndexed { part, name ->
                    Shell.systemLog(part)?.let { log ->
                        ParcelFileDescriptor.AutoCloseInputStream(log).use {
                            addLog(zip, name, it)
                        }
                    }
                }
            }
            complete = true
        } finally {
            if (!complete) out.delete()
        }
        // Keep the previous good report until the replacement ZIP is complete.
        dir.listFiles()?.filter { it != out }?.forEach { it.delete() }
        Log.i(TAG, "Log bundle of ${out.length()} bytes")
        return out
    }

    private fun addLog(zip: ZipOutputStream, name: String, log: InputStream) {
        zip.putNextEntry(ZipEntry(name))
        // Closing it would close the zip.
        val out = zip.writer()
        log.bufferedReader().lineSequence().filterNot(::secret).forEach {
            out.write(it)
            out.write('\n'.code)
        }
        out.flush()
        zip.closeEntry()
    }

    /** May contain the WiFi password. */
    private fun secret(line: String) = "passphrase=" in line || "connect-network" in line

    private fun add(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun info(context: Context) = buildString {
        try {
            append("Slipstream ").append(Updates.label(context.inEnglish())).append('\n')
        } catch (ignored: Exception) {
        }
        append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append(", Android ").append(Build.VERSION.RELEASE)
            .append(" (").append(Build.DISPLAY).append(")\n")
            .append("Shell server: ").append(if (Shell.available()) "yes" else "no")
            .append(", Shizuku: ").append(ShizukuAccess.state.name)
            .append(", paired: ").append(ServerStarter.paired(context)).append('\n')
            .append("Secure settings: ").append(ServerStarter.describeSettings(context)).append('\n')
            .append("Android Auto: ").append(AndroidAutoBlocker.describe(context)).append("\n\n")
            .append("Settings:\n")
        for ((key, value) in Profiles.global(context).all) {
            append("  ").append(key).append(" = ").append(value).append('\n')
        }
        append("Profile ").append(Profiles.current(context).name).append(":\n")
        for ((key, value) in Profiles.prefs(context).all) {
            append("  ").append(key).append(" = ").append(value).append('\n')
        }
    }
}
