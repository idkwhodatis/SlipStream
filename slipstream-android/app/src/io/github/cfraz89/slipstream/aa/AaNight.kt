package io.github.cfraz89.slipstream.aa

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.os.Handler

/** A vehicle reading belongs to the CarPlay connection, across Android Auto reconnects. */
internal object AaNight {
    private var overrideNight: Boolean? = null
    @Volatile private var active: Subscription? = null

    @Synchronized
    fun vehicle(night: Boolean?) {
        overrideNight = night
        active?.publish()
    }

    @Synchronized
    fun refresh() {
        active?.publish(force = true)
    }

    /** Each NIGHT request gets the current state, then just changes, off the main thread. */
    @Synchronized
    fun subscribe(context: Context, worker: Handler, emit: (Boolean) -> Unit): Runnable {
        active?.run()
        val app = context.applicationContext
        val subscription = Subscription(app, worker, emit)
        active = subscription
        app.registerComponentCallbacks(subscription)
        subscription.onConfigurationChanged(app.resources.configuration)
        return subscription
    }

    private class Subscription(
        private val app: Context,
        private val worker: Handler,
        private val emit: (Boolean) -> Unit,
    ) : ComponentCallbacks, Runnable {
        private var phoneNight = false
        private var last: Boolean? = null

        override fun onConfigurationChanged(newConfig: Configuration) {
            synchronized(AaNight) {
                if (active !== this) return
                phoneNight = (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
                publish()
            }
        }

        override fun onLowMemory() = Unit

        fun publish(force: Boolean = false) {
            val night = overrideNight ?: phoneNight
            if (!force && last == night) return
            last = night
            worker.post { if (active === this) emit(night) }
        }

        override fun run() {
            synchronized(AaNight) {
                if (active !== this) return
                active = null
                app.unregisterComponentCallbacks(this)
            }
        }
    }
}
