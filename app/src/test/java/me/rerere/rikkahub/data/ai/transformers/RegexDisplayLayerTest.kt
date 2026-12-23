package me.rerere.rikkahub.data.ai.transformers

import kotlin.uuid.Uuid
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.AssistantRegex
import me.rerere.rikkahub.data.st.regex.RegexPlacement
import me.rerere.rikkahub.data.st.regex.RegexScript
import me.rerere.rikkahub.data.st.regex.parseCardRegexScripts
import org.junit.Assert.assertEquals
import org.junit.Test

class RegexDisplayLayerTest {
    private val messages = listOf(UIMessage.user("A"), UIMessage.assistant("A"))
    private val rule = AssistantRegex(
        id = Uuid.random(), findRegex = "A", replaceString = "AA",
        affectingScope = setOf(AssistantAffectScope.ASSISTANT),
    )

    @Test fun nonIdempotentRulesStartFromOriginalOnEachLayer() {
        for (visual in listOf(true, false)) {
            val copies = messages.regexMessageCopies(listOf(rule), emptyList(), visual)
            assertEquals(listOf("A", "AA"), copies.map { it.toText() })
        }
        assertEquals(listOf("A", "A"), messages.map { it.toText() })
    }

    @Test fun nativeLatestIsOneAndTavernLatestIsZero() {
        val script = RegexScript(
            placement = listOf(RegexPlacement.AI_OUTPUT, RegexPlacement.USER_INPUT),
            findRegex = "/A/g", replaceString = "<html>card</html>", markdownOnly = true, maxDepth = 0,
        )
        val native = listOf(rule.copy(minDepth = 2))
        val display = messages.regexMessageCopies(native, listOf(script), true)
        assertEquals(listOf("A", "<html>card</html>"), display.map { it.toText() })
        val prompt = script.copy(markdownOnly = false, promptOnly = true, minDepth = 1, maxDepth = 1)
        val request = messages.regexMessageCopies(native, listOf(script, prompt), false)
        assertEquals(listOf("<html>card</html>", "A"), request.map { it.toText() })
    }

    @Test fun injectedMessagesNeverConsumeDepthOrGetReplaced() {
        val injected = UIMessage.user("A").copy(isSynthetic = true)
        val input = listOf(messages.first(), injected, messages.last(), injected)
        val native = rule.copy(minDepth = 2)
        val script = RegexScript(
            placement = listOf(RegexPlacement.USER_INPUT), promptOnly = true,
            findRegex = "/A/g", replaceString = "filtered", minDepth = 1, maxDepth = 1,
        )
        val request = input.regexMessageCopies(listOf(native), listOf(script), false)
        assertEquals(listOf("filtered", "A", "A", "A"), request.map { it.toText() })
        assertEquals(List(4) { "A" }, input.map { it.toText() })
    }

    @Test fun importedCardSnapshotDoesNotReplayEditableRule() {
        val ext = Json.parseToJsonElement(
            """{"regex_scripts":[{"scriptName":"test","findRegex":"A","replaceString":"AA","placement":[2]}]}"""
        ).jsonObject
        assertEquals(1, parseCardRegexScripts(ext).size)
        val embedded = parseCardRegexScripts(ext, skipImported = true)
        assertEquals("AA", messages.regexMessageCopies(listOf(rule), embedded, false).last().toText())
        assertEquals("A", messages.regexMessageCopies(emptyList(), embedded, true).last().toText())
    }
}
