//
//  ScreenCaptureService.kt — lecodes-plugins/screen-recorder
//
//  The foreground service the system wants to see before it lends the screen, and nothing more: the
//  recording is ScreenTake's. It runs from the user's consent to the recording's end.
//

package io.letary.lecodes.plugins.screenrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

class ScreenCaptureService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val ready = try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            else startForeground(NOTIFICATION, notification())
            true
        } catch (e: Exception) { false }   // (the app went to the background meanwhile)
        val then = waiting
        waiting = null
        if (!ready || then == null) stopSelf()
        then?.invoke(ready)
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val text = getString(R.string.lecodes_screen_recorder_notification)
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL, text, NotificationManager.IMPORTANCE_LOW))
            Notification.Builder(this, CHANNEL)
        } else @Suppress("DEPRECATION") Notification.Builder(this)
        return builder
            .setSmallIcon(R.drawable.lecodes_screen_recorder_ic_notification)
            .setContentTitle(applicationInfo.loadLabel(packageManager))
            .setContentText(text)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val NOTIFICATION = 0x5C4EE
        private const val CHANNEL = "lecodes-screen-recorder"

        /** Who waits for the service to be in the foreground. Main thread. */
        private var waiting: ((Boolean) -> Unit)? = null

        /** [then] hears, on the main thread, whether the service is in the foreground. */
        fun start(context: Context, then: (Boolean) -> Unit) {
            waiting = then
            val intent = Intent(context, ScreenCaptureService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
            } catch (e: Exception) {
                waiting = null
                then(false)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScreenCaptureService::class.java))
        }
    }
}
