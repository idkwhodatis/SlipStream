package io.github.cfraz89.slipstream

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** The command must not be waited on by the PCM pump. */
internal interface AudioPauseCommand {
    /** Null while the process is still running or being prepared. */
    fun exitCode(): Int?
    val skipped: Boolean get() = false
    fun cancel()
}

/** A command created without side effects; dispatch sends a short single-use permit. */
internal interface PreparedAudioPauseCommand : AudioPauseCommand {
    fun dispatch()
}

/** One asynchronous pause attempt, with a deadline anchored to the broken pipe. */
internal class AudioPauseAttempt(val startedAt: Long) : AudioPauseCommand {
    private val deadline = startedAt + PAUSE_COMMAND_MS
    private var retired = false
    private var preparing = false
    private var command: AudioPauseCommand? = null
    private var noCommand = false

    /** A late playback query must not authorize a new shell command. */
    @Synchronized
    private fun allowed(now: Long) = !retired && !noCommand && now < deadline

    @Synchronized
    private fun beginPreparation(now: Long): Boolean {
        if (preparing || !allowed(now)) return false
        preparing = true
        return true
    }

    /** Both Binder query and OS process creation can block. Neither runs under any capture lock. */
    fun prepare(now: () -> Long, playing: () -> Boolean, launch: () -> PreparedAudioPauseCommand?): Boolean {
        if (!beginPreparation(now())) return false
        if (!playing()) {
            skip()
            return false
        }
        if (!allowed(now())) return false
        // Process creation is inert until dispatch: a stalled launcher cannot dispatch a
        // pause after retirement. Once the permit is sent, a Binder pause already issued
        // cannot be revoked, but retirement still kills the command before route handoff.
        val created = launch()
        if (created == null) {
            skip()
            return false
        }
        var accepted = false
        try {
            synchronized(this) {
                if (!allowed(now()) || noCommand) return false
                // Own the command before sending the permit: even if dispatch throws,
                // the permit may already have reached the subprocess. Keep ownership
                // through request failure until retirement cancels it before route cleanup.
                command = created
                accepted = true
                created.dispatch()
            }
        } finally {
            if (!accepted) created.cancel()
        }
        return true
    }

    @Synchronized
    fun skip() {
        if (!retired && command == null) noCommand = true
    }

    @get:Synchronized
    override val skipped: Boolean get() = noCommand

    override fun exitCode(): Int? = synchronized(this) { command }?.exitCode()

    /** Revoke immediately; a late worker cancels its own command, outside the gate. */
    @Synchronized
    fun retire(): AudioPauseCommand? {
        retired = true
        return command.also { command = null }
    }

    override fun cancel() { retire()?.cancel() }
}

/** Only one preparation may be blocked at a time; do not queue a stale pause for later playback. */
internal class AudioPauseWorker {
    private val busy = AtomicBoolean()

    fun start(action: () -> Unit): Boolean {
        if (!busy.compareAndSet(false, true)) return false
        try {
            thread(name = "slipstream-audio-pause", isDaemon = true) {
                try {
                    action()
                } finally {
                    busy.set(false)
                }
            }
        } catch (e: RuntimeException) {
            busy.set(false)
            throw e
        }
        return true
    }
}

/** A capture owns both its muted route and any pause attempt until it is retired. */
internal class AudioCaptureLifetime {
    @Volatile var running = true
        private set
    private var pause: AudioPauseAttempt? = null

    @Synchronized
    fun whileRunning(action: () -> Unit) {
        if (running) action()
    }

    /** Reserve an attempt without running the query or launch in this monitor. */
    @Synchronized
    fun beginPause(startedAt: Long): AudioPauseAttempt? {
        if (!running || pause != null) return null
        return AudioPauseAttempt(startedAt).also { pause = it }
    }

    @Synchronized
    fun stop(stopReading: () -> Unit, cleanup: () -> Unit) {
        if (!running) return
        // Retire the attempt before publishing the stopped lifetime. A dispatch
        // already admitted under its gate was still owned by the running capture.
        val command = pause?.retire()
        running = false
        pause = null
        try {
            stopReading()
        } finally {
            try {
                command?.cancel()
            } finally {
                cleanup()
            }
        }
    }
}

/** A bounded discard loop: read PCM during preparation, command execution, and pause grace. */
internal fun drainAfterAudioPause(
    command: AudioPauseCommand,
    running: () -> Boolean,
    now: () -> Long,
    read: () -> Int,
    idle: () -> Unit,
    startedAt: Long = now(),
): AudioPauseDrainResult {
    val deadline = startedAt + PAUSE_COMMAND_MS
    var completedAt: Long? = null
    while (running()) {
        val time = now()
        if (command.skipped) return AudioPauseDrainResult.SKIPPED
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

internal enum class AudioPauseDrainResult { COMPLETE, COMMAND_TIMEOUT, READ_FAILED, STOPPED, SKIPPED }

private const val PAUSE_COMMAND_MS = 1_000L
private const val PAUSE_GRACE_MS = 1_000L
