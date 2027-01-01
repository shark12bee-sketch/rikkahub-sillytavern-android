package me.rerere.rikkahub.listen

import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.inferContextWindowTokens
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.withoutCustomThoughtForRequest
import me.rerere.rikkahub.data.ai.transformers.*
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.export.LorebookSerializer
import me.rerere.rikkahub.data.model.*

internal fun UIMessage.plain() = parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
internal fun Conversation.branch() = currentMessages.map { it.id.toString() }
internal fun ListenPlan.modelFor(s: Settings, c: Conversation, summary: Boolean): Model {
    val id = if (summary) summaryModel else model
    return (if (id.isEmpty()) s.getChatModelOf(c) else s.findModelById(Uuid.parse(id)))
        ?.copy(tools = emptySet()) ?: throw ListenError("模型不可用，请重新选择")
}

private fun List<UIMessage>.rounds(n: Int): List<UIMessage> {
    if (n == 0) return this
    var remaining = n
    for (i in indices.reversed()) if (this[i].role == MessageRole.USER && --remaining == 0) return drop(i)
    return this
}

private val fences = Regex("(?s)\u0060\u0060\u0060.*?(?:\u0060\u0060\u0060|$)")
private val reasoning = Regex("""(?is)<(think|thinking|analysis)>.*?(?:</\1>|$)""")
internal fun cleanSummary(text: String, thoughts: CustomThoughtSettings? = null): String {
    var visible = text
    if (thoughts != null) while (true) {
        val match = me.rerere.rikkahub.data.ai.findCustomThought(visible,thoughts) ?: break
        visible = match.removeFrom(visible)
    }
    return visible.replace(reasoning, "")
        .replace(Regex("""(?m)^\s*```[^\n]*$"""), "").trim()
}

internal fun cleanStory(text: String) = text.replace(reasoning, "").replace(fences, "").trim()

private fun Conversation.history(p: ListenPlan, summary: Boolean, s: Settings, a: Assistant): List<UIMessage> {
    if (!summary && p.rpMode == "不携带") return emptyList()
    val selected = currentMessages.filter { it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT }
    val scope = when {
        !summary -> selected.rounds(p.rpRounds)
        p.summaryRange == "不携带" -> emptyList()
        p.summaryRange == "最近轮次" -> selected.rounds(p.summaryRounds)
        p.summaryRange == "自定义楼层" -> selected.drop(p.from - 1).take((p.to - p.from + 1).coerceAtLeast(0))
        else -> selected
    }
    val custom = if (p.regex == "自定义" && p.strip.isNotBlank()) Regex(p.strip) else null
    val thoughts = s.displaySetting.customThought
    val messages = scope.withoutCustomThoughtForRequest(
        if (summary && p.clean) thoughts.copy(excludeFromRequests = true) else thoughts
    ).mapNotNull {
        var text = it.plain()
        if (p.clean && summary) text = cleanStory(text)
        if (custom != null) text = text.replace(custom, "")
        if (text.isBlank()) null else UIMessage(id = it.id, role = it.role, parts = listOf(UIMessagePart.Text(text)))
    }
    val cleaned = if (p.regex == "继承") messages.forPromptRegexes(s, a, a.modeInjectionIds) else messages
    return cleaned.withinBudget(if (summary) p.summaryTokens else p.rpTokens) { estimateTokens(it.plain()) + 4 }
}

internal data class RoomRequest(val model: Model, val messages: List<UIMessage>, val maxTokens: Int,
    val trimmed: Int = 0) {
    fun preview() = buildString {
        appendLine("${model.displayName.ifBlank { model.modelId }} · 约 ${messages.sumOf { estimateTokens(it.plain()) + 4 }} tokens")
        if (trimmed > 0) appendLine("为适应模型上下文，已省略最早的 $trimmed 条历史")
        messages.forEachIndexed { i, m -> appendLine("\n${i + 1} · ${m.role}\n${m.plain()}") }
    }
}

// No main-chat prompt, tools, mutable macro state or request transformers are shared.
internal fun assembleRoom(
    settings: Settings, conversation: Conversation, record: ListenRecord, moment: Moment?,
    extra: String = "", memory: String = "",
): RoomRequest {
    val summary = moment == null
    val p = record.plan
    val model = p.modelFor(settings, conversation, summary)
    val original = settings.getAssistantOf(conversation)
    guard(original.id == conversation.assistantId, "角色已变化")
    val inheritCard = !p.replaceCard && (!summary || p.summaryCard)
    val card = original.tavernData?.takeIf { inheritCard }?.let { src -> src.copy(
        description = src.description.takeIf { "描述" in p.card }.orEmpty(),
        personality = src.personality.takeIf { "性格" in p.card }.orEmpty(),
        scenario = src.scenario.takeIf { "背景" in p.card }.orEmpty(),
        mesExample = src.mesExample.takeIf { "示例" in p.card }.orEmpty(),
        systemPrompt = "", postHistoryInstructions = "", embeddedBook = null,
    ) }
    val persona = if (summary && !p.summaryPersona) "" else when (p.persona) {
        "自定义" -> p.user
        "继承" -> settings.personas.firstOrNull { it.enabled && it.id == settings.activePersonaId }?.description.orEmpty()
        else -> ""
    }
    val modes = settings.modeInjections.filter { it.id.toString() in (if (summary) p.storyModes else p.modes) }.map { it.copy(enabled = true) }
    val selectedBooks = if (!summary) p.books else p.storyBooks ?: if (p.summaryWorld) p.books else emptySet()
    val books = settings.lorebooks.filter { it.id.toString() in selectedBooks }.map { book ->
        book.copy(enabled = true, entries = book.entries.filterNot { "${book.id}/${it.id}" in p.excluded })
    }.toMutableList()
    val preset = if (summary) p.storyPreset else p.preset
    if (preset.isNotEmpty()) {
        val raw = settings.huadengSettings.tavernPresets[preset] ?: throw ListenError("所选预设已移除")
        val text = (raw as? JsonPrimitive)?.content ?: raw.toString()
        books += LorebookSerializer.importOrderedBook(text)?.copy(enabled = true)
            ?: throw ListenError("预设不能按酒馆提示词顺序解析，请更换")
    }
    val assistant = original.copy(systemPrompt = "", tavernData = card,
        modeInjectionIds = modes.map { it.id }.toSet(), lorebookIds = books.map { it.id }.toSet())
    val selectedSettings = settings.copy(personas = settings.personas.map { it.copy(description = persona) })
    val header = buildString {
        appendLine(if (summary) p.summarySystem else p.system)
        appendLine("角色：${assistant.name}")
        if (!summary || p.summaryCard) {
            listOf(card?.description, card?.personality, card?.scenario, card?.mesExample, p.extra)
                .filterNotNull().filter(String::isNotBlank).forEach { appendLine(it) }
        }
        if (persona.isNotBlank()) appendLine("用户设定：$persona")
        if (!summary && p.injection.isNotBlank()) appendLine(p.injection)
        if (memory.isNotBlank()) appendLine("角色记忆：$memory")
        if (summary && p.rolling) conversation.rollingContextSummary?.content?.let { appendLine("已有摘要：$it") }
        if (summary && p.reuse && record.summary.isNotBlank()) appendLine("剧情摘要：${record.summary}")
    }
    val history = conversation.history(p, summary, selectedSettings, assistant)
    val messages = mutableListOf(UIMessage.system(header))
    messages += history
    if (moment != null) {
        val eventIds = moment.messages.map { it.id }.toSet()
        val prior = record.history.filterNot { it.id in eventIds && it.room == moment.messages.firstOrNull()?.room }
        val recent = p.recentBubbles(prior)
        messages += recent.timedHistory()
        messages += UIMessage.user(buildString {
            moment.playback?.let {
                appendLine("事件时的歌曲：${it.name} · ${it.artist}，ID ${it.song}，${it.status}，进度 ${it.progress ?: "未知"} ms")
                moment.lyrics.around(it.progress, p.before, p.after).forEach { line -> appendLine("${line.ms}ms ${line.text}") }
            }
            appendLine(when (moment.kind) {
                Trigger.Join -> p.entry
                Trigger.Reply -> p.reply + "\n" + p.operation
                Trigger.Song -> p.change
                Trigger.Timer -> p.scheduled
            })
            moment.messages.forEach { appendLine("对方气泡（歌曲 ${it.song}）：${it.timed()}") }
            appendLine(p.style)
            appendLine(p.format(moment.kind == Trigger.Song))
        })
    } else messages += UIMessage.user(listOf("整理当前剧情摘要。", p.instruction, extra).filter(String::isNotBlank).joinToString("\n"))
    val outlets = mutableMapOf<String, String>()
    val injected = if (modes.isEmpty() && books.isEmpty()) messages else transformMessages(
        messages, assistant, modes, books, personaDescription = persona, tickState = false,
        worldInfoBudget = settings.worldInfoBudget, worldInfoBudgetCap = settings.worldInfoBudgetCap,
        worldInfoDepth = settings.worldInfoDepth, worldInfoRecursive = settings.worldInfoRecursive,
        worldInfoUseGroupScoring = settings.worldInfoUseGroupScoring, worldInfoMaxRecursionSteps = settings.worldInfoMaxRecursionSteps,
        worldInfoCharacterStrategy = settings.worldInfoCharacterStrategy, worldInfoMinActivations = settings.worldInfoMinActivations,
        worldInfoMinActivationsDepthMax = settings.worldInfoMinActivationsDepthMax, outletSink = { outlets.putAll(it) },
    )
    val ctx = PlaceholderCtx(null, null, selectedSettings, model, assistant, messages, conversation.id, allowVarMutations = false)
    val engine = MacroEngine(DefaultPlaceholderProvider.placeholders, object : MacroVars {
        override fun get(chatKey: String?, name: String): String? = if (chatKey == null)
            settings.macroGlobalVariables[name] else settings.macroChatVariables[conversation.id.toString()]?.get(name)
        override fun has(chatKey: String?, name: String) = get(chatKey, name) != null
        override fun set(chatKey: String?, name: String, value: String) {}
        override fun add(chatKey: String?, name: String, value: String) {}
        override fun delete(chatKey: String?, name: String) {}
        override fun inc(chatKey: String?, name: String) = get(chatKey, name).orEmpty()
        override fun dec(chatKey: String?, name: String) = get(chatKey, name).orEmpty()
    })
    val ordered = injected.toMutableList()
    if (!summary && p.useSummary && record.summary.isNotBlank()) {
        val start = ordered.indexOfFirst { it.role != MessageRole.SYSTEM && !it.isSynthetic }
        ordered.add(if (start < 0) ordered.size else start, UIMessage.system("剧情摘要：${record.summary}"))
    }
    val expanded = ordered.map { msg ->
        if (msg.role != MessageRole.SYSTEM && !msg.isSynthetic) msg
        else {
            val text = outlets.entries.fold(msg.plain()) { t, (k,v) -> t.replace("{{outlet::$k}}", v) }
            msg.copy(parts = listOf(UIMessagePart.Text(engine.substitute(text, ctx))))
        }
    }
    // Only original history turns can be dropped. Preserve instructions, injections and the live event.
    val removable = messages.drop(1).dropLast(1).mapTo(hashSetOf()) { it.id }
    return RoomRequest(model, expanded, if (summary) p.summaryLimit else 512).fitWindow(removable)

}

internal fun ListenPlan.recentBubbles(lines: List<RoomLine>): List<RoomLine> {
    if (!includeBubbles) return emptyList()
    val recent = if (historyCount > 0) lines.takeLast(historyCount) else lines
    return recent.withinBudget(historyTokens) { estimateTokens(it.timed()) + 4 }
}

internal fun Model.listenWindow(): Int =
    contextWindowTokens?.takeIf { it > 0 } ?: inferContextWindowTokens(modelId)
    ?: contextLength.takeIf { it > 0 } ?: Int.MAX_VALUE

internal fun RoomRequest.fitWindow(removable: Set<Uuid>): RoomRequest {
    val available = model.listenWindow().toLong() - maxTokens - 32
    val costs = messages.map { estimateTokens(it.plain()) + 4 }
    var total = costs.sumOf { it.toLong() }
    if (total <= available) return this
    val kept = messages.filterIndexed { index, message ->
        if (total > available && message.id in removable) {
            total -= costs[index]
            false
        } else true
    }
    guard(total <= available, "固定提示词与事件超过模型上下文，请精简设置或更换模型")
    return copy(messages = kept, trimmed = messages.size - kept.size)
}


internal fun RoomRequest.summarySource(chat: Conversation): String {
    val ids = messages.mapTo(hashSetOf()) { it.id }
    val positions = chat.currentMessages.mapIndexedNotNull { i, msg -> (i + 1).takeIf { msg.id in ids } }
    if (positions.isEmpty()) return "未携带主对话历史"
    return "取自第 ${positions.first()}–${positions.last()} 楼 · 实际 ${positions.size} 条"
}

// A listening handoff is a new RP reply, not a continuation or a fake user message.
internal fun departureReplyBase(history: List<UIMessage>, model: Model): List<UIMessage> =
    if (history.lastOrNull()?.role == MessageRole.ASSISTANT)
        history + UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model.id)
    else history

internal fun RoomLine.timed() = "[${listenTime(time)}] $text"

internal fun List<RoomLine>.timedHistory(): List<UIMessage> {
    val seen = mutableSetOf<String>()
    return map { line ->
        if (!line.own) UIMessage.user(line.timed())
        else UIMessage.assistant(if (line.batch.isBlank() || seen.add(line.batch)) line.timed() else line.text)
    }
}
