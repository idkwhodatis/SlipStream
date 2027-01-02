package io.github.cfraz89.slipstream

import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/** Reuses both the PCM block and the byte view for an entire capture. */
internal class PcmBlockDecoder(sampleCount: Int) {
    val samples = ShortArray(sampleCount)
    val bytes = ByteArray(sampleCount * 2)
    private val shorts = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asShortBuffer()

    fun decode(): ShortArray {
        shorts.rewind()
        shorts.get(samples)
        return samples
    }
}

/** Forwards the PCM16 of [ShellAudio]'s pipe to the native CarPlay session. */
internal class ShellAudioCapture(
    private val handle: Long,
    private val sampleRate: Int,
    private val channels: Int,
) {
    private val lock = Any()
    var running = false
        get() = synchronized(lock) { field }
        private set(value) = synchronized(lock) { field = value }
    private var stream: DataInputStream? = null

    /** Null once started, else why not. */
    fun start(): String? {
        val pipe = Shell.captureAudio(sampleRate, channels) ?: return "The shell server couldn't capture audio"
        val input = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(pipe))
        stream = input
        running = true
        thread(name = "slipstream-audio-$handle", isDaemon = true) { forward(input) }
        return null
    }

    /** Stops, with what's playing moved to the phone. */
    fun release() {
        running = false
        Shell.releaseAudio()
        stop()
    }

    /** Stops, pausing what's playing. */
    fun stop() {
        running = false
        try {
            stream?.close()
        } catch (ignored: IOException) {
        }
        stream = null
    }

    private fun forward(input: DataInputStream) {
        val block = PcmBlockDecoder(sampleRate * channels / 100)
        val stats = Pcm16WindowStats(sampleRate.toLong() * channels * 5L)
        try {
            while (true) {
                input.readFully(block.bytes)
                val samples = block.decode()
                // Under the lock, so nothing is pushed once stop() returns.
                synchronized(lock) {
                    if (!running) return
                    Native.pushAudio(handle, samples, samples.size)
                }
                stats.observe(samples)?.let { logStats(it) }
            }
        } catch (e: IOException) {
            if (running) Log.w("slipstream", "Audio capture pipe closed", e)
            running = false
        } finally {
            try {
                input.close()
            } catch (ignored: IOException) {
            }
            stats.take()?.let { logStats(it) }
        }
    }

    private fun logStats(stats: Pcm16Stats) {
        Log.i("slipstream", "Audio capture: ${stats.summary()}")
    }
}
