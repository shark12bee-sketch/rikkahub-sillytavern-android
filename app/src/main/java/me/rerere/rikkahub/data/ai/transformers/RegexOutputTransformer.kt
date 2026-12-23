package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.AssistantRegex
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.allRegexesOf
import me.rerere.rikkahub.data.st.regex.RegexPlacement
import me.rerere.rikkahub.data.st.regex.RegexScript
import me.rerere.rikkahub.data.st.regex.getStRegexed
import me.rerere.rikkahub.data.st.regex.mergeActiveRegexScripts
import kotlin.uuid.Uuid

// Only derive provider input. Never register a message regex as a generation output transformer.
internal fun List<UIMessage>.forPromptRegexes(
    settings: Settings,
    assistant: Assistant,
    modeInjectionIds: Set<Uuid>,
    newerMessages: Int = 0,
): List<UIMessage> {
    // Global rules already run in the native pass. Do not also run their ST projections.
    val embedded = mergeActiveRegexScripts(settings, assistant, modeInjectionIds, global = emptyList())
    return regexMessageCopies(settings.allRegexesOf(assistant), embedded, visual = false, newerMessages = newerMessages)
}

internal fun List<UIMessage>.regexMessageCopies(
    regexes: List<AssistantRegex>,
    scripts: List<RegexScript>,
    visual: Boolean,
    newerMessages: Int = 0,
): List<UIMessage> {
    if (regexes.isEmpty() && scripts.isEmpty()) return this
    var remaining = count { !it.isSynthetic } + newerMessages
    return map { message ->
        if (message.isSynthetic) return@map message
        // Native depth starts at one. ST counts the number of newer chat messages.
        val depth = --remaining
        val scope = when (message.role) {
            MessageRole.USER -> AssistantAffectScope.USER
            MessageRole.ASSISTANT -> AssistantAffectScope.ASSISTANT
            else -> return@map message
        }
        val placement = if (scope == AssistantAffectScope.USER) RegexPlacement.USER_INPUT else RegexPlacement.AI_OUTPUT
        val parts = message.parts.map { part ->
            when (part) {
                is UIMessagePart.Text -> {
                    val text = part.text.replaceRegexes(regexes, scope, visual, depth + 1)
                        .getStRegexed(scripts, placement, isMarkdown = visual, isPrompt = !visual, depth = depth)
                    if (text == part.text) part else part.copy(text = text)
                }
                is UIMessagePart.Reasoning -> {
                    val text = part.reasoning.replaceRegexes(regexes, scope, visual, depth + 1)
                    if (text == part.reasoning) part else part.copy(reasoning = text)
                }
                else -> part
            }
        }
        if (parts == message.parts) message else message.copy(parts = parts)
    }
}
