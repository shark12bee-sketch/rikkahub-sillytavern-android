package me.rerere.rikkahub.listen

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import me.rerere.rikkahub.R
import org.koin.compose.koinInject

internal val LocalOpenListening = staticCompositionLocalOf<(() -> Unit)?> { null }

// Deliver once, only to a resumed chat. No replay on return or configuration changes.
internal class ReviewRouter {
    private var visible: Pair<ListenKey, () -> Unit>? = null
    fun attach(key: ListenKey, open: () -> Unit) { visible = key to open }
    fun detach(open: () -> Unit) { if (visible?.second === open) visible = null }
    fun show(key: ListenKey): Boolean {
        val target = visible?.takeIf { it.first == key } ?: return false
        target.second()
        return true
    }
}

@Composable
internal fun ListeningReviewHost(chat: String, role: String, open: () -> Unit, content: @Composable () -> Unit) {
    val session: ListenSession = koinInject()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latest by rememberUpdatedState(open)
    DisposableEffect(chat, role, lifecycle, session) {
        val router = session.brain.router
        val launch: () -> Unit = { latest() }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> router.attach(ListenKey(chat,role),launch)
                Lifecycle.Event.ON_PAUSE -> router.detach(launch)
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); router.detach(launch) }
    }
    CompositionLocalProvider(LocalOpenListening provides open, content = content)
}

internal fun notifyReview(app: Context, key: ListenKey) {
    val manager = app.getSystemService(NotificationManager::class.java) ?: return
    if (!manager.areNotificationsEnabled()) return
    val channel = "listen-review"
    val id = key.hashCode()
    runCatching {
        manager.createNotificationChannel(NotificationChannel(channel,"一起听检阅",NotificationManager.IMPORTANCE_DEFAULT))
        val note = Notification.Builder(app,channel).setSmallIcon(R.drawable.ic_stat_rikkahub)
            .setContentTitle("一起听待检阅").setContentText("请在原对话中查看准备任务并确认。")
            .setAutoCancel(true)
        app.packageManager.getLaunchIntentForPackage(app.packageName)?.let {
            note.setContentIntent(PendingIntent.getActivity(app,id,it,PendingIntent.FLAG_IMMUTABLE))
        }
        manager.notify("listen-review",id,note.build())
    }
}
