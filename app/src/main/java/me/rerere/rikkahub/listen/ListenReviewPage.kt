package me.rerere.rikkahub.listen

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.data.datastore.Settings

import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.*
import me.rerere.rikkahub.data.model.Conversation

private val Ocean = Color(0xff00679a)
private val panelColor: Color
    @Composable get() = if (MaterialTheme.colorScheme.surface.luminance() > .5f) Color.White
        else MaterialTheme.colorScheme.surfaceContainerHigh

@Composable
private fun GroupTitle(name: String, hint: String = "") {
    Row(Modifier.fillMaxWidth().padding(start = 5.dp, top = 6.dp, end = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (hint.isNotEmpty()) Text(hint, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Group(body: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = panelColor) {
        Column(content = body)
    }
}

@Composable
private fun Section(
    name: String, icon: ImageVector = HugeIcons.File01, note: String = "", first: Boolean = false,
    open: Boolean? = null, toggle: (() -> Unit)? = null, body: @Composable () -> Unit,
) {
    var local by remember { mutableStateOf(false) }
    val expanded = open ?: local
    if (!first) HorizontalDivider(Modifier.padding(horizontal = 12.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .55f))
    Row(Modifier.fillMaxWidth().semantics { stateDescription = if (expanded) "已展开" else "已收起" }
        .clickable(role = Role.Button, onClickLabel = if (expanded) "收起" else "展开") {
            if (toggle != null) toggle() else local = !local
        }.heightIn(min = 54.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Icon(icon, null, Modifier.size(21.dp))
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
            if (note.isNotEmpty()) Caption(note)
        }
        val ink = MaterialTheme.colorScheme.onSurface
        Canvas(Modifier.size(16.dp)) {
            drawLine(ink, center.copy(x = 0f), center.copy(x = size.width), 1.6.dp.toPx())
            if (!expanded) drawLine(ink, center.copy(y = 0f), center.copy(y = size.height), 1.6.dp.toPx())
        }
    }
    if (expanded) Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) { body() }
}

@Composable
private fun Caption(value: String) {
    Text(value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Action(label: String, modifier: Modifier = Modifier, icon: ImageVector? = null,
    enabled: Boolean = true, accent: Boolean = false, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    FilledTonalButton(click, modifier, enabled = enabled, shape = RoundedCornerShape(10.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = if (accent) lerp(panelColor, Ocean, .16f) else colors.surfaceContainerHighest,
            contentColor = if (accent && panelColor.luminance() > .5f) Ocean else colors.onSurface),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)) {
        if (icon != null && androidx.compose.ui.platform.LocalDensity.current.fontScale <= 1.15f) {
            Icon(icon, null, Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
        }
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun Primary(label: String, modifier: Modifier, enabled: Boolean, click: () -> Unit) {
    Button(click, modifier.heightIn(min = 48.dp), enabled = enabled, shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Ocean, contentColor = Color.White)) {
        Text(label, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun PairHeader(r: Review, state: ListenState) {
    Surface(shape = RoundedCornerShape(16.dp), color = lerp(panelColor, Color(0xff519fd3), .23f)) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.size(86.dp, 66.dp)) {
                Canvas(Modifier.size(62.dp).align(Alignment.CenterEnd)) {
                    drawCircle(Color(0xff202731))
                    repeat(4) { drawCircle(Color(0xff434952), (18 + 3 * it).dp.toPx(), style = Stroke(1.dp.toPx())) }
                }
                Box(Modifier.size(66.dp).clip(RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
                    Surface(Modifier.fillMaxSize(), color = Ocean) {}
                    Icon(HugeIcons.MusicNote03, null, Modifier.size(32.dp), tint = Color.White)
                    val avatar = state.account?.avatar.orEmpty()
                    if (avatar.startsWith("https://")) AsyncImage(avatar, null, Modifier.fillMaxSize(),
                        contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("和${r.role.ifBlank { "当前角色" }}一起听", style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (r.title.isNotBlank()) Text(r.title, style = MaterialTheme.typography.bodySmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Caption(when {
                    state.account == null -> "请在设置中登录"
                    state.peer.isBlank() -> "请在设置中填写主账号 UID"
                    else -> "主账号  ***${state.peer.takeLast(4)}  ·  " + if (state.autoAccept) "自动接受邀请" else "手动确认邀请"
                })
            }
        }
    }
}

@Composable
private fun RequestPreview(previewRequest: suspend (Review, Boolean, String) -> String, r: Review, chat: Conversation, summary: Boolean,
    extra: String, model: String, range: String) {
    val result by produceState<String?>(null, r, chat, extra) {
        value = null
        delay(250)
        value = try { previewRequest(r, summary, extra) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { summaryFailure(e) }
    }
    val target = remember { BringIntoViewRequester() }
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(result != null) {
        if (result != null && !shown) {
            withFrameNanos { }
            target.bringIntoView()
            shown = true
        }
    }
    Surface(Modifier.bringIntoViewRequester(target), color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(10.dp)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Caption(model)
            Caption(range)
            HorizontalDivider()
            // Keep large histories scrollable without measuring them as one Text layout.
            val text = result
            if (text == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else {
                val parts = remember(text) { text.chunked(2048) }
                SelectionContainer {
                    androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                        items(parts.size) { Text(parts[it], style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        }
    }
}
@Composable
private fun Field(name: String, value: String, change: (String) -> Unit) {
    OutlinedTextField(value, change, Modifier.fillMaxWidth(), label = { Text(name) }, maxLines = 9)
}

@Composable
private fun NumberField(name: String, value: Int, range: IntRange, change: (Int) -> Unit) {
    var draft by remember { mutableStateOf(value.toString()) }
    val valid = draft.toIntOrNull()?.let { it in range } == true
    OutlinedTextField(draft, {
        draft = it
        it.toIntOrNull()?.takeIf { v -> v in range }?.let(change)
    }, Modifier.fillMaxWidth(), label = { Text(name) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), isError = !valid,
        supportingText = if (valid) null else {{ Text("范围 ${range.first}–${range.last}，当前采用 $value") }})
}

@Composable
private fun Toggle(name: String, on: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.weight(1f))
        Switch(on, change)
    }
}

@Composable
private fun Pick(name: String, value: String, options: Map<String, String>, change: (String) -> Unit) {
    var show by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ show = true }, Modifier.fillMaxWidth()) {
            Text("$name · ${options[value] ?: "已失效，请重选"}")
        }
        DropdownMenu(show, { show = false }) {
            options.forEach { (id, label) -> DropdownMenuItem({ Text(label) }, { change(id); show = false }) }
        }
    }
}

private fun choices(vararg keys: String) = keys.associateWith { it }
private fun Set<String>.with(id: String, checked: Boolean) = if (checked) this + id else this - id

@Composable
internal fun ColumnScope.Preparation(
    session: ListenSession, r: Review, state: ListenState, configurePage: Boolean,
    back: () -> Unit, cancel: () -> Unit, start: () -> Unit,
) {
    val brain = session.brain
    val s by brain.settings.collectAsStateWithLifecycle()
    val chat by remember(r.key) { brain.watch(r.key) }.collectAsStateWithLifecycle()
    if (!remember(chat, r.record.path) { chat.branch().extendsPath(r.record.path) } || chat.assistantId.toString() != r.key.role) {
        Text("对话分支或角色已变更，需重新检阅。")
        Action("重新载入") { brain.open(r.key, true) }
        return
    }
    ReviewContent(session, r, state, configurePage, s, chat, back, cancel, start) { draft, summary, extra ->
        brain.preview(draft, chat, summary, extra)
    }
}

@Composable
internal fun ColumnScope.ReviewContent(
    session: ListenSession, r: Review, state: ListenState, configurePage: Boolean,
    s: Settings, chat: Conversation, back: () -> Unit, cancel: () -> Unit, start: () -> Unit,
    previewRequest: suspend (Review, Boolean, String) -> String,
) {
    val brain = session.brain
    val rec = r.record
    val path = remember(chat) { chat.branch() }
    val models = remember(s.providers) {
        buildMap {
            put("", "跟随当前对话")
            s.providers.forEach { provider -> provider.models.forEach {
                put(it.id.toString(), provider.name + " / " + it.displayName.ifBlank { it.modelId })
            } }
        }
    }
    val plan = rec.plan
    var summary by remember(r.key, rec.summary) { mutableStateOf(rec.summary) }
    var saved by remember(r.key) { mutableStateOf(rec.summary) }
    var extra by remember(r.key) { mutableStateOf("") }
    val scroll = rememberScrollState()
    if (configurePage) {
        var p by remember(r.key) { mutableStateOf(plan) }
        var tool by remember(r.key) { mutableStateOf(r.tool) }
        var peer by remember(state.account?.uid) { mutableStateOf(state.peer) }
        var auto by remember(state.account?.uid) { mutableStateOf(state.autoAccept) }
        val validPeer = peer.validPeer(state.account?.uid)
        val valid = p.maxSeconds >= p.minSeconds && (p.summaryRange != "自定义楼层" || p.to >= p.from) &&
            (p.regex != "自定义" || listOf(p.strip, p.outputStrip).all { runCatching { Regex(it) }.isSuccess })
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            r.profile?.alternatives?.takeIf { it.isNotEmpty() }?.let { copies ->
                GroupTitle("恢复旧窗口配置")
                Caption("旧版没有单独记录保存时间。请选择要共享的配置后保存，原副本会保留。")
                Pick("旧窗口", copies.entries.firstOrNull { it.value == p }?.key.orEmpty(),
                    mapOf("" to "当前修改") + copies.keys.associateWith { it }) {
                    copies[it]?.let { old -> p = old }
                }
            }
            GroupTitle("角色与模型")
            Group {
                Section("角色工具", HugeIcons.Tools, "对${r.role.ifBlank { "当前助手" }}的所有对话生效", first = true) {
                    Toggle("允许角色创建准备任务", tool.enabled) { tool = tool.copy(enabled = it) }
                    Field("工具说明和调用条件", tool.description) { tool = tool.copy(description = it) }
                    Caption("调用后会在本轮回复结束时请求总结模型，开始监听仍需手动确认。")
                }
                RoleEditor(p, models) { p = it }
            }
            PlanEditor(p, s, models) { p = it }
            if (state.binding == null) {
                GroupTitle("网易云账号")
                Group {
                    Section("账号与邀请", HugeIcons.UserCircle, state.account?.name ?: "未登录", first = true) {
                        if (state.account != null) {
                            OutlinedTextField(peer, { input ->
                                if (input.length <= 20 && input.all { it in '0'..'9' } && input != peer) {
                                    peer = input
                                    auto = false
                                }
                            }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("主账号 UID") },
                                isError = peer.isNotEmpty() && !validPeer, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                            if (validPeer) Toggle("自动接受该账号的邀请", auto) { auto = it }
                            else Caption("请填写有效的主账号 UID，不能与陪听账号相同。")
                        }
                        Caption(state.accountStatus)
                        Login(state, session, secondary = true)
                        if (state.account != null) Action("退出登录", enabled = !state.busy) { session.logout() }
                    }
                }
            }
        }
        if (!valid) Text("请检查时间区间、楼层和正则表达式。", color = MaterialTheme.colorScheme.error)
        Primary("保存设置", Modifier.fillMaxWidth().padding(vertical = 8.dp),
            valid && !r.busy && !state.busy && (state.binding != null || state.account == null || peer.isEmpty() || validPeer)) {
            brain.save(r.copy(record = rec.copy(plan = p), tool = tool), explicit = true)
            if (state.binding == null && state.account != null && (peer != state.peer || auto != state.autoAccept))
                session.saveInvitation(peer, auto)
            back()
        }
        return
    }
    val visits by brain.visits.collectAsStateWithLifecycle()
    val pending = visits.firstOrNull { it.ended == null && it.role == r.key.role && it.chat == r.key.chat }
    if (pending != null) {
        var end by remember(pending.id) { mutableStateOf(false) }
        GroupTitle("上次一起听待恢复")
        Caption("保留了 ${pending.tracks.size} 首歌曲和 ${pending.lines.size} 条气泡。恢复时会重新核对账号和房间。")
        val same = pending.belongs(r.key,path)
        if (!same) Caption("请回到发起一起听的原对话分支。")
        if (state.account?.uid != pending.uid) Caption("请在设置中登录原陪听账号。")
        if (state.status != "未监听") Caption(state.status)
        Primary("恢复监听", Modifier.fillMaxWidth(), same && state.account?.uid == pending.uid && !state.busy) {
            session.restoreVisit(pending)
        }
        Action("结束一起听", enabled = same && state.account?.uid == pending.uid) { end = true }
        if (end) AlertDialog(onDismissRequest = { end = false }, title = { Text("结束一起听并退出网易云房间？") },
            confirmButton = { TextButton({ end = false; session.restoreVisit(pending, ending = true) }) { Text("确认结束") } },
            dismissButton = { TextButton({ end = false }) { Text("取消") } })
        return
    }
    val ready = state.account != null && state.peer.validPeer(state.account.uid) && !state.busy
    fun modelLabel(isSummary: Boolean) = runCatching {
        val m = plan.modelFor(s, chat, isSummary)
        m.displayName.ifBlank { m.modelId }
    }.getOrDefault("模型不可用")
    val range = when (plan.summaryRange) {
        "最近轮次" -> if (plan.summaryRounds == 0) "轮数不限" else "最近 ${plan.summaryRounds} 轮"
        "自定义楼层" -> "第 ${plan.from}–${plan.to} 层"
        else -> plan.summaryRange
    }
    val history = when {
        plan.rpMode == "不携带" -> "不携带"
        else -> listOfNotNull(plan.rpRounds.takeIf { it > 0 }?.let { "最近 $it 轮" },
            plan.rpTokens.takeIf { it > 0 }?.let { "$it tokens" }).joinToString(" · ").ifEmpty { "不限" }
    }
    var preview by remember(r.key) { mutableStateOf<Boolean?>(null) }
    val draft = r.copy(record = rec.copy(summary = summary))
    Column(Modifier.weight(1f).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PairHeader(r, state)
        if (r.profile?.let { it.savedAt == 0L && it.alternatives.isNotEmpty() } == true)
            Caption("检测到多份旧配置，无法确定最后保存时间。请打开设置选择并保存。")
        Group {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("剧情摘要", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Switch(plan.useSummary, {
                        brain.save(r.copy(record = rec.copy(plan = plan.copy(useSummary = it))))
                    }, enabled = !r.busy)
                }
                if (plan.useSummary) {
                    Caption("${modelLabel(true)}  ·  $range")
                    if (rec.summary.isNotBlank() && rec.summarySource.isNotEmpty()) Caption(rec.summarySource)
                    if (rec.summary.isNotBlank() && path != rec.summaryPath)
                        Caption("摘要对应第 ${rec.summaryPath.size} 条消息，对话已更新。")
                    OutlinedTextField(summary, { summary = it }, Modifier.fillMaxWidth(), enabled = !r.busy,
                        placeholder = { Text("填写或生成剧情摘要，留空跳过") },
                        shape = RoundedCornerShape(10.dp), minLines = 3, maxLines = 6,
                        textStyle = MaterialTheme.typography.bodyMedium,
                        colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Action("沿用上次", Modifier.weight(1.2f), HugeIcons.Copy01,
                            !r.busy && saved.isNotBlank()) { summary = saved }
                        Action("保存", Modifier.weight(.9f), HugeIcons.FloppyDisk, !r.busy) {
                            brain.save(draft, summary != rec.summary)
                            saved = summary
                        }
                        Action(if (summary.isBlank()) "生成总结" else "重新生成", Modifier.weight(1.2f),
                            HugeIcons.Refresh, !r.busy, accent = true) {
                            if (rec.summary.isNotBlank()) saved = rec.summary
                            preview = null
                            brain.generate(r, extra)
                        }
                    }
                }
                if (r.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (r.status.isNotEmpty()) Caption(r.status)
                r.failure?.let {
                    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(10.dp)) {
                        Text((if (rec.summary.isNotEmpty()) "总结失败，已保留旧摘要" else "总结失败") + "\n$it", Modifier.fillMaxWidth().padding(12.dp),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
                    }
                }
            }
        }
        GroupTitle("请求预览", "不调用模型")
        Group {
            Section("总结请求", first = true, open = preview == true,
                toggle = { preview = if (preview == true) null else true }) {
                Field("本次总结附加要求", extra) { extra = it }
                RequestPreview(previewRequest, r, chat, true, extra, "总结模型    ${modelLabel(true)}", range)
            }
            Section("入房请求", open = preview == false,
                toggle = { preview = if (preview == false) null else false }) {
                RequestPreview(previewRequest, draft, chat, false, "", "弹幕模型    " +
                    if (plan.ai) modelLabel(false) else "仅监听 · ${modelLabel(false)}",
                    "$history · 世界书 ${plan.books.size} 本 · 预设 ${plan.preset.ifBlank { "无" }}")
            }
        }
        if (plan.ai) Caption("已开启 AI 回复，入房后会自动发送通过校验的气泡。")
        Caption("结束后 · ${plan.exit.mode}")
        if (state.status != "未监听") Caption(state.status)
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Action("取消", Modifier.weight(1f).heightIn(min = 48.dp), click = cancel)
        Primary("确认并开始监听", Modifier.weight(2.35f), ready && !r.busy && r.profile?.let { it.savedAt == 0L && it.alternatives.isNotEmpty() } != true) {
            brain.save(draft, summary != rec.summary)
            brain.review.value?.takeIf { it.key == r.key }?.let { if (brain.approve(it)) start() }
        }
    }
}

@Composable
private fun RoleEditor(p: ListenPlan, models: Map<String, String>, set: (ListenPlan) -> Unit) {
    Section("模型与系统提示词", HugeIcons.AiBrain01) {
        Toggle("允许 AI 自动回复主账号气泡", p.ai) { set(p.copy(ai = it)) }
        Caption("开启后，所选内容和气泡将发送给指定模型，校验通过的回复会直接发到房间。")
        Pick("弹幕模型", p.model, models) { set(p.copy(model = it)) }
        Pick("总结模型", p.summaryModel, models) { set(p.copy(summaryModel = it)) }
        Field("一起听系统提示词", p.system) { set(p.copy(system = it)) }
        Action("恢复默认") { set(p.copy(system = DEFAULT_ROOM)) }
    }
    Section("角色卡与用户设定", HugeIcons.UserCircle) {
        Toggle("用自定义人设覆盖角色卡", p.replaceCard) { set(p.copy(replaceCard = it)) }
        if (!p.replaceCard) listOf("描述","性格","背景","示例").forEach { name ->
            Toggle(name, name in p.card) { set(p.copy(card = p.card.with(name, it))) }
        }
        Field("自定义人设或补充", p.extra) { set(p.copy(extra = it)) }
        Pick("用户设定", p.persona, choices("继承","关闭","自定义")) { set(p.copy(persona = it)) }
        if (p.persona == "自定义") Field("用户设定", p.user) { set(p.copy(user = it)) }
    }
}

@Composable
private fun PlanEditor(p: ListenPlan, s: Settings, models: Map<String, String>, set: (ListenPlan) -> Unit) {
    GroupTitle("上下文")
    Group {
        Section("预设与模式注入", HugeIcons.Layers01, first = true) {
            Pick("预设", p.preset, mapOf("" to "无") + s.huadengSettings.tavernPresets.keys.associateWith { it }) { set(p.copy(preset = it)) }
            s.modeInjections.forEach { mode ->
                val id = mode.id.toString()
                Toggle(mode.name, id in p.modes) { set(p.copy(modes = p.modes.with(id, it))) }
            }
            Field("补充系统注入", p.injection) { set(p.copy(injection = it)) }
        }
        Section("世界书与记忆", HugeIcons.BookOpen02) {
            Toggle("带入已开启的角色私有记忆（不含全局）", p.memory) { set(p.copy(memory = it)) }
            Caption("所选条目仍按原触发条件生效。")
            s.lorebooks.forEach { book ->
                val id = book.id.toString()
                Toggle(book.name, id in p.books) { set(p.copy(books = p.books.with(id, it))) }
                if (id in p.books) Section("筛选条目 · ${book.entries.size}") {
                    book.entries.forEach { entry ->
                        val key = "$id/${entry.id}"
                        Toggle(entry.name.ifBlank { "未命名条目" } + if (entry.enabled) "" else "（原书禁用）",
                            key !in p.excluded) { set(p.copy(excluded = p.excluded.with(key, !it))) }
                    }
                }
            }
        }
        Section("对话、弹幕与歌词范围", HugeIcons.Message01) {
            Toggle("携带主对话", p.rpMode != "不携带") { set(p.copy(rpMode = if (it) "携带" else "不携带")) }
            if (p.rpMode != "不携带") {
                NumberField("主对话轮数 · 0 表示不限", p.rpRounds, 0..Int.MAX_VALUE) { set(p.copy(rpRounds = it)) }
                NumberField("主对话 Token · 0 表示不限", p.rpTokens, 0..Int.MAX_VALUE) { set(p.copy(rpTokens = it)) }
            }
            Toggle("携带本次弹幕历史", p.includeBubbles) { set(p.copy(includeBubbles = it)) }
            if (p.includeBubbles) {
                NumberField("弹幕条数 · 0 表示不限", p.historyCount, 0..Int.MAX_VALUE) { set(p.copy(historyCount = it)) }
                NumberField("弹幕 Token · 0 表示不限", p.historyTokens, 0..Int.MAX_VALUE) { set(p.copy(historyTokens = it)) }
            }
            NumberField("歌词前行数", p.before, 0..10) { set(p.copy(before = it)) }
            NumberField("歌词后行数", p.after, 0..10) { set(p.copy(after = it)) }
            Pick("消息清理", p.regex, choices("关闭","继承","自定义")) { set(p.copy(regex = it)) }
            if (p.regex == "自定义") {
                Field("请求正文移除正则", p.strip) { set(p.copy(strip = it)) }
                Field("输出气泡移除正则", p.outputStrip) { set(p.copy(outputStrip = it)) }
            }
        }
        Section("剧情总结") {
            Field("总结系统提示词", p.summarySystem) { set(p.copy(summarySystem = it)) }
            Action("恢复默认") { set(p.copy(summarySystem = DEFAULT_STORY)) }
            Field("附加要求", p.instruction) { set(p.copy(instruction = it)) }
            Pick("输入范围", p.summaryRange, choices("不携带","全部有效上下文","最近轮次","自定义楼层")) { set(p.copy(summaryRange = it)) }
            if (p.summaryRange == "最近轮次") NumberField("总结轮数 · 0 表示不限", p.summaryRounds, 0..Int.MAX_VALUE) { set(p.copy(summaryRounds = it)) }
            if (p.summaryRange != "不携带") NumberField("总结历史 Token · 0 表示不限", p.summaryTokens, 0..Int.MAX_VALUE) { set(p.copy(summaryTokens = it)) }
            if (p.summaryRange == "自定义楼层") {
                NumberField("起始楼层", p.from, 1..500000) { set(p.copy(from = it)) }
                NumberField("结束楼层", p.to, 1..500000) { set(p.copy(to = it)) }
            }
            NumberField("最大输出 Token", p.summaryLimit, 1..65536) { set(p.copy(summaryLimit = it)) }
            Toggle("沿用上次摘要", p.reuse) { set(p.copy(reuse = it)) }
            Toggle("角色卡", p.summaryCard) { set(p.copy(summaryCard = it)) }
            Toggle("用户设定", p.summaryPersona) { set(p.copy(summaryPersona = it)) }
            Pick("总结预设", p.storyPreset, mapOf("" to "无") + s.huadengSettings.tavernPresets.keys.associateWith { it }) { set(p.copy(storyPreset = it)) }
            s.modeInjections.forEach { mode ->
                val id = mode.id.toString()
                Toggle("总结注入 · ${mode.name}", id in p.storyModes) { set(p.copy(storyModes = p.storyModes.with(id, it))) }
            }
            val books = p.storyBooks ?: if (p.summaryWorld) p.books else emptySet()
            s.lorebooks.forEach { book ->
                val id = book.id.toString()
                Toggle("总结世界书 · ${book.name}", id in books) { set(p.copy(storyBooks = books.with(id, it))) }
            }
            Toggle("已有滚动摘要", p.rolling) { set(p.copy(rolling = it)) }
            Toggle("清理思考标签和代码块", p.clean) { set(p.copy(clean = it)) }
        }
    }
    GroupTitle("互动")
    Group {
        Section("主动互动与事件提示词", HugeIcons.AiMagic, first = true) {
            Field("用户气泡", p.reply) { set(p.copy(reply = it)) }
            Field("操作请求", p.operation) { set(p.copy(operation = it)) }
            Toggle("首次入房问候", p.greet) { set(p.copy(greet = it)) }
            if (p.greet) Field("入房", p.entry) { set(p.copy(entry = it)) }
            Toggle("切歌评价", p.comment) { set(p.copy(comment = it)) }
            if (p.comment) {
                NumberField("概率 %", p.chance, 0..100) { set(p.copy(chance = it)) }
                Field("切歌", p.change) { set(p.copy(change = it)) }
            }
            Toggle("随机主动发言", p.timer) { set(p.copy(timer = it)) }
            if (p.timer) {
                NumberField("最短间隔（秒）", p.minSeconds, 30..86400) { set(p.copy(minSeconds = it)) }
                NumberField("最长间隔（秒）", p.maxSeconds, 30..86400) { set(p.copy(maxSeconds = it)) }
                Toggle("允许模型指定下次唤醒", p.wake) { set(p.copy(wake = it)) }
                Field("定时发言", p.scheduled) { set(p.copy(scheduled = it)) }
            }
            NumberField("主动发言冷却（秒）", p.cooldown, 1..86400) { set(p.copy(cooldown = it)) }
        }
        Section("输出约束与节奏", HugeIcons.Settings03) {
            Field("文风和格式要求", p.style) { set(p.copy(style = it)) }
            NumberField("每条最多字数", p.length, 1..200) { set(p.copy(length = it)) }
            NumberField("每次最多气泡数", p.count, 1..10) { set(p.copy(count = it)) }
            NumberField("连续消息合并（毫秒）", p.delayMs, 100..15000) { set(p.copy(delayMs = it)) }
            NumberField("气泡间隔（毫秒）", p.gapMs, 500..30000) { set(p.copy(gapMs = it)) }
            Toggle("允许保持沉默", p.silent) { set(p.copy(silent = it)) }
        }
        Section("结束后处理") {
            val x = p.exit
            fun change(next: ExitPlan) = set(p.copy(exit = next))
            Pick("结束时", x.mode, choices("自动总结并回复","自动总结，等待消息","仅保存记录")) { change(x.copy(mode = it)) }
            Pick("离房模型", x.model, models) { change(x.copy(model = it)) }
            Field("离房总结提示词", x.system) { change(x.copy(system = it)) }
            Field("附加要求", x.extra) { change(x.copy(extra = it)) }
            NumberField("最大输出 Token", x.limit, 64..8192) { change(x.copy(limit = it)) }
            Field("主动回复提示词", x.trigger) { change(x.copy(trigger = it)) }
            Toggle("将摘要写为主对话助手消息", x.inject) { change(x.copy(inject = it)) }
            Toggle("下次一起听携带最近的离房摘要", x.carry) { change(x.copy(carry = it)) }
        }
    }
}

@Composable
internal fun ListeningHistory(brain: ListenBrain, owner: ListenKey) {
    val entries by brain.visits.collectAsStateWithLifecycle()
    val chat by remember(owner) { brain.watch(owner) }.collectAsStateWithLifecycle()
    val review by brain.review.collectAsStateWithLifecycle()
    val plan = review?.takeIf { it.key == owner }?.record?.plan
    val rows = remember(chat, entries, owner) {
        val branch = chat.branch()
        entries.filter { it.ended != null && it.belongs(owner, branch) }.sortedByDescending { it.started }
    }
    if (rows.isEmpty()) Caption("此对话分支暂无已结束的一起听记录")
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(rows, key = { it.id }) { header ->
            val stats = header.stats ?: return@items
            val title = remember(header.started) {
                java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(header.started))
            }
            Group {
                Section(title, note = "约 ${stats.played / 60000} 分 ${stats.played / 1000 % 60} 秒 · ${stats.songs} 首 · ${stats.bubbles} 条 · ${header.state}", first = true) {
                    var error by remember(header) { mutableStateOf(false) }
                    var full by remember(header) { mutableStateOf<Visit?>(null) }
                    LaunchedEffect(header) {
                        full = runCatching { brain.details(header) }.getOrNull()
                        error = full == null
                    }
                    val v = full
                    when {
                        error -> Caption("无法读取记录，请重新展开")
                        v == null -> Caption("正在读取…")
                        else -> VisitDetail(brain,plan,v)
                    }
                }
            }
        }
    }
}

@Composable
private fun VisitDetail(brain: ListenBrain, plan: ListenPlan?, v: Visit) {
    Caption(v.reason)
    if (v.state != "总结中" && v.state != "写入中") {
        var draft by remember(v.id,v.memory) { mutableStateOf(v.memory) }
        var deleting by remember { mutableStateOf(false) }
        Field("离房经历摘要", draft) { draft = it }
        if (!v.id.startsWith("legacy-")) {
            Action("写入原对话", enabled = v.memory.isNotBlank() && draft == v.memory) { brain.publish(v) }
            Caption("历史编辑只修改归档，已写入的消息请在对话中编辑。")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Action("保存", Modifier.weight(1f), enabled = draft.isNotBlank()) {
                brain.updateVisit(v.copy(memory = draft.trim(), state = "已编辑"))
            }
            Action("重新总结", Modifier.weight(1.5f), enabled = plan != null && !v.id.startsWith("legacy-")) {
                if (plan != null) brain.summarizeVisit(v,plan)
            }
            Action("删除", Modifier.weight(1f), enabled = v.memory.isNotBlank()) { deleting = true }
        }
        if (deleting) AlertDialog(onDismissRequest = { deleting = false },
            title = { Text("删除归档摘要？") }, text = { Text("歌曲与弹幕记录将保留。") },
            confirmButton = { TextButton({
                deleting = false
                brain.updateVisit(v.copy(memory = "", enabled = false, state = "仅记录"))
            }) { Text("删除摘要") } }, dismissButton = { TextButton({ deleting = false }) { Text("取消") } })
    }
    fun time(ms: Long) = java.text.SimpleDateFormat("HH:mm:ss",java.util.Locale.getDefault()).format(java.util.Date(ms))
    Section("歌曲时间线", note = "${v.tracks.size} 首") {
        v.tracks.forEach { track ->
            Text("${time(track.time)}  ${track.name.ifBlank { track.song }}  ${track.artist}")
            Caption("约播放 ${track.played / 1000} 秒")
            track.actions.forEach { Caption(it.substringAfter(' ')) }
        }
        v.actions.forEach { Caption(it.substringAfter(' ')) }
    }
    Section("双方气泡", note = "${v.lines.size} 条") {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 400.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(v.lines) { msg ->
                Column {
                    Caption(listOfNotNull(time(msg.time), if (msg.own) "角色" else "用户",
                        msg.song.takeIf { it.isNotBlank() }?.let { "歌曲 $it" },
                        msg.progress?.let { "${it/1000}s" }).joinToString(" · "))
                    Text(msg.text)
                }
            }
        }
    }
}
