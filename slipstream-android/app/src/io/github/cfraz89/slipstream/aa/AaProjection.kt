package io.github.cfraz89.slipstream.aa

/** One open display. Socket retries share its geometry, a reopened display gets a new owner. */
internal class AaProjection(
    private val width: Int,
    private val height: Int,
    choice: AaResolution,
    density: Int,
    val controls: AaControls = AaControls.TOUCH,
) {
    val geometry = AaPicture.of(width, height, choice).let { AaGeometry(it, it.density(density)) }
    @Volatile var session: AaSession? = null
    private var cancelled = false

    fun needsResolution(choice: AaResolution) = geometry.picture != AaPicture.of(width, height, choice)

    /** Serialize publishing dial results with cancellation, without holding a lock during connect. */
    @Synchronized
    fun whileOpen(publish: () -> Unit): Boolean {
        if (cancelled) return false
        publish()
        return true
    }

    @Synchronized
    fun cancel() {
        cancelled = true
    }
}
