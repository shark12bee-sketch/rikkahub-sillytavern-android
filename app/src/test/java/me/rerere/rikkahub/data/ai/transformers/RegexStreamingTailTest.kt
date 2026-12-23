package me.rerere.rikkahub.data.ai.transformers

import kotlin.uuid.Uuid
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.AssistantRegex
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.RegexGroup
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Test

class RegexStreamingTailTest {
    private val raw = "body\n```status\nHP=30\n```"
    private val rule = AssistantRegex(
        id = Uuid.random(), findRegex = "\n```status\nHP=30\n```",
        affectingScope = AssistantAffectScope.entries.toSet(), minDepth = 6,
    )

    @Test fun historyAgesWithoutWritingFiltersBackToEitherRole() {
        for (active in listOf(rule, rule.copy(promptOnly = true), rule.copy(visualOnly = true))) {
            val assistant = Assistant(regexes = listOf(active))
            val settings = Settings()
            var chat = Conversation(assistantId = assistant.id, messageNodes = emptyList())
            repeat(5) {
                val userTurn = chat.currentMessages + UIMessage.user(raw)
                val reply = UIMessage.assistant(raw)
                val partial = UIMessage.assistant("body").copy(id = reply.id)
                chat = chat.updateCurrentMessages(userTurn + partial)
                assertEquals("body", chat.currentMessages.last().toText())
                chat = chat.updateCurrentMessages(userTurn + reply)
                val history = chat.currentMessages
                val request = history.forPromptRegexes(settings, assistant, emptySet())
                val display = history.regexMessageCopies(assistant.effectiveRegexes, emptyList(), visual = true)
                history.indices.forEach { i ->
                    val old = history.size - i >= 6
                    assertEquals(if (old && !active.visualOnly) "body" else raw, request[i].toText())
                    assertEquals(if (old && !active.promptOnly) "body" else raw, display[i].toText())
                    assertEquals(raw, chat.currentMessages[i].toText())
                }
            }
            val reloaded = Json.decodeFromString<Conversation>(Json.encodeToString(chat))
            val original = List(10) { raw }
            assertEquals(original, reloaded.currentMessages.map { it.toText() })
            for (changed in listOf(
                assistant.copy(regexesEnabled = false), assistant.copy(regexes = emptyList()),
                assistant.copy(regexes = listOf(active.copy(minDepth = 11))),
            )) {
                val history = reloaded.currentMessages
                assertEquals(original, history.forPromptRegexes(settings, changed, emptySet()).map { it.toText() })
                assertEquals(original, history.regexMessageCopies(changed.effectiveRegexes, emptyList(), true).map { it.toText() })
            }
        }
    }

    @Test fun globalRuleRunsOnceAfterRoleRuleAndLeavesOtherBranchRaw() {
        val role = rule.copy(findRegex = "X", replaceString = "A", minDepth = 0)
        val global = role.copy(id = Uuid.random(), findRegex = "A", replaceString = "AA")
        val assistant = Assistant(regexes = listOf(role))
        val settings = Settings(regexGroups = listOf(RegexGroup(regexes = listOf(global))))
        val initial = Conversation(assistantId = assistant.id, messageNodes = listOf(UIMessage.assistant("X").toMessageNode()))
        val branch = initial.updateCurrentMessages(listOf(UIMessage.assistant("XA")))
        repeat(2) {
            assertEquals("AAAA", branch.currentMessages.forPromptRegexes(settings, assistant, emptySet()).single().toText())
            assertEquals("AA", initial.currentMessages.forPromptRegexes(settings, assistant, emptySet()).single().toText())
        }
        assertEquals(listOf("X", "XA"), branch.messageNodes.single().messages.map { it.toText() })
    }
}
