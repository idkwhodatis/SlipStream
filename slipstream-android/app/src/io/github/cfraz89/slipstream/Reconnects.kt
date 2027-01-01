package io.github.cfraz89.slipstream

import java.util.UUID

object Reconnects {
    private val screenDelays = listOf(5_000L, 12_000L, 24_000L)

    fun screenDelay(attempt: Int) = screenDelays.getOrNull(attempt)

    fun recoverScreen(name: String, streamed: Boolean, error: String?, requested: Boolean = false) =
        streamed && name.startsWith("AutoKit", ignoreCase = true) &&
            (requested || error == "Screen socket closed by accessory" || error == "Screen transmit stalled" || error == "Receiver repeatedly requests keyframes")

    enum class RetryAction { WAIT, RESET, DIAL, EXHAUSTED }

    /** A reset or an occupied RFCOMM slot is not an attempted handshake. */
    data class ScreenRetry(val startedAt: Long, val attempts: Int = 0, val cycled: Boolean = false) {
        fun action(now: Long, busy: Boolean, linked: Boolean): RetryAction = when {
            now - startedAt >= 120_000L -> RetryAction.EXHAUSTED
            busy -> RetryAction.WAIT
            screenDelay(attempts) == null -> RetryAction.EXHAUSTED
            attempts == 1 && linked && !cycled -> RetryAction.RESET
            else -> RetryAction.DIAL
        }

        fun dialStarted() = copy(attempts = attempts + 1)
        fun resetStarted() = copy(cycled = true)
    }

    /** Headset, A2DP sink and hands-free. */
    private val AUDIO = listOf("1108", "110b", "111e").map { UUID.fromString("0000$it-0000-1000-8000-00805f9b34fb") }

    /** Whether Android has a profile to link a device listing [services] by. */
    fun byAndroid(services: List<UUID>) = services.any { it in AUDIO }
}
