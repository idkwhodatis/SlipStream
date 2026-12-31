package io.github.cfraz89.slipstream.aa

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.cfraz89.slipstream.Profiles
import io.github.cfraz89.slipstream.R
import io.github.cfraz89.slipstream.SlipstreamService

/** Started by the visible settings screen, never by a connection or a remote request. */
class AssistantMicService : Service() {
    companion object {
        private const val ID = 17452
        private const val STOP = "stop_mic"
        var enabled by mutableStateOf(false)
            private set
    }

    private var microphone: AaMicrophone? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val address = intent?.getStringExtra("device")
        val owner = AndroidAuto.session?.takeIf { it.handshook }?.microphone
        try {
            check(owner != null && address != null && address.equals(Profiles.activeDeviceAddress(), ignoreCase = true))
            check(checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            val stop = PendingIntent.getService(
                this, 0, Intent(this, AssistantMicService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE,
            )
            val notice = Notification.Builder(this, SlipstreamService.CHANNEL)
                .setSmallIcon(R.drawable.ic_sl_notify)
                .setContentTitle("Android Auto voice input enabled")
                .setContentText("Phone mic available after pressing Voice")
                .addAction(Notification.Action.Builder(null, "Disable", stop).build())
                .setOngoing(true).build()
            startForeground(ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            if (microphone !== owner) microphone?.disable(this)
            check(owner.enable(this))
            microphone = owner
            enabled = true
        } catch (e: RuntimeException) {
            AaLog.e("Could not enable voice input", e)
            Toast.makeText(this, "Open settings while connected to Android Auto and try again", Toast.LENGTH_LONG).show()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        microphone?.disable(this)
        enabled = false
        super.onDestroy()
    }
}
