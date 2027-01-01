package me.rerere.rikkahub.listen

import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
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
    var remaining = n
    for (i in indices.reversed()) if (this[i].role == MessageRole.USER && --remaining == 0) return drop(i)
    return this
}

private val fences = Regex("(?s)\u0060\u0060\u0060.*?(?:\u0060\u0060\u0060|$)")
private val reasoning = Regex("""(?is)<(think|thinking|analysis)>.*?(?:</\1>|$)""")
internal fun cleanSummary(text: String) = text.replace(reasoning, "")
    .replace(Regex("""(?m)^\s*```[^\n]*$"""), "").trim()

internal fun cleanStory(text: String) = text.replace(reasoning, "").replace(fences, "").trim()

private fun Conversation.history(p: ListenPlan, summary: Boolean, s: Settings, a: Assistant): List<UIMessage> {
    if (!summary && p.rpMode == "不携带") return emptyList()
    val selected = currentMessages.filter { it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT }
    val scope = when {
        !summary && p.rpMode == "最近轮次" -> selected.rounds(p.rpRounds)
        !summary -> selected.asReversed().takeWhileBudget(p.rpTokens).asReversed()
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
        if (text.isBlank()) null else if (it.role == MessageRole.USER) UIMessage.user(text) else UIMessage.assistant(text)
    }
    return if (p.regex == "继承") messages.forPromptRegexes(s, a, a.modeInjectionIds) else messages
}

private fun List<UIMessage>.takeWhileBudget(tokens: Int): List<UIMessage> {
    var left = tokens
    return takeWhile { left -= estimateTokens(it.plain()) + 4; left >= 0 }
}

internal data class RoomRequest(val model: Model, val messages: List<UIMessage>, val maxTokens: Int) {
    fun preview() = buildString {
        appendLine("${model.displayName.ifBlank { model.modelId }} · 约 ${messages.sumOf { estimateTokens(it.plain()) + 4 }} tokens")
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
        if ((if (summary) p.reuse else p.useSummary) && record.summary.isNotBlank()) appendLine("剧情摘要：${record.summary}")
    }
    val history = conversation.history(p, summary, selectedSettings, assistant)
    val messages = mutableListOf(UIMessage.system(header))
    messages += history
    if (moment != null) {
        val eventIds = moment.messages.map { it.id }.toSet()
        val prior = record.history.filterNot { it.id in eventIds && it.room == moment.messages.firstOrNull()?.room }
        val recent = if (p.historyTokens > 0) prior.withinBudget(p.historyTokens) { estimateTokens(it.text) + 4 }
            else prior.takeLast(p.historyCount)
        recent.forEach { messages += if (it.own) UIMessage.assistant(it.text) else UIMessage.user(it.text) }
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
            moment.messages.forEach { appendLine("对方气泡（歌曲 ${it.song}）：${it.text}") }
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
    val expanded = injected.map { msg ->
        if (msg.role != MessageRole.SYSTEM && !msg.isSynthetic) msg
        else {
            val text = outlets.entries.fold(msg.plain()) { t, (k,v) -> t.replace("{{outlet::$k}}", v) }
            msg.copy(parts = listOf(UIMessagePart.Text(engine.substitute(text, ctx))))
        }
    }
    return RoomRequest(model, expanded, if (summary) p.summaryLimit else 512)
}
