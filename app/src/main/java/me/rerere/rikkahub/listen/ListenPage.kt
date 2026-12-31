package me.rerere.rikkahub.listen

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.QRCode
import org.koin.compose.koinInject

private fun clock(t: Long) = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(t))
private fun duration(ms: Long?) = if (ms == null) "不可用" else "%d:%02d".format(ms / 60000, ms / 1000 % 60)

@Composable
internal fun ListenPage(conversation: String, assistant: String, close: () -> Unit) {
    val session: ListenSession = koinInject()
    val state by session.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val owner = state.binding
    val active = owner != null
    val mine = owner == null || (owner.conversation == conversation && owner.assistant == assistant)
    val self = state.account
    var draft by remember(owner, state.room?.id) { mutableStateOf("") }
    var confirmExit by remember(owner, state.room?.id, state.room?.chat) { mutableStateOf(false) }
    var logsOpen by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notice = if (it) "" else "通知未授权，可在此页停止监听"
        session.start(conversation, assistant)
    }
    LaunchedEffect(session) { session.restore() }
    DisposableEffect(session) { onDispose { session.cancelScan() } }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("网易云一起听", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = close) { Text("返回") }
                }
                if (!mine) {
                    Text("另一个对话正在一起听。请回到原对话操作，或从通知停止监听。")
                    return@Column
                }
                val target = state.room
                if (confirmExit && owner != null && target != null) {
                    AlertDialog(
                        onDismissRequest = { confirmExit = false },
                        title = { Text("退出一起听房间？") },
                        text = { Text("此操作可能结束双方的一起听。若只想停止华灯接收消息，请取消并选择「停止监听」。") },
                        confirmButton = {
                            TextButton(onClick = { confirmExit = false; session.leave(owner, target) }) { Text("确认退出") }
                        },
                        dismissButton = { TextButton(onClick = { confirmExit = false }) { Text("取消") } }
                    )
                }
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        CardGroup(title = { Text("陪听账号") }) {
                            item(
                                leadingContent = {
                                    if (self != null) AsyncImage(self.avatar, "头像", Modifier.size(44.dp).clip(CircleShape))
                                },
                                supportingContent = { Text(self?.let { "UID " + it.uid } ?: "请使用独立账号登录") }
                            ) { Text(listOfNotNull(self?.name, state.accountStatus).joinToString(" · ")) }
                            formItem {
                                state.qr?.let {
                                    QRCode(value = it, modifier = Modifier.size(210.dp).align(Alignment.CenterHorizontally),
                                        color = Color.Black, backgroundColor = Color.White)
                                }
                                if (!active) Row {
                                    TextButton(onClick = session::login, enabled = !state.busy) {
                                        Text(if (self == null) "扫码登录" else "重新登录")
                                    }
                                    if (state.qr != null) TextButton(onClick = session::cancelScan) { Text("取消扫码") }
                                    if (!state.busy && self == null && state.accountStatus != "未登录") TextButton(onClick = session::restore) { Text("重试登录检查") }
                                    if (!state.busy && state.accountStatus != "未登录") TextButton(onClick = session::logout) { Text("退出登录") }
                                }
                                OutlinedTextField(state.peer, session::setPeer, enabled = !active && !state.busy,
                                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                                    label = { Text("仅接受这个网易云 UID 的邀请") })
                            }
                        }
                    }
                    item {
                        CardGroup(title = { Text("一起听房间") }) {
                            formItem(headlineContent = { Text(state.status) }) {
                                if (notice.isNotEmpty()) Text(notice)
                                state.room?.let { room ->
                                    Text(room.members.joinToString("  ·  ") { it.name.ifBlank { it.uid } })
                                    Text(when {
                                        state.connected -> "气泡接收已连接"
                                        room.canChat -> "气泡接收未连接，发送前会重新核对房间"
                                        else -> "气泡暂不可用"
                                    })
                                }
                                state.invite?.let { invite ->
                                    Text("收到来自 " + state.peer + " 的一起听邀请")
                                    Row {
                                        Button(onClick = { session.respond(invite, true) }) { Text("接受邀请") }
                                        TextButton(onClick = { session.respond(invite, false) }) { Text("忽略") }
                                    }
                                }
                                if (active) {
                                    Row {
                                        FilledTonalButton(onClick = session::stop, enabled = !state.stopping) {
                                            Text("停止监听")
                                        }
                                        if (target != null) TextButton(onClick = { confirmExit = true }, enabled = !state.stopping) {
                                            Text("退出房间")
                                        }
                                    }
                                } else {
                                    Button(enabled = self != null && !state.busy && self.uid != state.peer &&
                                        (state.peer.toLongOrNull() ?: 0) > 0, onClick = {
                                        if (Build.VERSION.SDK_INT >= 33 &&
                                            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                                        ) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                        else session.start(conversation, assistant)
                                    }) { Text("开始监听邀请") }
                                }
                            }
                        }
                    }
                    item {
                        val p = state.playback
                        CardGroup(title = { Text("当前播放 · 房间最近同步值") }) {
                            formItem(headlineContent = { Text(p?.name?.ifBlank { "歌名不可用" } ?: "暂无播放信息") }) {
                                if (p != null) {
                                    Text(p.artist.ifBlank { "歌手不可用" } + " · ID " + p.song.ifBlank { "不可用" })
                                    Text(when (p.status.uppercase()) {
                                        "PLAY", "PLAYING" -> "播放中"
                                        "PAUSE", "PAUSED" -> "已暂停"
                                        else -> "状态不可用"
                                    } + "  " + duration(p.progress) + " / " + duration(p.duration))
                                    Text("更新于 " + clock(p.updated), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                    item {
                        Text("房间气泡", style = MaterialTheme.typography.titleMedium)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(draft, { if (it.length <= ListenConfig.maxText) draft = it }, Modifier.weight(1f),
                                placeholder = { Text("手动发送到网易云") }, maxLines = 3)
                            TextButton(enabled = target?.canChat == true && !state.stopping && draft.isNotBlank() &&
                                state.bubbles.none { it.delivery == Delivery.Pending },
                                onClick = { if (session.send(draft, owner, target)) draft = "" }) { Text("发送") }
                        }
                    }
                    item {
                        Row {
                            TextButton(onClick = { logsOpen = !logsOpen }) { Text(if (logsOpen) "收起日志" else "调试日志") }
                            TextButton(onClick = {
                                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                                    ClipData.newPlainText("一起听日志", state.logs.joinToString("\n")))
                            }) { Text("复制日志") }
                            TextButton(onClick = session::clearLogs) { Text("清空") }
                        }
                        if (logsOpen) Text(state.logs.asReversed().joinToString("\n"), style = MaterialTheme.typography.bodySmall)
                        if (state.bubbles.isEmpty()) Text("暂无气泡")
                    }
                    val messages = state.bubbles.asReversed()
                    items(messages.size) { index ->
                        val msg = messages[index]
                        val own = msg.sender == self?.uid
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = if (own) Alignment.End else Alignment.Start) {
                            val speaker = when (msg.sender) {
                                self?.uid -> "陪听账号"
                                owner?.peer -> "对方"
                                else -> "未核对身份"
                            }
                            Text(speaker + " · " + clock(msg.time) + when (msg.delivery) {
                                Delivery.Pending -> " · 发送中"
                                Delivery.Failed -> " · 失败或未确认"
                                Delivery.Sent -> if (msg.remote) " · 已发送" else " · 发送接口已确认"
                                Delivery.Received -> ""
                            }, style = MaterialTheme.typography.labelSmall)
                            Surface(shape = MaterialTheme.shapes.large, color = if (own) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceContainerHigh) { Text(msg.text, Modifier.padding(12.dp)) }
                        }
                    }
                }
            }
        }
    }
}
