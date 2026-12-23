package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.mutablePreferencesOf
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantRegex
import me.rerere.rikkahub.data.model.RegexGroup
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class RegexDepthPersistenceTest {
    private val role = AssistantRegex(id = Uuid.random(), findRegex = "role")
    private val global = AssistantRegex(id = Uuid.random(), findRegex = "global")
    private val initial = Settings(
        assistants = listOf(Assistant(regexes = listOf(role))),
        regexGroups = listOf(RegexGroup(regexes = listOf(global))),
    )

    @Test fun roleBoundsSurviveSavingAndClearingWithoutChangingGlobal() {
        val prefs = mutablePreferencesOf().apply { putSettings(initial) }
        val edited = role.copy(minDepth = 2, maxDepth = 7)
        prefs.putSettings(initial.copy(
            assistants = listOf(initial.assistants.single().copy(regexes = listOf(edited))),
        ), persisted = initial)
        val restored = prefs.toSettings()
        assertEquals(edited, restored.assistants.single().regexes.single())
        assertEquals(initial.regexGroups, restored.regexGroups)
        prefs.putSettings(initial, persisted = restored)
        assertEquals(role, prefs.toSettings().assistants.single().regexes.single())
    }

    @Test fun globalBoundsSurviveReloadWithoutChangingRole() {
        val prefs = mutablePreferencesOf().apply { putSettings(initial) }
        for ((min, max) in listOf(0 to 5, 3 to 0, 4 to 4, 0 to 0)) {
            val edited = global.copy(minDepth = min, maxDepth = max)
            prefs.putSettings(initial.copy(
                regexGroups = listOf(initial.regexGroups.single().copy(regexes = listOf(edited))),
            ), persisted = prefs.toSettings())
            val restored = prefs.toSettings()
            assertEquals(edited, restored.regexGroups.single().regexes.single())
            assertEquals(initial.assistants, restored.assistants)
            val script = restored.globalRegexScripts().single()
            assertEquals(min.takeIf { it > 0 }, script.minDepth)
            assertEquals(max.takeIf { it > 0 }, script.maxDepth)
        }
    }
}
