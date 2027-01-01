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
            ui.waitUntil(5000) { ui.onNodeWithText(text).isDisplayed() }
            ui.onNodeWithText(text).assertIsDisplayed()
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

    @Test fun previousProfileAndPausedArchiveRoundTrip() {
        val role = java.util.UUID.randomUUID().toString()
        val key = ListenKey(java.util.UUID.randomUUID().toString(),role)
        val root = File(context.cacheDir, "listen-test-$role").apply { mkdirs() }
        try {
            val legacy = File(root,"listen-${key.chat}-$role.json")
            val old = """{"plan":{"system":"original","historyCount":0,"historyTokens":0,"rpTokens":1500,"rpMode":"最近轮次"},"summary":"private","path":["a"],"summaryPath":["a"]}"""
            legacy.writeText(old)
            val store = ListenArchive(root)
            val profile = store.profile(role)
            assertEquals("original",profile.plan.system)
            assertEquals(false,profile.plan.includeBubbles)
            assertEquals(0,profile.plan.rpTokens)
            assertEquals("private",store.load(key,listOf("a"),profile.plan).summary)
            assertEquals("",store.load(key.copy(chat=java.util.UUID.randomUUID().toString()),listOf("a"),profile.plan).summary)
            assertEquals("",store.load(key,listOf("b"),profile.plan).summary)
            val v = Visit(key.chat,role,listOf("a"),"r","1","2",1,paused=true,greeted=true,
                lines=listOf(RoomLine(false,"hello",2,"song",1,"m","r","2","1")))
            store.saveVisit(v)
            store.saveRole(role,profile.copy(plan=profile.plan.copy(system="edited",includeBubbles=true)))
            val again = ListenArchive(root)
            val resumed = again.recover { error("archive") }.single()
            assertEquals(null,resumed.ended)
            assertEquals(v.id,resumed.id)
            assertEquals(v.lines,resumed.lines)
            assertEquals(true,resumed.paused && resumed.greeted)
            assertEquals("edited",again.profile(role).plan.system)
            assertEquals(true,again.profile(role).plan.includeBubbles)
            assertEquals(ListenPlan(),again.profile(java.util.UUID.randomUUID().toString()).plan)
            val closed = Timeline(resumed).finish("ended",10,11)!!
            again.saveVisit(closed)
            assertEquals(closed.index(),again.recover { error("archive") }.single())
            assertEquals(closed,again.visit(v.id))
            assertEquals(old,legacy.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun onlyRoleSendsAndPausedRoomStaysVisible() {
        val session = ListenSession(context.applicationContext)
        val b = Binding("chat","role","1","2")
        val room = Room("room","123",listOf(Member("1","角色"),Member("2","主账号")))
        var paused by mutableStateOf(false)
        ui.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().systemBarsPadding()) {
                    RoomView(ListenState(binding=b,room=room,paused=paused,
                        status=if (paused) "已暂停监听" else "已入房"),room,b,session)
                }
            }
        }
        ui.onNodeWithText("发送房间气泡").assertDoesNotExist()
        ui.onNodeWithText("发送").assertDoesNotExist()
        ui.onNodeWithText("暂停监听").assertIsDisplayed()
        ui.runOnIdle { paused = true }
        ui.onNodeWithText("恢复监听").assertIsDisplayed()
        ui.onNodeWithText("已暂停监听").assertIsDisplayed()
        ui.onNodeWithText("主账号").assertIsDisplayed()
    }
}
