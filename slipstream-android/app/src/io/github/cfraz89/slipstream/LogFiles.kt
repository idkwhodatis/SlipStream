package io.github.cfraz89.slipstream

import android.content.Context
import android.util.Log
import java.io.File

/** The logs [Logging] sets: the app's, in Android/data/.../files, and the shell server's system log. */
object LogFiles {
    private const val TAG = "slipstream"
    const val APP_LOG = "slipstream.log"
    private var appCapture: AppLogCapture? = null
    private val systemControl = Any()

    private fun dir(context: Context) = context.getExternalFilesDir(null)

    /** Restarts the app log with the current settings, if they keep one. */
    @Synchronized
    fun start(context: Context) {
        if (!Logging.on(context)) {
            stop()
            return
        }
        capture(context)?.configure(Logging.appFileKb(context))
    }

    private fun capture(context: Context): AppLogCapture? {
        appCapture?.let { return it }
        val dir = dir(context) ?: return null
        return AppLogCapture(File(dir, APP_LOG), Logging.APP_FILES).also { appCapture = it }
    }

    @Synchronized
    fun stop() {
        appCapture?.stop()
    }

    /** Both logs, after a settings change. Blocks on the shell server. */
    fun apply(context: Context) {
        start(context)
        applySystem(context)
    }

    /** Blocks on the shell server. */
    fun applySystem(context: Context) = withStableSystem {
        Shell.setSystemLog(Logging.on(context), Logging.systemFileKb(context))
    }

    /** A pending apply/clear must finish before releasing the old shell backend. */
    fun pauseSystemForSwitch() = synchronized(systemControl) {
        Shell.setSystemLog(false, 0)
    }

    private fun withStableSystem(action: () -> Unit) {
        // Shell backend switching sets its flag before pausing the old capture.
        // Check under the same lock used by that pause; never retain a stale
        // binder across handover. A connected callback during the switch must
        // be allowed to apply the settings to the newly selected backend.
        repeat(60) {
            synchronized(systemControl) {
                if (!ShizukuAccess.switching) {
                    action()
                    return
                }
            }
            try {
                Thread.sleep(50L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
        Log.w(TAG, "Shell backend switch still pending; system log unchanged")
    }

    /** Logs, stream samples and report bundles. Blocks on the shell server. */
    @Synchronized
    fun clear(context: Context) {
        capture(context)?.clear()
        dir(context)?.listFiles { _, name -> name.startsWith(ScreenStream.SAMPLE_PREFIX) }
            ?.forEach { it.delete() }
        LogBundle.clear(context)
        withStableSystem { Shell.clearSystemLog() }
        start(context)
    }

    /** Bytes kept, the system log's included. Blocks on the shell server. */
    fun size(context: Context): Long =
        files(context).sumOf { it.length() } + Shell.systemLogSize()

    private fun files(context: Context): List<File> =
        dir(context)?.listFiles { _, name -> name.startsWith(APP_LOG) || name.startsWith(ScreenStream.SAMPLE_PREFIX) }
            ?.toList().orEmpty()
}
