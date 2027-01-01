package me.rerere.rikkahub.listen

import android.os.SystemClock
import kotlin.random.Random
import kotlinx.coroutines.*
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.transformers.forPromptRegexes
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.getAssistantOf

internal class RoomInteraction(
    private val brain: ListenBrain, private val session: ListenSession, parent: CoroutineScope,
    private val owner: Binding, private val room: Room, private var record: ListenRecord,
    private val log: (String) -> Unit, private val current: () -> Conversation,
    private val valid: () -> Boolean, private val save: (ListenRecord) -> Unit,
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val p = record.plan
    private val pending = mutableListOf<RoomLine>()
    private var messageMoment: Moment? = null
    private var proactive: Moment? = null
    private var worker: Job? = null
    private var timer: Job? = null
    private var song: Job? = null
    private var debounce: Job? = null
    private var version = 0L
    private var lastSpoke = -1_000_000_000L
    private var generating: Job? = null
    private var kind: Trigger? = null
    private var hasText = false
    private val state get() = session.state.value

    private fun alive() = scope.isActive && state.binding === owner && !state.stopping &&
        state.room?.let { it.id == room.id && it.valid(owner.uid, owner.peer) } == true && valid()

    private fun snapshot(trigger: Trigger): Moment {
        val playback = state.playback
        return Moment(trigger, playback?.copy(progress = playback.position(SystemClock.elapsedRealtime())),
            state.lyrics, version = version)
    }

    fun start() {
        if (!p.ai) return
        if (p.greet) scope.launch {
            delay(1800)
            if (pending.isEmpty() && worker?.isActive != true) offer(snapshot(Trigger.Join))
        }
        schedule()
    }

    private fun schedule(seconds: Int? = null) {
        if (!p.timer || !p.ai) return
        timer?.cancel()
        timer = scope.launch {
            val interval = seconds ?: Random.nextInt(p.minSeconds, maxOf(p.minSeconds, p.maxSeconds) + 1)
            delay(interval * 1000L)
            offer(snapshot(Trigger.Timer))
            schedule()
        }
    }

    fun stop() { scope.cancel() }

    fun accept(signal: ListenSignal, msg: Bubble?) {
        if (msg == null && signal != ListenSignal.TrackChanged) return
        if (!alive()) return
        if (msg != null) {
            val own = msg.sender == owner.uid
            if (!own && msg.sender != owner.peer) return
            val snap = snapshot(Trigger.Reply)
            val line = RoomLine(own, msg.text, msg.time, snap.playback?.song.orEmpty(), snap.playback?.progress,
                if (msg.fallbackId) "${msg.time}:${msg.text}" else msg.id, room.id, owner.peer, owner.uid)
            if (record.history.any { it.id == line.id && it.room == line.room && it.own == own }) return
            record = record.copy(history = (record.history + line).sortedBy { it.time })
            save(record)
            if (own) { lastSpoke = SystemClock.elapsedRealtime(); return }
            if (!p.ai || signal != ListenSignal.UserMessageReceived) return
            proactive = null
            if (kind != Trigger.Reply) generating?.cancel()
            if (pending.isEmpty()) messageMoment = snap
            pending += line
            debounce?.cancel()
            debounce = scope.launch {
                delay(p.delayMs.toLong())
                debounce = null
                pump()
            }
        } else if (signal == ListenSignal.TrackChanged) {
            version++
            song?.cancel()
            if (kind == Trigger.Song && !hasText) generating?.cancel()
            if (version > 1 && p.ai && p.comment && Random.nextInt(100) < p.chance) song = scope.launch {
                delay(2500)
                offer(snapshot(Trigger.Song))
            }
        }
    }

    private fun offer(moment: Moment) {
        if (!alive() || pending.isNotEmpty() || kind == Trigger.Reply) return
        proactive = moment
        pump()
    }

    private fun pump() {
        if (worker?.isActive == true) return
        worker = scope.launch {
            while (alive()) {
                val next = if (pending.isNotEmpty()) {
                    if (debounce != null) break
                    val data = messageMoment!!.copy(messages = pending.toList())
                    pending.clear()
                    data
                } else {
                    val event = proactive ?: break
                    proactive = null
                    if (SystemClock.elapsedRealtime() - lastSpoke < p.cooldown * 1000L) continue
                    if (event.kind == Trigger.Song && event.version != version) continue
                    event
                }
                kind = next.kind
                hasText = false
                generating = scope.launch {
                    try { generate(next) }
                    catch (e: TimeoutCancellationException) { log("一起听模型请求超时") }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { log((e as? ListenError)?.reason ?: "模型请求或解析失败，未发送原文") }
                }
                generating?.join()
                kind = null
            }
        }
    }

    private suspend fun generate(moment: Moment) {
        val c = current()
        val request = brain.request(c, record, moment)
        if (!alive()) return
        val raw = brain.complete(c, request, true, moment.kind != Trigger.Reply, valid = {
            alive() && (moment.kind != Trigger.Song || moment.version == version)
        }) { hasText = true }
        if (!alive()) return
        val settings = brain.settings.value
        val rules = settings.displaySetting.customThought.rules
        val answer = withContext(Dispatchers.Default) {
            parseAnswer(raw, p, moment.kind == Trigger.Song,
                rules.filter { it.enabled }.flatMap { listOf(it.startTag, it.endTag) }) { text ->
                if (p.regex != "继承") text else {
                    val a = settings.getAssistantOf(c)
                    listOf(UIMessage.assistant(text)).forPromptRegexes(settings, a, a.modeInjectionIds).single().plain()
                }
            }
        }
        val selected = answer.select(moment.kind, version - moment.version)
        if (selected.isEmpty()) log(if (answer.messages.isEmpty()) "角色保持沉默" else "已跳过失效的切歌评价")
        selected.forEachIndexed { index, text ->
            if (index > 0) delay(p.gapMs.toLong())
            if (!alive() || selected != answer.select(moment.kind, version - moment.version)) return
            if (!session.sendReply(text, owner, state.room ?: return) { alive() && selected == answer.select(moment.kind, version - moment.version) }) return
        }
        answer.wake?.let { schedule(it) }
    }
}
