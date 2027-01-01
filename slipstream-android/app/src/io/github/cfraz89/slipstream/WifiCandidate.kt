package io.github.cfraz89.slipstream

/** Callback properties must belong to the most recently available network, not a synchronous lookup. */
internal class WifiCandidate<N : Any, C : Any, L : Any> {
    data class Snapshot<N, C, L>(val network: N, val caps: C, val link: L, val generation: Long)
    private var network: N? = null
    private var caps: C? = null
    private var link: L? = null
    private var generation = 0L

    fun available(next: N) {
        network = next
        caps = null
        link = null
        generation++
    }

    fun capabilities(owner: N, value: C) {
        if (network == owner) caps = value
    }

    fun link(owner: N, value: L) {
        if (network == owner) link = value
    }

    fun lost(owner: N) {
        if (network != owner) return
        network = null
        caps = null
        link = null
        generation++
    }

    /** The latest snapshot is usable only if the asynchronous proof is for this generation and network. */
    fun verified(proof: Snapshot<N, C, L>, matches: (N) -> Boolean): Snapshot<N, C, L>? =
        ready()?.takeIf { it.generation == proof.generation && it.network == proof.network && matches(it.network) }

    fun ready(): Snapshot<N, C, L>? {
        return Snapshot(network ?: return null, caps ?: return null, link ?: return null, generation)
    }
}

/** Hidden SSID is acceptable only where the request/specifier or shell independently proves identity. */
internal fun wifiSsidMatches(reported: String?, expected: String): Boolean =
    reported == null || reported == "<unknown ssid>" || reported == "\"$expected\""

/** An invalid Network must never be reported as a successful join. */
internal fun <N> bindVerified(network: N, bind: (N) -> Boolean, bound: () -> N?): Boolean =
    bind(network) && bound() == network
