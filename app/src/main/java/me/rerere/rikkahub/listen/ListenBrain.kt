package me.rerere.rikkahub.listen

import android.content.Context
import android.util.AtomicFile
import java.io.File
import kotlin.uuid.Uuid
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.data.repository.memoryId
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.service.ChatService
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

internal data class ListenKey(val chat: String, val role: String)
internal data class Review(
    val key: ListenKey, val record: ListenRecord, val title: String, val role: String,
    val tool: ToolPreference, val busy: Boolean = false, val status: String = "",
    val failure: String? = null, val pending: Boolean = false,
)
internal data class RoomStats(val requests: Int = 0, val tokens: Int? = null)

internal class ListenBrain(
    private val app: Context, private val scope: CoroutineScope,
    private val session: ListenSession, private val log: (String) -> Unit,
) : KoinComponent {
    private val store by inject<SettingsStore>()
    private val chat by inject<ChatService>()
    private val providers by inject<ProviderManager>()
    private val memories by inject<MemoryRepository>()
    val settings get() = store.settingsFlow
    private val codec = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val io = Mutex()
    private val cache = linkedMapOf<ListenKey, ListenRecord>()
    private val state = MutableStateFlow<Review?>(null)
    val review = state.asStateFlow()
    private val usage = MutableStateFlow(RoomStats())
    val stats = usage.asStateFlow()
    val lastRequest = MutableStateFlow<RoomRequest?>(null)
    private var preparing: Job? = null
    private var active: RoomInteraction? = null
    private var ticket = 0
    private var approved: ListenKey? = null

    private fun file(name: String): AtomicFile {
        require(name.matches(Regex("[a-fA-F0-9-]+")))
        return AtomicFile(File(app.noBackupFilesDir, "listen-$name.json"))
    }
    private fun write(name: String, data: String) {
        val target = file(name)
        val stream = target.startWrite()
        try { stream.write(data.toByteArray()); target.finishWrite(stream) }
        catch (e: Exception) { target.failWrite(stream); throw e }
    }
    private suspend fun preference(role: String) = withContext(Dispatchers.IO) {
        val f = file(role)
        if (f.baseFile.exists()) codec.decodeFromString<ToolPreference>(f.readFully().decodeToString()) else ToolPreference()
    }
    private suspend fun load(key: ListenKey, c: Conversation): ListenRecord {
        guard(c.id.toString() == key.chat && c.assistantId.toString() == key.role, "角色或对话已切换")
        val saved = cache[key] ?: withContext(Dispatchers.IO) {
            val f = file(key.chat + "-" + key.role)
            if (f.baseFile.exists()) codec.decodeFromString<ListenRecord>(f.readFully().decodeToString()) else ListenRecord()
        }
        val path = c.branch()
        if (cache.size >= 4 && key !in cache) cache.remove(cache.keys.first())
        return (if (path.extendsPath(saved.path) && path.extendsPath(saved.summaryPath)) saved
            else ListenRecord(plan = saved.plan)).copy(path = path).also { cache[key] = it }
    }
    private fun persist(key: ListenKey, record: ListenRecord, tool: ToolPreference? = null) {
        cache[key] = record
        scope.launch {
            try {
                io.withLock {
                    withContext(Dispatchers.IO) {
                        write(key.chat + "-" + key.role, codec.encodeToString(ListenRecord.serializer(), record))
                        if (tool != null) write(key.role, codec.encodeToString(ToolPreference.serializer(), tool))
                    }
                }
            } catch (_: Exception) { log("一起听配置或历史保存失败") }
        }
    }
    fun watch(key: ListenKey) = chat.getConversationFlow(Uuid.parse(key.chat))
    private fun conversation(key: ListenKey) = watch(key).value
    private fun matches(key: ListenKey, record: ListenRecord): Boolean {
        val c = conversation(key)
        return c.id.toString() == key.chat && c.assistantId.toString() == key.role &&
            c.messageNodes.size >= record.path.size && record.path.indices.all {
                c.messageNodes[it].currentMessage.id.toString() == record.path[it]
            }
    }

    fun open(key: ListenKey, force: Boolean = false) {
        if (session.state.value.binding != null) return
        val old = state.value
        if (!force && old?.key == key && matches(key, old.record)) return
        if ((old?.busy == true || old?.pending == true) && old.key != key) return
        preparing?.cancel()
        state.value = null
        val mark = ++ticket
        preparing = scope.launch {
            try {
                val s = store.awaitLoaded()
                val c = conversation(key)
                val record = load(key, c)
                val pref = preference(key.role)
                if (mark == ticket) state.value = Review(key, record, c.title, s.getAssistantOf(c).name, pref)
            } catch (_: Exception) { log("准备失败，请重新打开对话") }
        }
    }

    fun save(r: Review, summaryEdited: Boolean = false) {
        if (state.value?.key != r.key || r.busy || !matches(r.key, r.record)) return
        val record = if (summaryEdited) r.record.copy(summaryPath = conversation(r.key).branch()) else r.record
        state.value = r.copy(record = record, failure = null, status = "已保存")
        persist(r.key, record, r.tool)
    }

    fun cancel() {
        ticket++
        preparing?.cancel()
        approved = null
        state.value = null
    }

    fun approve(r: Review): Boolean {
        if (state.value != r || r.busy || !matches(r.key, r.record)) return false
        val record = r.record.copy(path = conversation(r.key).branch())
        persist(r.key, record, r.tool)
        approved = r.key
        state.value = r.copy(record = record, pending = false)
        usage.value = RoomStats()
        return true
    }
    fun consume(key: ListenKey): Boolean {
        if (approved != key) return false
        approved = null
        return cache[key]?.let { matches(key, it) } == true
    }

    suspend fun tool(c: Conversation): Tool? {
        val key = ListenKey(c.id.toString(), c.assistantId.toString())
        val pref = runCatching { preference(key.role) }.getOrNull()?.takeIf { it.enabled } ?: return null
        return Tool(name = "start_listen_together", description = pref.description.ifBlank { TOOL_DESC },
            parameters = { InputSchema.Obj(properties = buildJsonObject {}, required = emptyList()) },
            execute = {
                val result = withContext(Dispatchers.Main.immediate) { requestPreparation(key) }
                listOf(UIMessagePart.Text(result))
            })
    }

    private fun requestPreparation(key: ListenKey): String {
        val room = session.state.value
        if (room.binding != null) return when {
            room.binding.conversation != key.chat || room.binding.assistant != key.role -> "其他对话正在使用一起听。"
            room.room != null -> "已确认进入一起听房间。"
            else -> "已启动监听，尚未入房。"
        }
        if (preparing?.isActive == true) return "已有准备任务，请勿重复调用。"
        if (state.value?.pending == true) return "已有待检阅任务，尚未入房。"
        val cutoff = conversation(key)
        val mark = ++ticket
        preparing = scope.launch {
            try {
                val record = load(key, cutoff)
                val pref = preference(key.role)
                val r = Review(key, record, cutoff.title, store.awaitLoaded().getAssistantOf(cutoff).name, pref,
                    busy = true, pending = true, status = "本轮回复结束后整理剧情")
                state.value = r
                chat.getGenerationJobStateFlow(cutoff.id).first()?.join()
                ensureActive()
                guard(matches(key, record), "分支已变化，请重新准备")
                if (record.plan.reuse && record.summary.isNotBlank()) {
                    state.value = r.copy(busy = false, status = "沿用上次摘要，等待检阅")
                } else summarize(r, cutoff, "", mark)
            } catch (e: Exception) { ensureActive(); preparationError(key, e) }
        }
        return "已创建一起听准备任务，回复结束后整理剧情。尚未监听或入房，请用户打开＋菜单的一起听检阅并确认。"
    }

    fun generate(r: Review, extra: String) {
        if (r.busy || state.value != r || !matches(r.key, r.record)) return
        val snapshot = conversation(r.key)
        val mark = ++ticket
        state.value = r.copy(busy = true, status = "正在整理剧情", failure = null)
        preparing = scope.launch {
            try { summarize(r, snapshot, extra, mark) }
            catch (e: Exception) { ensureActive(); preparationError(r.key, e) }
        }
    }

    private fun preparationError(key: ListenKey, e: Exception) {
        val reason = summaryFailure(e)
        log(reason)
        state.value?.takeIf { it.key == key }?.let {
            state.value = it.copy(status = "", failure = reason, busy = false)
        }
    }

    // A preview is a read-only snapshot. It never enters the generation queue or saves drafts.
    suspend fun preview(r: Review, c: Conversation, summary: Boolean, extra: String): String {
        guard(matches(r.key, r.record), "分支已变化，请重新打开")
        val account = session.state.value
        val rec = r.record.copy(history = r.record.history.filter {
            it.uid == account.account?.uid && it.peer == account.peer
        })
        val req = request(c, rec, if (summary) null else Moment(Trigger.Join, null, emptyList()), extra)
        return withContext(Dispatchers.Default) { req.preview() }
    }

    private suspend fun summarize(r: Review, c: Conversation, extra: String, mark: Int) {
        guard(c.branch().extendsPath(r.record.path), "分支已变化，请重新打开")
        val rec = r.record.copy(path = c.branch())
        val req = request(c, rec, null, extra)
        val text = try {
            complete(c, req, false, valid = { matches(r.key, rec) }) {}
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            throw ListenError(summaryFailure(e, modelStage = true))
        }
        val cleaned = cleanStory(text)
        guard(cleaned.isNotBlank(), if (text.isBlank()) "模型未返回正文，请检查模型和输出上限"
            else "清理后摘要为空，请让模型直接输出纯文字")
        if (mark != ticket) return
        guard(matches(r.key, rec), "分支已变化，结果未采用")
        val output = rec.copy(summary = cleaned, summaryPath = c.branch())
        state.value = r.copy(record = output, busy = false, status = "摘要已更新，等待检阅", failure = null)
        persist(r.key, output)
    }

    suspend fun request(c: Conversation, record: ListenRecord, moment: Moment?, extra: String = ""): RoomRequest {
        val s = store.awaitLoaded()
        return withContext(Dispatchers.Default) {
            val a = s.getAssistantOf(c)
            val memory = if (record.plan.memory && a.enableMemory && !a.useGlobalMemory)
                memories.getFiles(a.memoryId).joinToString("\n") { it.content } else ""
            assembleRoom(s, c, record, moment, extra, memory)
        }
    }

    suspend fun complete(c: Conversation, request: RoomRequest, count: Boolean, proactive: Boolean = false,
        valid: () -> Boolean, started: () -> Unit): String =
        listeningLane.secondary(proactive) {
            val s = store.awaitLoaded()
            val m = request.model
            val provider = m.findProvider(s.providers) ?: throw ListenError("供应商不可用")
            val impl = providers.getProviderByType(provider)
            val params = TextGenerationParams(model = m, maxTokens = request.maxTokens,
                customHeaders = m.customHeaders, customBody = m.customBodies)
            guard(valid(), "对话或房间已变化，请求已取消")
            if (count) {
                lastRequest.value = request
                usage.value = usage.value.copy(requests = usage.value.requests + 1)
            }
            val result = withTimeout(90000) {
                if (s.getAssistantOf(c).streamOutput) {
                    val handler = StreamChunkHandler(m)
                    var list = listOf(UIMessage.assistant(""))
                    impl.streamText(provider, request.messages, params).collect { chunk ->
                        if (chunk is StreamChunk.TextDelta && chunk.text.isNotEmpty()) started()
                        list = handler.handle(list, chunk)
                    }
                    list.last()
                } else {
                    val response = impl.generateText(provider, request.messages, params)
                    started()
                    response.message.copy(usage = response.usage)
                }
            }
            if (count) result.usage?.let { usage.value = usage.value.copy(tokens = (usage.value.tokens ?: 0) + it.totalTokens) }
            guard(result.parts.none { it !is UIMessagePart.Text && it !is UIMessagePart.Reasoning }, "模型返回非文本内容")
            result.plain()
        }

    fun begin(b: Binding, room: Room) {
        val key = ListenKey(b.conversation, b.assistant)
        val record = cache[key] ?: return
        active?.stop()
        active = RoomInteraction(this, session, scope, b, room, record.copy(
            history = record.history.filter { it.uid == b.uid && it.peer == b.peer }), log,
            current = { conversation(key) }, valid = { matches(key, record) },
            save = { updated ->
                val other = record.history.filterNot { it.uid == b.uid && it.peer == b.peer }
                persist(key, updated.copy(history = other + updated.history))
            })
        active?.start()
    }
    fun end() {
        active?.stop()
        active = null
        lastRequest.value = null
        state.value = null
    }
    fun accept(signal: ListenSignal, message: Bubble? = null) { active?.accept(signal, message) }
}
