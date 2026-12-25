package org.ts6native.app.core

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
import org.ts6native.app.R
import org.ts6native.app.ui.MainActivity

/**
 * 前台保活服务：在锁屏/后台维持 TS6 语音连接，并在通知栏实时显示当前服务器与谁在说话。
 */
class Ts6SessionService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: getString(R.string.app_name)
        val status = intent?.getStringExtra(EXTRA_STATUS) ?: "已连接到 TeamSpeak"
        val notification = buildNotification(this, title, status)

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
        }.onFailure { err ->
            DiagLog.error("Service", "启动前台服务失败（不影响前台通话）", err)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        DiagLog.info("Service", "任务被划掉，主动同步登出以释放服务器身份")
        RealTsClient.currentInstance?.disconnectBlocking(2_000L)
        WidgetState.connected = false
        Ts6WidgetProvider.refreshAll(this)
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    companion object {
        const val CHANNEL_ID = "ts6_session"
        const val NOTIF_ID = 6001
        const val EXTRA_TITLE = "title"
        const val EXTRA_STATUS = "status"

        fun updateNotification(context: Context, title: String, status: String) {
            runCatching {
                ensureChannel(context)
                val mgr = context.getSystemService(NotificationManager::class.java)
                mgr.notify(NOTIF_ID, buildNotification(context, title, status))
            }
        }

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val mgr = context.getSystemService(NotificationManager::class.java)
                if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { setShowBadge(false) }
                mgr.createNotificationChannel(channel)
            }
        }

        private fun buildNotification(context: Context, title: String, status: String): Notification {
            val open = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle(title)
                .setContentText(status)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .build()
        }
    }
}
