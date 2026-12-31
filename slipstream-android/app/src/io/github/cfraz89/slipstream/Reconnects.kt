package io.github.cfraz89.slipstream

import java.util.UUID

object Reconnects {
    private val screenDelays = listOf(5_000L, 12_000L, 24_000L)

    fun screenDelay(attempt: Int) = screenDelays.getOrNull(attempt)

    fun recoverScreen(name: String, streamed: Boolean, error: String?, requested: Boolean = false) =
        streamed && name.startsWith("AutoKit", ignoreCase = true) &&
            (requested || error == "Screen socket closed by accessory" || error == "Screen transmit stalled")

    /** Headset, A2DP sink and hands-free. */
    private val AUDIO = listOf("1108", "110b", "111e").map { UUID.fromString("0000$it-0000-1000-8000-00805f9b34fb") }

    /** Whether Android has a profile to link a device listing [services] by. */
    fun byAndroid(services: List<UUID>) = services.any { it in AUDIO }
}
