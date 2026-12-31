package me.rerere.rikkahub.listen

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import me.rerere.rikkahub.R
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class ListenService : Service(), KoinComponent {
    private val session: ListenSession by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val channelId = "listen-room"
    private val notificationId = 18352

    private fun notification(status: String): Notification {
        val stop = PendingIntent.getService(this, 0,
            Intent(this, ListenService::class.java).setAction("listen.STOP"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_stat_rikkahub)
            .setContentTitle("网易云一起听")
            .setContentText(status)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "停止监听", stop).build())
            .apply {
                packageManager.getLaunchIntentForPackage(packageName)?.let {
                    setContentIntent(PendingIntent.getActivity(this@ListenService, 0, it, PendingIntent.FLAG_IMMUTABLE))
                }
            }.build()
    }

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(NotificationChannel(channelId, "一起听", NotificationManager.IMPORTANCE_LOW))
        try {
            val note = notification("正在连接")
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(notificationId, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else startForeground(notificationId, note)
        } catch (_: Exception) {
            session.finish("前台服务启动失败")
            stopSelf()
            return
        }
        scope.launch {
            session.state.map { it.status }.distinctUntilChanged().collect {
                manager.notify(notificationId, notification(it))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "listen.STOP") {
            session.stop()
            stopSelf()
        } else session.runIn(scope) { stopSelf(startId) }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null
}
