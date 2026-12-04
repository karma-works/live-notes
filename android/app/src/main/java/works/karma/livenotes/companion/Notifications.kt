package works.karma.livenotes.companion

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context

object Notifications {
    const val CHANNEL_RECORDING = "recording"
    const val CHANNEL_UPLOAD = "upload"
    const val ID_RECORDING = 1
    const val ID_UPLOAD = 2

    fun createChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_RECORDING, context.getString(R.string.channel_recording), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) },
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_UPLOAD, context.getString(R.string.channel_upload), NotificationManager.IMPORTANCE_MIN)
                .apply { setShowBadge(false) },
        )
    }
}
