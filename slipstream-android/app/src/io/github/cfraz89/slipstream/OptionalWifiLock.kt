package io.github.cfraz89.slipstream

/** Framework power/multicast optimizations must not strand an otherwise valid network. */
internal fun <T> acquireOptionalWifiLock(
    name: String,
    create: () -> T,
    acquire: (T) -> Unit,
    release: (T) -> Unit,
    onError: (String, RuntimeException) -> Unit,
): T? {
    val lock = try {
        create()
    } catch (e: RuntimeException) {
        onError("$name create", e)
        return null
    }
    return try {
        acquire(lock)
        lock
    } catch (e: RuntimeException) {
        onError("$name acquire", e)
        releaseOptionalWifiLock(name, { release(lock) }, onError)
        null
    }
}

internal fun releaseOptionalWifiLock(
    name: String,
    release: () -> Unit,
    onError: (String, RuntimeException) -> Unit,
) {
    try {
        release()
    } catch (e: RuntimeException) {
        onError("$name release", e)
    }
}
