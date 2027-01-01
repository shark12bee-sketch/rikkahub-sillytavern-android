package me.rerere.rikkahub.listen

import android.content.Context
import android.os.SystemClock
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
    val profile: RolePlan? = null, val failure: String? = null, val pending: Boolean = false,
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
    val visits = MutableStateFlow<List<Visit>>(emptyList())
    private val processing = mutableSetOf<String>()
    private val archive = ListenArchive(app.noBackupFilesDir)
    private var timeline: Timeline? = null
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

    private suspend fun <T> storage(block: ListenArchive.() -> T) = io.withLock {
        withContext(Dispatchers.IO) { archive.block() }
    }
    private fun enqueue(block: ListenArchive.() -> Unit) {
        scope.launch {
            try { storage(block) }
            catch (_: Exception) { log("一起听本地记录保存失败") }
        }
    }
    private val ready = scope.async {
        try { visits.value = storage { recover() } }
        catch (e: Exception) { ensureActive(); log("一起听记录读取异常，请检查本地存储") }
    }
    suspend fun experience(key: ListenKey, path: List<String>, once: String? = null): String {
        ready.await()
        return visits.value.experience(key,path,once)
    }
    fun updateVisit(v: Visit) {
        visits.value = listOf(v) + visits.value.filterNot { it.id == v.id }
        enqueue { saveVisit(v) }
    }
    fun summarizeVisit(v: Visit, p: ListenPlan, automatic: Boolean = false) {
        if (v.ended == null || !processing.add(v.id)) return
        val key = ListenKey(v.chat, v.role)
        val exit = p.exit
        updateVisit(v.copy(state = "总结中"))
        scope.launch {
            try {
                val c = conversation(key)
                guard(c.assistantId.toString() == key.role && c.id.toString() == key.chat, "对话不可用")
                val settings = store.awaitLoaded()
                val model = p.copy(summaryModel = exit.model).modelFor(settings,c,true)
                val system = UIMessage.system(exit.system + "\n角色：" + settings.getAssistantOf(c).name + "\n" + exit.extra)
                val summary = summarizeParts(v.material()) { input ->
                    val req = RoomRequest(model,listOf(system,UIMessage.user(input)),exit.limit)
                    val result = cleanSummary(complete(c,req,false,valid = { true }) {})
                    guard(result.isNotBlank(),"离房摘要为空")
                    result
                }
                val done = v.copy(memory = summary, enabled = if (v.memory.isEmpty()) exit.inject else v.enabled, state = "已总结")
                updateVisit(done)
                if (automatic && exit.mode == "自动总结并回复" && !v.replied && timeline == null &&
                    session.state.value.binding == null &&
                    chat.resumeListeningStory(c.id,key.role,v.path,v.id,exit.trigger)) {
                    updateVisit(done.copy(replied = true, state = "已请求剧情回复"))
                }
            } catch (e: Exception) {
                updateVisit(v.copy(state = "总结失败：" + summaryFailure(e,true)))
            } finally { processing.remove(v.id) }
        }
    }
    private suspend fun preference(role: String) = storage { profile(role).tool }
    private suspend fun load(key: ListenKey, c: Conversation): ListenRecord {
        guard(c.id.toString() == key.chat && c.assistantId.toString() == key.role, "角色或对话已切换")
        val path = c.branch()
        ready.await()
        val result = storage {
            val record = load(key, path, profile(key.role).plan)
            val legacy = visit("legacy-${key.chat}-${key.role}")
            if (legacy != null && visits.value.none { it.id == legacy.id }) visits.value += legacy
            record
        }
        cache.clear()
        cache[key] = result
        return result
    }
    private fun persist(key: ListenKey, record: ListenRecord, tool: ToolPreference? = null) {
        cache[key] = record
        val pending = state.value?.pending == true
        val profile = state.value?.profile
        enqueue {
            if (tool != null && profile != null) saveRole(key.role, profile)
            saveStory(key, record, pending)
        }
    }
    fun bindAccount() {
        val current = state.value ?: return
        current.profile?.let { session.bindInvitation(it) }
    }
    fun invitation(peer: String, auto: Boolean) {
        val current = state.value ?: return
        val uid = session.state.value.account?.uid ?: return
        val next = current.profile?.copy(uid = uid, peer = peer, auto = auto) ?: return
        state.value = current.copy(profile = next)
        enqueue { saveRole(current.key.role, next) }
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
                val profile = storage { profile(key.role) }
                if (mark == ticket) {
                    state.value = Review(key, record, c.title, s.getAssistantOf(c).name, profile.tool, profile = profile)
                    bindAccount()
                }
            } catch (_: Exception) { log("准备失败，请重新打开对话") }
        }
    }

    fun save(r: Review, summaryEdited: Boolean = false, explicit: Boolean = false) {
        if (state.value?.key != r.key || r.busy || !matches(r.key, r.record)) return
        val record = if (summaryEdited) r.record.copy(summaryPath = conversation(r.key).branch()) else r.record
        val role = r.profile?.copy(plan = record.plan, tool = r.tool, savedAt = if (explicit) System.currentTimeMillis() else r.profile.savedAt)
        state.value = r.copy(record = record, profile = role, failure = null, status = "已保存")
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
        approved = r.key
        state.value = r.copy(record = record, pending = false)
        persist(r.key, record, r.tool)
        usage.value = RoomStats()
        return true
    }
    fun consume(key: ListenKey): Boolean {
        if (approved != key || visits.value.any { it.ended == null && it.chat == key.chat && it.role == key.role }) return false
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
                val profile = storage { profile(key.role) }
                val r = Review(key, record, cutoff.title, store.awaitLoaded().getAssistantOf(cutoff).name, profile.tool, profile = profile,
                    busy = true, pending = true, status = "本轮回复结束后整理剧情")
                state.value = r
                bindAccount()
                chat.getGenerationJobStateFlow(cutoff.id).first()?.join()
                ensureActive()
                guard(matches(key, record), "分支已变化，请重新准备")
                if (record.plan.reuse && record.summary.isNotBlank()) {
                    state.value = r.copy(busy = false, status = "沿用上次摘要，等待检阅")
                } else summarize(r, conversation(key), "", mark)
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
        val rec = r.record.freshRoom()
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
        val cleaned = cleanSummary(text)
        log("总结响应 · 可见正文 ${text.length} 字符 · 清理后 ${cleaned.length} 字符")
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
            val previous = if (moment != null && record.plan.exit.carry) {
                val key = ListenKey(c.id.toString(), c.assistantId.toString())
                val branch = c.branch()
                visits.value.filter { it.belongs(key, branch) && it.memory.isNotBlank() }
                    .maxByOrNull { it.ended ?: 0L }?.memory.orEmpty()
            } else ""
            assembleRoom(s, c, record, moment, extra, listOf(memory,previous).filter { it.isNotBlank() }.joinToString("\n"))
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
            if (request.trimmed > 0) log("模型上下文不足，已省略最早的 ${request.trimmed} 条历史")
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
        if (timeline != null) return
        val t = Timeline(Visit(key.chat, key.role, record.path, room.id, b.uid, b.peer, System.currentTimeMillis()))
        timeline = t
        t.greeted() // consume the one-time join opportunity even when greetings are off
        checkpoint(t)
        interact(b, room, t, record, false)
    }

    private fun interact(b: Binding, room: Room, t: Timeline, record: ListenRecord, resumed: Boolean) {
        val key = ListenKey(b.conversation,b.assistant)
        val epoch = t.value.liveSince
        active = RoomInteraction(this, session, scope, b, room, record.freshRoom(), log,
            current = { conversation(key) }, valid = {
                timeline === t && !t.value.paused && t.value.liveSince == epoch && matches(key, record)
            }, lines = { t.value.lines })
        active?.start(resumed)
    }

    fun pause() {
        val t = timeline ?: return
        t.pause(System.currentTimeMillis())
        active?.stop()
        active = null
        checkpoint(t)
    }

    fun resume(b: Binding, room: Room): Boolean {
        val t = timeline ?: return false
        val key = ListenKey(b.conversation,b.assistant)
        val record = cache[key] ?: return false
        if (!matches(key,record) || !conversation(key).branch().extendsPath(t.value.path) ||
            !t.resume(b,room,System.currentTimeMillis())) return false
        checkpoint(t)
        interact(b,room,t,record,true)
        return true
    }

    // A service or process loss leaves a resumable visit, never a departure.
    fun interrupt() {
        pause()
        timeline?.let { updateVisit(it.value.copy(state = "待恢复")) }
        timeline = null
        lastRequest.value = null
    }

    fun attach(v: Visit): Boolean {
        val key = ListenKey(v.chat,v.role)
        if (timeline != null || v.ended != null || !v.paused || state.value?.key != key ||
            !v.belongs(key,conversation(key).branch()) || visits.value.none { it == v }) return false
        timeline = Timeline(v)
        visits.value = visits.value.filterNot { it.id == v.id }
        return true
    }
    fun endPending(v: Visit) {
        if (attach(v)) end("主动结束本次一起听")
    }
    private fun checkpoint(t: Timeline) {
        val snapshot = t.value
        enqueue { saveVisit(snapshot) }
    }
    fun playback(sample: Playback) {
        val t = timeline ?: return
        val previous = t.value
        t.sample(sample, SystemClock.elapsedRealtime(), System.currentTimeMillis())
        if (previous.tracks.size != t.value.tracks.size || t.value.updated / 30000 != lastCheckpoint / 30000) {
            lastCheckpoint = t.value.updated
            checkpoint(t)
        }
    }
    private var lastCheckpoint = 0L
    fun accepts(b: Binding, time: Long) = timeline?.value?.accepts(b, time) == true
    fun end(reason: String) {
        val t = timeline
        timeline = null
        active?.stop()
        active = null
        lastRequest.value = null
        state.value = null
        val ended = t?.finish(reason, SystemClock.elapsedRealtime(), System.currentTimeMillis()) ?: return
        val key = ListenKey(ended.chat,ended.role)
        val plan = cache[key]?.plan
        val frozen = if (matches(key, ListenRecord(path = ended.path))) ended.copy(path = conversation(key).branch()) else ended
        updateVisit(frozen)
        if (plan != null && plan.exit.mode != "仅保存记录") scope.launch {
            io.withLock { }
            summarizeVisit(frozen, plan, true)
        }
    }
    fun accept(signal: ListenSignal, message: Bubble? = null) {
        val t = timeline ?: return
        if (message == null) {
            if (!t.value.paused) active?.accept(signal,null)
            return
        }
        val v = t.value
        if (message.sender != v.uid && message.sender != v.peer) return
        val play = session.state.value.playback
        val line = RoomLine(message.sender == v.uid, message.text, message.time, play?.song.orEmpty(),
            play?.position(SystemClock.elapsedRealtime()),
            if (message.fallbackId) "${message.time}:${message.text}" else message.id, v.room,v.peer,v.uid)
        if (!t.append(line)) return
        checkpoint(t)
        if (v.mayRespond(message.time)) active?.accept(signal,line)
    }
}
