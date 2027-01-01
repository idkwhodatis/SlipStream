package io.github.cfraz89.slipstream

/** The command must not be waited on by the PCM pump. */
internal interface AudioPauseCommand {
    /** Null while the process is still running. */
    fun exitCode(): Int?
    fun cancel()
}

/** A capture owns both its muted route and any in-flight pause command until it is retired. */
internal class AudioCaptureLifetime {
    @Volatile var running = true
        private set
    private var pause: AudioPauseCommand? = null

    @Synchronized
    fun whileRunning(action: () -> Unit) {
        if (running) action()
    }

    /** Replacement/explicit release and command launch share the same gate. */
    @Synchronized
    fun beginPause(launch: () -> AudioPauseCommand?): AudioPauseCommand? {
        if (!running || pause != null) return null
        return launch()?.also { pause = it }
    }

    @Synchronized
    fun stop(stopReading: () -> Unit, cleanup: () -> Unit) {
        if (!running) return
        running = false
        try {
            stopReading()
        } finally {
            try {
                pause?.cancel()
            } finally {
                pause = null
                cleanup()
            }
        }
    }
}

/** A bounded discard loop: keep reading PCM while the pause command and the player's grace run. */
internal fun drainAfterAudioPause(
    command: AudioPauseCommand,
    running: () -> Boolean,
    now: () -> Long,
    read: () -> Int,
    idle: () -> Unit,
): AudioPauseDrainResult {
    val deadline = now() + PAUSE_COMMAND_MS
    var completedAt: Long? = null
    while (running()) {
        val time = now()
        val completed = completedAt
        if (completed == null) {
            if (command.exitCode() != null) {
                // Do not extend the total budget if the pump itself was scheduled late.
                completedAt = minOf(time, deadline)
                if (time - completedAt >= PAUSE_GRACE_MS) return AudioPauseDrainResult.COMPLETE
            } else if (time >= deadline) {
                return AudioPauseDrainResult.COMMAND_TIMEOUT
            }
        } else if (time - completed >= PAUSE_GRACE_MS) {
            return AudioPauseDrainResult.COMPLETE
        }
        val count = read()
        if (count < 0) return if (running()) AudioPauseDrainResult.READ_FAILED else AudioPauseDrainResult.STOPPED
        if (count == 0) idle()
    }
    return AudioPauseDrainResult.STOPPED
}

internal enum class AudioPauseDrainResult { COMPLETE, COMMAND_TIMEOUT, READ_FAILED, STOPPED }

private const val PAUSE_COMMAND_MS = 1_000L
private const val PAUSE_GRACE_MS = 1_000L
