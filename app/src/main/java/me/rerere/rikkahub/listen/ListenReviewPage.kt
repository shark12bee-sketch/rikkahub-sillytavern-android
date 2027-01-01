package me.rerere.rikkahub.listen

import androidx.compose.foundation.layout.*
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

@Composable
private fun Section(name: String, body: @Composable () -> Unit) {
    var show by remember { mutableStateOf(false) }
    HorizontalDivider()
    TextButton({ show = !show }, Modifier.fillMaxWidth()) {
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Text(if (show) "收起" else "展开")
    }
    if (show) body()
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
    brain: ListenBrain, r: Review, state: ListenState, configurePage: Boolean,
    configure: () -> Unit, back: () -> Unit, cancel: () -> Unit, start: () -> Unit,
) {
    val s by brain.settings.collectAsStateWithLifecycle()
    val chat by remember(r.key) { brain.watch(r.key) }.collectAsStateWithLifecycle()
    val path = remember(chat) { chat.branch() }
    val rec = r.record
    if (!path.extendsPath(rec.path) || chat.assistantId.toString() != r.key.role) {
        Text("对话分支或角色已变更，需重新检阅。")
        TextButton({ brain.open(r.key, true) }) { Text("重新载入") }
        return
    }
    val models = remember(s.providers) {
        buildMap {
            put("", "跟随当前对话")
            s.providers.forEach { provider -> provider.models.forEach {
                put(it.id.toString(), provider.name + " / " + it.displayName.ifBlank { it.modelId })
            } }
        }
    }
    var summary by remember(r.key, rec.summary) { mutableStateOf(rec.summary) }
    var extra by remember(r.key) { mutableStateOf("") }
    var p by remember(r.key, rec.plan) { mutableStateOf(rec.plan) }
    var tool by remember(r.key, r.tool) { mutableStateOf(r.tool) }
    val valid = p.maxSeconds >= p.minSeconds && (p.summaryRange != "自定义楼层" || p.to >= p.from) &&
        (p.regex != "自定义" || listOf(p.strip, p.outputStrip).all { runCatching { Regex(it) }.isSuccess })
    fun save(): Review {
        brain.save(r.copy(record = rec.copy(summary = summary, plan = p), tool = tool), summary != rec.summary)
        return brain.review.value ?: r
    }
    if (configurePage) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(r.role + " · " + r.title, style = MaterialTheme.typography.titleMedium)
            Toggle("允许 AI 自动回复主账号气泡", p.ai) { p = p.copy(ai = it) }
            Text("开启后，所选内容和气泡将发送给指定模型，校验通过的回复会直接发到房间。", style = MaterialTheme.typography.bodySmall)
            Section("角色工具 · 对此助手的所有对话生效") {
                Toggle("允许角色创建准备任务", tool.enabled) { tool = tool.copy(enabled = it) }
                Field("工具说明和调用条件", tool.description) { tool = tool.copy(description = it) }
                Text("调用后会在本轮回复结束时请求总结模型，开始监听仍需手动确认。")
            }
            PlanEditor(p, s, models) { p = it }
        }
        if (!valid) Text("请检查时间区间、楼层和正则表达式。", color = MaterialTheme.colorScheme.error)
        Button({ save(); back() }, Modifier.fillMaxWidth(), enabled = valid && !r.busy) { Text("保存设置") }
        return
    }
    // Returning without saving discards settings drafts.
    LaunchedEffect(rec.plan, r.tool) { p = rec.plan; tool = r.tool }
    val ready = state.account != null && state.peer.toLongOrNull()?.let { it > 0 } == true &&
        state.peer != state.account.uid && !state.peer.startsWith("0") && !state.busy
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(r.role + " · " + r.title, style = MaterialTheme.typography.titleMedium)
        val currentModel = runCatching { ListenPlan().modelFor(s, chat, false) }.getOrNull()
        val currentLabel = currentModel?.let { it.displayName.ifBlank { it.modelId } } ?: "模型不可用"
        fun modelLabel(id: String) = if (id.isBlank()) currentLabel else models[id] ?: "模型已移除"
        Text("弹幕 · " + if (rec.plan.ai) modelLabel(rec.plan.model) else "仅手动发送")
        Text("总结 · ${modelLabel(rec.plan.summaryModel)} · ${rec.plan.summaryRange}")
        Text("主对话 · ${rec.plan.rpMode}    世界书 ${rec.plan.books.size} 本    预设 · ${rec.plan.preset.ifBlank { "无" }}")
        OutlinedButton(configure, Modifier.fillMaxWidth(), enabled = !r.busy) { Text("提示词与上下文 · 模型与工具") }
        if (r.status.isNotEmpty()) Text(r.status, color = MaterialTheme.colorScheme.primary)
        if (rec.summary.isNotBlank() && path != rec.summaryPath) Text("摘要对应第 ${rec.summaryPath.size} 条消息，对话已更新，可重新总结。")
        if (r.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        else {
            Toggle("使用剧情摘要", rec.plan.useSummary) { brain.save(r.copy(record = rec.copy(plan = rec.plan.copy(useSummary = it)))) }
            if (rec.plan.useSummary) {
                Field("临时剧情摘要 · 留空跳过", summary) { summary = it }
                Row {
                    TextButton({ save() }) { Text("保存摘要") }
                    TextButton({ summary = rec.summary }) { Text("沿用已保存摘要") }
                }
            }
            Section("总结附加要求与输入预览") {
                Field("仅本次", extra) { extra = it }
                TextButton({ brain.generate(save(), false, extra, true) }) { Text("预览总结请求") }
            }
            OutlinedButton({ brain.generate(save(), false) }, Modifier.fillMaxWidth()) { Text("预览入房请求 · 不调用模型") }
            if (r.preview.isNotEmpty() && summary == rec.summary) Text(r.preview, style = MaterialTheme.typography.bodySmall)
            if (!ready) Text("请先返回登录并填好主账号 UID。")
            else Text("主账号 ${state.peer} · " + if (state.autoAccept) "自动接受邀请" else "手动确认邀请")
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(cancel) { Text("取消") }
        TextButton({ brain.generate(save(), true, extra) }, enabled = !r.busy) { Text(if (summary.isBlank()) "生成总结" else "重新总结") }
        Button({ if (brain.approve(save())) start() }, enabled = ready && !r.busy) { Text("确认并开始监听") }
    }
}

@Composable
private fun PlanEditor(p: ListenPlan, s: Settings, models: Map<String, String>, set: (ListenPlan) -> Unit) {
    Section("模型与系统提示词") {
        Pick("弹幕模型", p.model, models) { set(p.copy(model = it)) }
        Pick("总结模型", p.summaryModel, models) { set(p.copy(summaryModel = it)) }
        Field("一起听系统提示词", p.system) { set(p.copy(system = it)) }
        TextButton({ set(p.copy(system = DEFAULT_ROOM)) }) { Text("恢复默认") }
    }
    Section("角色卡、用户设定与记忆") {
        Toggle("用自定义人设覆盖角色卡", p.replaceCard) { set(p.copy(replaceCard = it)) }
        if (!p.replaceCard) listOf("描述","性格","背景","示例").forEach { name ->
            Toggle(name, name in p.card) { set(p.copy(card = p.card.with(name, it))) }
        }
        Field("自定义人设或补充", p.extra) { set(p.copy(extra = it)) }
        Pick("用户设定", p.persona, choices("继承","关闭","自定义")) { set(p.copy(persona = it)) }
        if (p.persona == "自定义") Field("用户设定", p.user) { set(p.copy(user = it)) }
        Toggle("带入已开启的角色私有记忆（不含全局）", p.memory) { set(p.copy(memory = it)) }
    }
    Section("独立预设与模式注入") {
        Pick("预设", p.preset, mapOf("" to "无") + s.huadengSettings.tavernPresets.keys.associateWith { it }) { set(p.copy(preset = it)) }
        s.modeInjections.forEach { mode ->
            val id = mode.id.toString()
            Toggle(mode.name, id in p.modes) { set(p.copy(modes = p.modes.with(id, it))) }
        }
        Field("补充系统注入", p.injection) { set(p.copy(injection = it)) }
    }
    Section("世界书 · 按原触发条件") {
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
    Section("主对话、弹幕与歌词范围") {
        Pick("主对话", p.rpMode, choices("不携带","最近轮次","Token 预算")) { set(p.copy(rpMode = it)) }
        if (p.rpMode == "最近轮次") NumberField("最近轮次", p.rpRounds, 1..1000) { set(p.copy(rpRounds = it)) }
        if (p.rpMode == "Token 预算") NumberField("历史 Token", p.rpTokens, 1..500000) { set(p.copy(rpTokens = it)) }
        NumberField("最近弹幕条数", p.historyCount, 0..1000) { set(p.copy(historyCount = it)) }
        NumberField("弹幕 Token · 0 按条数", p.historyTokens, 0..100000) { set(p.copy(historyTokens = it)) }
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
        TextButton({ set(p.copy(summarySystem = DEFAULT_STORY)) }) { Text("恢复默认") }
        Field("附加要求", p.instruction) { set(p.copy(instruction = it)) }
        Pick("输入范围", p.summaryRange, choices("全部有效上下文","最近轮次","自定义楼层")) { set(p.copy(summaryRange = it)) }
        if (p.summaryRange == "最近轮次") NumberField("最近轮次", p.summaryRounds, 1..5000) { set(p.copy(summaryRounds = it)) }
        if (p.summaryRange == "自定义楼层") {
            NumberField("起始楼层", p.from, 1..500000) { set(p.copy(from = it)) }
            NumberField("结束楼层", p.to, 1..500000) { set(p.copy(to = it)) }
        }
        NumberField("最大输出 Token", p.summaryLimit, 1..65536) { set(p.copy(summaryLimit = it)) }
        Toggle("沿用上次摘要", p.reuse) { set(p.copy(reuse = it)) }
        Toggle("角色卡", p.summaryCard) { set(p.copy(summaryCard = it)) }
        Toggle("用户设定", p.summaryPersona) { set(p.copy(summaryPersona = it)) }
        Toggle("所选世界书", p.summaryWorld) { set(p.copy(summaryWorld = it)) }
        Toggle("已有滚动摘要", p.rolling) { set(p.copy(rolling = it)) }
        Toggle("清理思考标签和代码块", p.clean) { set(p.copy(clean = it)) }
    }
    Section("主动互动与事件提示词") {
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
    Section("输出约束与节奏") {
        Field("文风和格式要求", p.style) { set(p.copy(style = it)) }
        NumberField("每条最多字数", p.length, 1..200) { set(p.copy(length = it)) }
        NumberField("每次最多气泡数", p.count, 1..10) { set(p.copy(count = it)) }
        NumberField("连续消息合并（毫秒）", p.delayMs, 100..15000) { set(p.copy(delayMs = it)) }
        NumberField("气泡间隔（毫秒）", p.gapMs, 500..30000) { set(p.copy(gapMs = it)) }
        Toggle("允许保持沉默", p.silent) { set(p.copy(silent = it)) }
    }
}
