package io.github.cfraz89.slipstream

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * What the device's speakers carry, captured as shell and streamed into a pipe as PCM16. While it
 * records, Android doesn't play that on the phone. Ends at [release], when another capture starts,
 * or when the reader goes, which pauses what's playing.
 */
object ShellAudio {
    private const val TAG = "slipstream"
    private const val SHELL = "com.android.shell"

    private const val PAUSE_POLL_MS = 5L
    private const val PAUSE_CANCEL_MS = 100L

    /** Of 10 ms: how often the volume is looked at. */
    private const val VOLUME_CHUNKS = 50

    private var current: Capture? = null

    private class Capture(private val route: MediaRoute, val record: AudioRecord, val audio: AudioManager) {
        private val volume = MediaVolume(audio)
        val lifetime = AudioCaptureLifetime()
        val running get() = lifetime.running

        fun keepAudible() = lifetime.whileRunning { volume.lift() }

        fun stop() = lifetime.stop(
            // Stop the recorder first: restoring volume or unregistering the mix can block.
            stopReading = { safely("stop audio output capture") { record.stop() } },
        ) {
            try {
                safely("restore media volume") { volume.restore() }
            } finally {
                close(route)
            }
        }
    }

    /** Retain the shell command that works for this UID, but never wait for it on the PCM pump. */
    private class PauseProcess(private val process: java.lang.Process) : AudioPauseCommand {
        override fun exitCode(): Int? = try {
            process.exitValue()
        } catch (ignored: IllegalThreadStateException) {
            null
        }

        override fun cancel() = safely("cancel audio pause command") {
            if (process.isAlive) {
                process.destroyForcibly()
                try {
                    if (!process.waitFor(PAUSE_CANCEL_MS, TimeUnit.MILLISECONDS)) {
                        Log.w(TAG, "Audio pause command did not exit after cancellation")
                    }
                } catch (ignored: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
    }

    /** The phone plays its sound itself. */
    @Synchronized
    fun release() {
        val previous = current
        current = null
        previous?.stop()
    }

    @SuppressLint("MissingPermission") // Shell holds RECORD_AUDIO and CAPTURE_AUDIO_OUTPUT.
    @Synchronized
    fun capture(context: Context, sampleRate: Int, channels: Int): ParcelFileDescriptor? {
        // Before the next route opens: what's playing when a route closes goes to the phone's speaker.
        release()
        val mask = if (channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
        val shell = object : ContextWrapper(context) {
            override fun getPackageName() = SHELL
            override fun getOpPackageName() = SHELL
            override fun getAttributionSource() =
                AttributionSource.Builder(Process.myUid()).setPackageName(SHELL).build()
        }
        var route: MediaRoute? = null
        var record: AudioRecord? = null
        var capture: Capture? = null
        var pipe: Pair<ParcelFileDescriptor, ParcelFileDescriptor>? = null
        return try {
            val minimum = AudioRecord.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
            check(minimum > 0) { "No capture buffer for $sampleRate Hz" }
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(mask)
                .build()
            val routed = MediaRoute(shell, format)
            route = routed
            val opened = routed.record(maxOf(minimum * 2, sampleRate * channels * 2 / 5))
            record = opened
            opened.startRecording()
            check(opened.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Recording didn't start" }
            val (read, write) = ParcelFileDescriptor.createPipe()
            pipe = read to write
            val started = Capture(routed, opened, shell.getSystemService(AudioManager::class.java))
            capture = started
            current = started
            Log.i(TAG, "Capturing the phone's audio output")
            // Once the worker starts it owns write and the record; no fallible setup follows.
            thread(name = "slipstream-audio", isDaemon = true) {
                pump(started, write, sampleRate * channels / 100 * 2)
            }
            read
        } catch (e: IOException) {
            failed(capture, pipe, route, record, e)
        } catch (e: RuntimeException) {
            failed(capture, pipe, route, record, e)
        }
    }

    private fun failed(
        capture: Capture?, pipe: Pair<ParcelFileDescriptor, ParcelFileDescriptor>?,
        route: MediaRoute?, record: AudioRecord?, e: Exception,
    ): ParcelFileDescriptor? {
        Log.w(TAG, "Couldn't capture the phone's audio output", e)
        if (current === capture) current = null
        pipe?.let { (read, write) ->
            closePipe(read)
            closePipe(write)
        }
        try {
            capture?.stop()
        } finally {
            record?.let { safely("release failed audio output capture") { it.release() } }
            if (capture == null) route?.let(::close)
        }
        return null
    }

    private fun closePipe(pipe: ParcelFileDescriptor) {
        try {
            pipe.close()
        } catch (ignored: IOException) {
        }
    }

    private inline fun safely(action: String, run: () -> Unit) {
        try {
            run()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Couldn't $action", e)
        }
    }

    private fun close(route: MediaRoute) = try {
        route.close()
    } catch (e: RuntimeException) {
        Log.w(TAG, "Couldn't give the phone its sound back", e)
        Unit
    }

    private fun pump(capture: Capture, write: ParcelFileDescriptor, chunk: Int) {
        val bytes = ByteArray(chunk)
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(write).use { out ->
                var chunks = 0
                while (capture.running) {
                    if (chunks++ % VOLUME_CHUNKS == 0) capture.keepAudible()
                    val count = capture.record.read(bytes, 0, bytes.size)
                    if (count < 0) {
                        if (capture.running) Log.w(TAG, "Audio output capture failed: $count")
                        break
                    }
                    if (!capture.running) break
                    out.write(bytes, 0, count)
                }
            }
        } catch (ignored: IOException) {
            pauseAndDrain(capture, bytes)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Audio output capture failed", e)
        } finally {
            try {
                capture.stop()
            } finally {
                safely("release audio output capture") { capture.record.release() }
                synchronized(this) {
                    if (current === capture) current = null
                }
                Log.i(TAG, "Audio output capture ended")
            }
        }
    }

    private fun pauseAndDrain(capture: Capture, bytes: ByteArray) {
        // The pipe reader disappeared. Keep the muted route until pause has had time to take
        // effect, but continue consuming/discarding its PCM instead of sleeping with AudioRecord
        // running. An old capture cannot launch a pause after release/replacement has retired it.
        try {
            if (!capture.running || !MediaPlayback.playing(capture.audio)) return
            val command = capture.lifetime.beginPause {
                val process = ProcessBuilder("cmd", "media_session", "dispatch", "pause")
                    .redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
                Log.i(TAG, "Pausing the phone's media")
                PauseProcess(process)
            } ?: return
            val result = drainAfterAudioPause(
                command, { capture.running }, SystemClock::elapsedRealtime,
                { capture.record.read(bytes, 0, bytes.size, AudioRecord.READ_NON_BLOCKING) },
                { Thread.sleep(PAUSE_POLL_MS) },
            )
            when (result) {
                AudioPauseDrainResult.COMMAND_TIMEOUT -> Log.w(TAG, "Audio pause command timed out")
                AudioPauseDrainResult.READ_FAILED -> if (capture.running) Log.w(TAG, "Audio pause drain failed")
                AudioPauseDrainResult.COMPLETE -> command.exitCode()?.takeIf { it != 0 }?.let {
                    Log.w(TAG, "Audio pause command failed: $it")
                }
                AudioPauseDrainResult.STOPPED -> Unit
            }
        } catch (e: IOException) {
            Log.w(TAG, "Couldn't pause the phone's media", e)
        } catch (ignored: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Couldn't drain audio during pause", e)
        }
    }
}
