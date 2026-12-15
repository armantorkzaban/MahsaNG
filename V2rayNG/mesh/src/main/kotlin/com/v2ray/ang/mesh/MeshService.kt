package com.v2ray.ang.mesh

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * Keeps the app alive while a nearby feature runs (sharing, joined, or relaying), and shows
 * that it is running. It holds no logic; [MeshController] does the work.
 */
class MeshService : Service() {

    companion object {
        private const val CHANNEL_ID = "mesh_nearby"
        private const val NOTIFICATION_ID = 7301
        private const val ACTION_STOP_ALL = "com.v2ray.ang.mesh.STOP_ALL"

        /** Small icon for the notification; the app sets its own. */
        var notificationIcon: Int = android.R.drawable.stat_sys_data_bluetooth

        /** Screen opened by tapping the notification; the app sets it. */
        var openActivity: Class<*>? = null

        private var running = false

        internal fun sync(context: Context, state: MeshController.State) {
            try {
                if (state.anyActive && !running) {
                    val i = Intent(context, MeshService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i) else context.startService(i)
                } else if (state.anyActive && running) {
                    context.startService(Intent(context, MeshService::class.java)) // refresh text
                } else if (!state.anyActive && running) {
                    context.stopService(Intent(context, MeshService::class.java))
                }
            } catch (e: Exception) {
                // Background start limits: the screen that changed state is in front, so the next change retries.
                android.util.Log.w("MeshService", "sync failed: ${e.javaClass.simpleName}")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_ALL) {
            MeshController.stopAll()
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        val n = buildNotification(MeshController.state)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
        if (!MeshController.state.anyActive) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    private fun buildNotification(s: MeshController.State): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.mesh_notification_channel), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val parts = mutableListOf<String>()
        if (s.sharing != null || s.shareStarting) parts.add(getString(R.string.mesh_notification_sharing))
        if (s.connectedTo != null) parts.add(getString(R.string.mesh_notification_joined))
        if (s.relayOn) parts.add(getString(R.string.mesh_notification_relay))

        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        val stop = PendingIntent.getService(this, 1, Intent(this, MeshService::class.java).setAction(ACTION_STOP_ALL), flags)
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(notificationIcon)
            .setContentTitle(getString(R.string.mesh_notification_title))
            .setContentText(parts.joinToString(" · "))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, getString(R.string.mesh_notification_stop), stop)
        openActivity?.let {
            b.setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, it), flags))
        }
        return b.build()
    }
}
