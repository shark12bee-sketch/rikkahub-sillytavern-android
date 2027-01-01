package me.rerere.rikkahub.listen

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ListenReviewUiTest {
    @get:Rule val ui = createComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun snapshot(name: String) {
        val bitmap = ui.onRoot().captureToImage().asAndroidBitmap()
        val folder = File(context.getExternalFilesDir(null), "listen-review").apply { mkdirs() }
        File(folder, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun localPreviewAndSettingsAreDistinct() {
        val assistant = Assistant(name = "测试角色")
        val model = Model(modelId = "example-long-model-name")
        val settings = Settings(assistants = listOf(assistant), assistantId = assistant.id,
            providers = listOf(ProviderSetting.OpenAI(models = listOf(model))), chatModelId = model.id)
        val chat = Conversation(assistantId = assistant.id, messageNodes = emptyList())
        val review = Review(ListenKey(chat.id.toString(), assistant.id.toString()),
            ListenRecord(plan = ListenPlan(ai = true, rpMode = "最近轮次"), summary = "约好今晚一起听歌。"),
            "周末约定", assistant.name, ToolPreference(), failure = "模型请求超时")
        val session = ListenSession(context.applicationContext)
        val state = ListenState(account = Identity("111", "测试", ""), peer = "222222", autoAccept = true)
        var configure by mutableStateOf(false)
        val requests = mutableListOf<Boolean>()
        ui.setContent {
            MaterialTheme {
                Surface(color = Color(0xffebf4ff)) {
                    Column(Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 16.dp)) {
                        Text(if (configure) "一起听设置" else "一起听", Modifier.height(56.dp).padding(top = 12.dp),
                            style = MaterialTheme.typography.titleLarge)
                        ReviewContent(session, review, state, configure, settings, chat, {}, {}, {}) { _, summary, _ ->
                            requests.add(summary)
                            if (summary) "summary-only" else "room-only"
                        }
                    }
                }
            }
        }
        val title = ui.onNodeWithText("请求预览")
        title.assertHasNoClickAction()
        snapshot("review")
        fun expand(name: String, text: String) {
            ui.onNodeWithText(name).performScrollTo().assertHasClickAction().performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(text).performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("模型请求超时", substring = true).assertExists()
        }
        expand("总结请求", "summary-only")
        expand("入房请求", "room-only")
        ui.onNodeWithText("summary-only").assertDoesNotExist()
        snapshot("preview")
        ui.onNodeWithText("入房请求").performScrollTo().performClick()
        ui.onNodeWithText("room-only").assertDoesNotExist()
        ui.runOnIdle { assertEquals(listOf(true, false), requests); configure = true }
        ui.onNodeWithText("角色与模型").assertHasNoClickAction()
        ui.onNodeWithText("保存设置").assertIsDisplayed()
        snapshot("settings")
        ui.onNodeWithText("模型与系统提示词").performClick()
        ui.onNodeWithText("允许 AI 自动回复主账号气泡").assertExists()
        ui.onNodeWithText("模型与系统提示词").performClick()
        ui.onNodeWithText("允许 AI 自动回复主账号气泡").assertDoesNotExist()
    }
}
