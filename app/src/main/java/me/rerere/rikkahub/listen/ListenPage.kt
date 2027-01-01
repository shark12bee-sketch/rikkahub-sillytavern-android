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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.QRCode
import org.koin.compose.koinInject

private fun clock(t: Long) = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(t))
private fun duration(ms: Long?) = if (ms == null) "--:--" else "%d:%02d".format(ms / 60000, ms / 1000 % 60)
private enum class Panel(val title: String) { Home("一起听"), Context("一起听设置"), Settings("陪听账号"), Logs("连接详情"), History("一起听历史") }

@Composable
internal fun ListenPage(conversation: String, assistant: String, close: () -> Unit) {
    val session: ListenSession = koinInject()
    val state by session.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val owner = state.binding
    val mine = owner == null || (owner.conversation == conversation && owner.assistant == assistant)
    val target = state.room
    val key = remember(conversation, assistant) { ListenKey(conversation, assistant) }
    val review by session.brain.review.collectAsStateWithLifecycle()
    var importing by remember { mutableStateOf<String?>(null) }
    val lrc = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        importing?.let { if (uri != null) session.importLyrics(it, uri) }
        importing = null
    }
    LaunchedEffect(key, owner) { if (owner == null) session.brain.open(key) }
    var panel by remember(conversation, assistant) { mutableStateOf(Panel.Home) }
    var more by remember { mutableStateOf(false) }
    var endLocal by remember(owner) { mutableStateOf(false) }
    var confirm by remember(owner, target?.id, target?.chat) { mutableStateOf(false) }
    var denied by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        denied = !it
        session.start(conversation, assistant)
    }
    LaunchedEffect(session) { session.restore() }
    DisposableEffect(session) { onDispose { session.cancelScan() } }
    val back: () -> Unit = {
        if (panel == Panel.Home) close() else {
            session.cancelScan()
            panel = Panel.Home
        }
    }
    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val colors = MaterialTheme.colorScheme
        val reviewing = (owner == null && panel == Panel.Home) || panel == Panel.Context
        val background = if (reviewing) lerp(colors.surface, Color(0xff499de6),
            if (colors.surface.luminance() > .5f) .09f else .05f) else colors.surface
        Scaffold(
            containerColor = background,
            modifier = Modifier.fillMaxSize().imePadding(),
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = background),
                    title = { Text(panel.title, style = MaterialTheme.typography.titleLarge) },
                    navigationIcon = { IconButton(onClick = back) { Icon(if (panel == Panel.Context) HugeIcons.Cancel01 else HugeIcons.ArrowLeft01, "返回") } },
                    actions = {
                        if (mine && panel == Panel.Home) {
                            if ((owner == null || state.paused) && review?.key == key) {
                                TextButton({ panel = Panel.Context }, enabled = review?.busy != true && !state.resuming,
                                    colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurface)) {
                                    Icon(HugeIcons.Settings02, null, Modifier.size(21.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("设置")
                                }
                            } else IconButton({ panel = Panel.Settings }) { Icon(HugeIcons.Settings02, "账号设置") }
                            Box {
                                IconButton(onClick = { more = true }) { Icon(HugeIcons.MoreVertical, "更多操作") }
                                DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                                    DropdownMenuItem({ Text("一起听历史") }, { more = false; panel = Panel.History })
                                    DropdownMenuItem({ Text("连接详情与日志") }, { more = false; panel = Panel.Logs })
                                    state.playback?.let { track ->
                                        DropdownMenuItem({ Text("导入这首歌的 LRC") }, {
                                            more = false
                                            importing = track.song
                                            lrc.launch(arrayOf("*/*"))
                                        })
                                    }
                                    if (target?.canChat == true) DropdownMenuItem({ Text("重新连接聊天室") },
                                        { more = false; session.reconnect() })
                                    if (target != null || state.pendingRoom != null)
                                        DropdownMenuItem({ Text("结束本次一起听") }, { more = false; endLocal = true })
                                    else if (owner != null) DropdownMenuItem({ Text("取消监听邀请") }, { more = false; session.stop() })
                                    if (target != null) DropdownMenuItem({ Text("退出房间") }, { more = false; confirm = true })
                                }
                            }
                        }
                    }
                )
            }
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).padding(horizontal = 16.dp)) {
                when {
                    !mine -> Text("另一个对话正在一起听，请回到原对话操作。")
                    panel == Panel.History -> ListeningHistory(session.brain, key)
                    panel == Panel.Logs -> Diagnostics(state, session)
                    panel == Panel.Settings -> AccountSettings(state, session)
                    panel == Panel.Context && state.paused && review?.key == key ->
                        Preparation(session, requireNotNull(review), state, true, back = back, cancel = back, start = {})
                    target != null && owner != null -> RoomView(state, target, owner, session)
                    state.pendingRoom != null -> {
                        Text("原房间待验证", style = MaterialTheme.typography.titleMedium)
                        Text(state.status)
                        Button(session::resume, enabled = !state.resuming && !state.stopping) {
                            Text(if (state.resuming) "正在验证…" else "恢复监听")
                        }
                    }
                    owner == null && (state.account != null || panel == Panel.Context || review?.pending == true) -> {
                        val r = review
                        if (r == null || r.key != key) {
                            Text("无法读取当前对话，或其他对话正在准备。")
                            TextButton({ session.brain.open(key) }) { Text("重新读取") }
                        } else Preparation(session, r, state, panel == Panel.Context, back = back,
                            cancel = { session.brain.cancel(); close() }) {
                            panel = Panel.Home
                            if (Build.VERSION.SDK_INT >= 33 &&
                                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                            ) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            else session.start(conversation, assistant)
                        }
                    }
                    else -> Lobby(state, session, denied)
                }
            }
        }
        if (mine && endLocal && owner != null) {
            AlertDialog(onDismissRequest = { endLocal = false }, title = { Text("结束本次一起听？") },
                text = { Text("将在华灯归档，并按设置处理离房总结。不会关闭网易云房间。") },
                confirmButton = { TextButton({ endLocal = false; session.stop() }) { Text("确认结束") } },
                dismissButton = { TextButton({ endLocal = false }) { Text("取消") } })
        }
        if (mine && confirm && owner != null && target != null) {
            AlertDialog(onDismissRequest = { confirm = false }, title = { Text("退出房间？") },
                text = { Text("可能结束双方的一起听。仅在华灯结束请选择「结束本次一起听」。") },
                confirmButton = { TextButton(onClick = { confirm = false; session.leave(owner, target) }) { Text("确认退出") } },
                dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } })
        }
    }
}

@Composable
private fun Portrait(name: String, url: String) {
    Surface(Modifier.size(40.dp), shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
        Box(contentAlignment = Alignment.Center) {
            if (name.isBlank()) Icon(HugeIcons.MusicNote03, null)
            else Text(name.take(name.offsetByCodePoints(0, 1)), style = MaterialTheme.typography.titleMedium)
            if (url.startsWith("https://")) AsyncImage(url, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}

@Composable
private fun AccountCard(s: ListenState) {
    val a = s.account
    CardGroup {
        item(leadingContent = { Portrait(a?.name.orEmpty(), a?.avatar.orEmpty()) },
            supportingContent = { Text(s.accountStatus) }) { Text(a?.name ?: "使用独立陪听账号") }
    }
}

@Composable
internal fun Login(s: ListenState, session: ListenSession, secondary: Boolean = false) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        s.qr?.let {
            QRCode(value = it, modifier = Modifier.size(220.dp), color = Color.Black, backgroundColor = Color.White)
            TextButton(onClick = session::cancelScan) { Text("取消扫码") }
        } ?: if (secondary) FilledTonalButton(onClick = session::login, enabled = !s.busy, modifier = Modifier.fillMaxWidth()) {
            Text(if (s.account == null) "扫码登录" else "重新扫码登录")
        } else Button(onClick = session::login, enabled = !s.busy, modifier = Modifier.fillMaxWidth()) {
            Text(if (s.account == null) "扫码登录" else "重新扫码登录")
        }
        if (!s.busy && s.account == null && s.accountStatus != "未登录")
            TextButton(onClick = session::restore) { Text("重试登录检查") }
    }
}

@Composable
private fun AccountSettings(s: ListenState, session: ListenSession) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        AccountCard(s)
        s.account?.let { Text("陪听 UID  ${it.uid}") }
        if (s.binding == null) {
            Login(s, session)
            if (s.account != null || s.accountStatus != "未登录")
                TextButton(onClick = session::logout, enabled = !s.busy) { Text("退出本机登录") }
        } else Text("监听期间已绑定当前账号。结束后可更换账号。")
    }
}

@Composable
private fun Lobby(s: ListenState, session: ListenSession, denied: Boolean) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        AccountCard(s)
        if (s.account == null) {
            Login(s, session)
            return@Column
        }
        if (s.binding != null) {
            Text(s.status, style = MaterialTheme.typography.titleMedium)
            Text("UID ${s.peer} · " + if (s.autoAccept) "自动接受" else "手动确认")
            if (denied) Text("通知未授权，可在此页取消监听邀请。")
            s.invite?.let { invite ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { session.respond(invite, true) }) { Text("接受邀请") }
                    TextButton(onClick = { session.respond(invite, false) }) { Text("忽略") }
                }
            }
            FilledTonalButton(session::stop, Modifier.fillMaxWidth(), enabled = !s.stopping) { Text("取消监听邀请") }
        }
    }
}

@Composable
private fun Song(p: Playback?) {
    if (p == null) return
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.size(78.dp).clip(MaterialTheme.shapes.large), contentAlignment = Alignment.Center) {
                Icon(HugeIcons.MusicNote03, null, Modifier.size(32.dp))
                if (p.cover.startsWith("https://")) AsyncImage(p.cover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(p.name.ifBlank { "歌名不可用" }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium)
                Text(p.artist.ifBlank { "歌手不可用" }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (p.progress != null && p.duration != null && p.duration > 0) {
                    LinearProgressIndicator({ (p.progress.toFloat() / p.duration).coerceIn(0f, 1f) },
                        Modifier.fillMaxWidth().padding(vertical = 4.dp))
                }
                val label = when (p.status.uppercase()) {
                    "PLAY", "PLAYING" -> "正在播放"
                    "PAUSE", "PAUSED" -> "已暂停"
                    else -> "状态未知"
                }
                Text("$label  ${duration(p.progress)} / ${duration(p.duration)}", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
internal fun ColumnScope.RoomView(s: ListenState, room: Room, owner: Binding, session: ListenSession) {
    val list = rememberLazyListState()
    val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    if (!keyboard) {
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            room.members.sortedBy { it.uid == owner.uid }.forEachIndexed { index, person ->
                val self = person.uid == owner.uid
                val name = person.name.ifBlank { if (self) s.account?.name.orEmpty() else person.uid }
                if (index == 1) Icon(HugeIcons.MusicNote03, null, tint = MaterialTheme.colorScheme.primary)
                Portrait(name, person.avatar.ifBlank { if (self) s.account?.avatar.orEmpty() else "" })
                Text(name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        s.playback?.let { track ->
            val ms by produceState(track.position(android.os.SystemClock.elapsedRealtime()), track) {
                do {
                    value = track.position(android.os.SystemClock.elapsedRealtime())
                    if (!track.playing || value == null || value == track.duration) break
                    kotlinx.coroutines.delay(500)
                } while (true)
            }
            Song(track.copy(progress = ms))
            if (s.lyrics.isNotEmpty()) {
                var expanded by remember(track.song) { mutableStateOf(false) }
                val line = s.lyrics.around(ms, 0, 0).firstOrNull()
                TextButton({ expanded = !expanded }, Modifier.fillMaxWidth()) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        if (line == null) Text("歌词 · 等待时间轴")
                        else if (!expanded) Text(line.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        else s.lyrics.around(ms, 1, 1).forEach {
                            Text(it.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                color = if (it == line) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
    if (s.reception == Reception.Retry && room.canChat) {
        TextButton(session::reconnect, Modifier.align(Alignment.CenterHorizontally)) { Text("气泡连接失败 · 重试") }
    } else {
        Text(when {
            !room.canChat -> "气泡暂不可用"
            s.connected -> "气泡已连接"
            else -> "气泡连接中"
        }, Modifier.align(Alignment.CenterHorizontally).padding(vertical = 8.dp),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    val messages = s.bubbles.asReversed()
    LaunchedEffect(messages.firstOrNull()?.id) {
        if (messages.isNotEmpty() && (list.firstVisibleItemIndex <= 1 || messages.first().delivery == Delivery.Pending))
            list.scrollToItem(0)
    }
    LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list, reverseLayout = true,
        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.Bottom)) {
        items(messages, key = { it.sender + ":" + it.id }) { msg ->
            val own = msg.sender == owner.uid
            Column(Modifier.fillMaxWidth(), horizontalAlignment = if (own) Alignment.End else Alignment.Start) {
                Text((if (!own && msg.sender != owner.peer) "未核对身份 · " else "") + clock(msg.time) + when (msg.delivery) {
                    Delivery.Pending -> " · 发送中"
                    Delivery.Failed -> " · 未确认"
                    Delivery.Sent -> if (msg.remote) " · 已发送" else " · 接口已确认"
                    Delivery.Received -> ""
                }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Surface(Modifier.widthIn(max = 288.dp), shape = MaterialTheme.shapes.large,
                    color = if (own) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Text(msg.text, Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
                }
            }
        }
    }
    if (s.paused) Text(s.status, style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    FilledTonalButton({ if (s.paused) session.resume() else session.pause() },
        Modifier.fillMaxWidth().padding(vertical = 8.dp), enabled = !s.stopping && !s.resuming) {
        Text(when {
            s.resuming -> "正在验证原房间…"
            s.paused -> "恢复监听"
            else -> "暂停监听"
        })
    }
}

@Composable
private fun Diagnostics(s: ListenState, session: ListenSession) {
    val request by session.brain.lastRequest.collectAsStateWithLifecycle()
    var preview by remember { mutableStateOf(false) }
    val stats by session.brain.stats.collectAsStateWithLifecycle()
    Text("本次模型请求 ${stats.requests} 次 · 用量 ${stats.tokens ?: "未报告"}")
    val context = LocalContext.current
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(s.status, style = MaterialTheme.typography.titleMedium)
        request?.let { req ->
            TextButton({ preview = !preview }) { Text(if (preview) "收起请求" else "查看最近一次弹幕请求") }
            if (preview) Text(remember(req) { req.preview() }, style = MaterialTheme.typography.bodySmall)
        }
        s.playback?.let { Text("歌曲 ID ${it.song.ifBlank { "不可用" }} · 更新于 ${clock(it.updated)}") }
        Row {
            TextButton(onClick = {
                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                    ClipData.newPlainText("一起听日志", s.logs.joinToString("\n")))
            }) { Text("复制日志") }
            TextButton(onClick = session::clearLogs) { Text("清空") }
        }
        Text(s.logs.asReversed().joinToString("\n"), style = MaterialTheme.typography.bodySmall)
    }
}
