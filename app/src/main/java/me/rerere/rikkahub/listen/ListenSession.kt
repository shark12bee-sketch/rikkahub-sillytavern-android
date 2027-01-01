package me.rerere.rikkahub.listen

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.channels.Channel
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.JsonObject

/** All state transitions are confined to Main. A service owns exactly one bound session. */
internal class ListenSession(private val app: Context) {
    private val store = ListenStore(app)
    private val lyrics = LocalLyrics(app.noBackupFilesDir)
    private var refresh: Channel<Unit>? = null
    private val accountScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutable = MutableStateFlow(ListenState())
    val state = mutable.asStateFlow()
    private var s: ListenState
        get() = mutable.value
        set(value) { mutable.value = value }
    val brain = ListenBrain(app, accountScope, this, ::log)
    private val stream = MutableSharedFlow<ListenEvent>(extraBufferCapacity = 64)
    val events = stream.asSharedFlow()
    private var api: MusicApi? = null
    private var auth: Job? = null
    private var running: Job? = null
    private var channel: Job? = null
    private val gate = ChannelGate()
    private var attemptJob: Job? = null
    private val checkNow = Channel<Unit>(Channel.CONFLATED)
    private var syncAck: CompletableDeferred<Unit>? = null
    private var accept: CompletableDeferred<Boolean>? = null
    private var restored = false
    private val handled = mutableSetOf<String>()
    private var scanning = false
    private var joining: String? = null

    private fun event(signal: ListenSignal, msg: Bubble? = null) {
        val b = s.binding ?: return
        brain.accept(signal, msg)
        stream.tryEmit(ListenEvent(signal, b, s.room?.id, s.playback, s.status, s.connected, msg))
    }

    private fun log(label: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date())
        s = s.copy(logs = (s.logs + "$time  $label").takeLast(100))
    }
    fun clearLogs() { s = s.copy(logs = emptyList()) }

    private fun status(label: String) {
        if (s.status == label) return
        s = s.copy(status = label)
        log(label)
        event(ListenSignal.ConnectionChanged)
    }

    private fun expired(e: Exception) = e is MusicFailure && e.code in setOf(301, 401)
    private fun problem(e: Exception) = if (e is MusicFailure) "接口返回 " + e.code else "网络或响应异常"

    fun restore() {
        if (restored || s.busy) return
        restored = true
        authenticate(false)
    }
    fun login() = authenticate(true)

    private fun authenticate(scan: Boolean) {
        if (s.binding != null || s.busy) return
        auth = accountScope.launch {
            scanning = scan
            s = s.copy(busy = true, accountStatus = if (scan) "正在获取二维码" else "正在检查登录")
            try {
                val client = if (scan) {
                    val fresh = MusicApi()
                    val key = fresh.qrKey()
                    s = s.copy(qr = ListenConfig.web + "/login?codekey=" + key, accountStatus = "请用陪听账号扫码")
                    log("二维码已获取")
                    val success = withTimeoutOrNull(ListenConfig.expiry) {
                        var authorized = false
                        while (!authorized) {
                            delay(ListenConfig.qrPoll)
                            when (fresh.qrCheck(key)) {
                                800 -> return@withTimeoutOrNull false
                                802 -> s = s.copy(accountStatus = "已扫码，请在网易云确认")
                                803 -> authorized = true
                            }
                        }
                        true
                    }
                    if (success != true) {
                        s = s.copy(accountStatus = "二维码已过期，请重新登录")
                        return@launch
                    }
                    fresh
                } else {
                    val saved = withContext(Dispatchers.IO) { store.load() }
                    if (saved == null) {
                        s = s.copy(accountStatus = "未登录")
                        return@launch
                    }
                    legacyPeer = saved.peer
                    s = s.copy(peer = "", autoAccept = false)
                    handled.addAll(saved.recent.split(',').filter { it.isNotEmpty() })
                    saved.client
                }
                scanning = false
                s = s.copy(qr = null, accountStatus = "正在检查登录")
                val identity = client.profile()
                if (scan) {
                    withContext(Dispatchers.IO) { store.save(client, s.peer, false, "") }
                    legacyPeer = ""
                    s = s.copy(peer = "", autoAccept = false)
                    handled.clear()
                }
                api = client
                s = s.copy(account = identity, accountStatus = "已登录")
                brain.bindAccount()
                log("账号验证成功")
            } catch (e: CancellationException) {
                s = s.copy(accountStatus = if (api == null) "未登录" else "已登录")
                throw e
            } catch (e: Exception) {
                restored = false
                s = s.copy(accountStatus = when {
                    s.account != null -> "重新登录失败，仍使用原账号"
                    expired(e) -> "登录已失效，请重新扫码"
                    else -> "登录检查失败，请重试"
                })
                log("登录失败 · " + problem(e))
            } finally {
                scanning = false
                s = s.copy(qr = null, busy = false)
            }
        }
    }

    fun cancelScan() { if (scanning) auth?.cancel() }

    fun logout() {
        if (s.binding != null || s.busy) return
        accountScope.launch {
            s = s.copy(busy = true)
            try {
                withContext(Dispatchers.IO) { store.clear() }
                api = null
                handled.clear()
                s = ListenState()
                log("已清除本机登录")
            } catch (_: Exception) {
                log("清除登录失败，请重试")
            } finally { s = s.copy(busy = false) }
        }
    }

    private var legacyPeer = ""
    fun bindInvitation(plan: RolePlan) {
        val uid = s.account?.uid ?: return
        if (s.binding != null) return
        val same = plan.uid == uid
        s = s.copy(peer = if (same) plan.peer else if (plan.uid.isEmpty()) legacyPeer else "",
            autoAccept = same && plan.auto && plan.peer.validPeer(uid))
    }

    fun saveInvitation(peer: String, enable: Boolean) {
        val client = api ?: return
        val uid = s.account?.uid ?: return
        if (s.binding != null || s.busy || ((enable || peer.isNotEmpty()) && !peer.validPeer(uid))) return
        accountScope.launch {
            s = s.copy(busy = true)
            try {
                brain.invitation(peer, enable)
                s = s.copy(peer = peer, autoAccept = enable)
            } catch (_: Exception) {
                status("邀请设置保存失败，请重新设置主账号")
            } finally { s = s.copy(busy = false) }
        }
    }

    private suspend fun persist(client: MusicApi) {
        val recent = handled.toList().takeLast(30).joinToString(",")
        withContext(Dispatchers.IO) { store.save(client, legacyPeer, false, recent) }
    }

    fun start(conversation: String, assistant: String) {
        val self = s.account ?: return
        if (s.busy || s.binding != null || !s.peer.validPeer(self.uid)) return
        if (!brain.consume(ListenKey(conversation, assistant))) { log("请先检阅一起听设置"); return }
        s = s.copy(binding = Binding(conversation, assistant, self.uid, s.peer), bubbles = emptyList())
        status("正在启动监听")
        try {
            app.startForegroundService(Intent(app, ListenService::class.java))
        } catch (_: Exception) { finish("无法启动前台服务") }
    }

    fun pause() {
        if (s.room == null || s.paused || s.stopping) return
        s = s.copy(paused = true)
        brain.pause()
        status("已暂停监听，保留房间连接")
    }

    fun resume() {
        if (s.binding == null || !s.paused || s.resuming || s.stopping) return
        s = s.copy(resuming = true)
        status("正在验证原房间")
        checkNow.trySend(Unit)
    }

    fun restoreVisit(v: Visit, ending: Boolean = false) {
        if (s.busy || s.binding != null || s.account?.uid != v.uid || api == null || !brain.attach(v)) return
        s = s.copy(binding = Binding(v.chat,v.role,v.uid,v.peer), paused = true, resuming = true,
            pendingRoom = v.room, bubbles = v.lines.takeLast(200).map {
                Bubble(it.id, if (it.own) v.uid else v.peer, it.text, it.time,
                    if (it.own) Delivery.Sent else Delivery.Received, remote = true)
            })
        if (ending) { leave(requireNotNull(s.binding), null); return }
        status("正在验证原房间")
        try { app.startForegroundService(Intent(app, ListenService::class.java)) }
        catch (_: Exception) { finish("无法启动前台服务，仍可恢复") }
    }

    fun runIn(service: CoroutineScope, done: () -> Unit) {
        if (running?.isActive == true) return
        val client = api
        val b = s.binding
        if (client == null || b == null) { done(); return }
        running = service.launch {
            try {
                persist(client)
                poll(client, b)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (expired(e)) {
                    api = null
                    s = s.copy(account = null, accountStatus = "登录失效，请重新扫码")
                    log("登录失效")
                } else log("监听失败 · " + problem(e))
            } finally {
                if (s.binding === b) finish("已停止监听")
                done()
            }
        }
    }

    fun respond(invite: Invite, yes: Boolean) {
        if (!s.stopping && invite === s.invite) accept?.complete(yes)
    }

    private suspend fun poll(client: MusicApi, b: Binding) = coroutineScope {
        var attempts = 0
        var music: Job? = null
        var misses = 0
        var missesAfterAccept = 0
        checkNow.tryReceive()
        while (isActive) {
            try {
                val verifying = s.resuming
                if (verifying && client.profile().uid != b.uid) {
                    log("陪听账号已变化，请重新登录原账号")
                    break
                }
                val room = try {
                    client.status().also { misses = 0 }
                } catch (e: Exception) {
                    if (++misses == 2) { stopChannel() }
                    throw e
                }
                if (room == null) {
                    if (s.room != null || s.pendingRoom != null) { endVisit("房间已结束"); log("房间已结束"); break }
                    if (joining != null && ++missesAfterAccept <= 3) {
                        delay(2000)
                        continue
                    }
                    if (joining != null) log("未确认入房，邀请可能失效")
                    joining = null
                    status("正在监听指定用户的邀请")
                    val inv = client.invitation(b.peer, handled.toSet())
                    if (inv != null) {
                        val automatic = s.autoAllows(inv, System.currentTimeMillis())
                        val yes = if (automatic) true else {
                            val response = CompletableDeferred<Boolean>()
                            accept = response
                            s = s.copy(invite = inv)
                            status("收到邀请，等待确认")
                            val left = inv.time + ListenConfig.expiry - System.currentTimeMillis()
                            withTimeoutOrNull(left) { response.await() }
                        }
                        accept = null
                        s = s.copy(invite = null)
                        if (!handled.add(inv.id)) continue
                        persist(client)
                        ensureActive()
                        if (yes == true && s.binding === b && !s.stopping && inv.allowed(b, System.currentTimeMillis())) {
                            if (automatic) log("自动接受指定账号的邀请")
                            joining = inv.id
                            missesAfterAccept = 0
                            status("确认入房中")
                            client.accept(inv.id, b.peer)
                            continue
                        }
                        log(if (yes == false) "已忽略邀请" else "邀请已过期")
                    }
                } else {
                    val expected = s.room?.id ?: s.pendingRoom ?: joining
                    if (room.id == expected && (room.members.size < 2 || room.members.any { it.uid.isBlank() })) {
                        // An incomplete member snapshot is not proof that the room has ended.
                        if (s.room != null && !s.paused) pause()
                        throw ListenError("房间成员信息暂缺")
                    }
                    if ((expected != null && expected != room.id) || !room.valid(b.uid, b.peer)) {
                        endVisit("房间或成员变化")
                        log("房间或成员不符，已停止收发")
                        break
                    }
                    if (s.room == null) {
                        s = s.copy(room = room)
                        if (handled.add(room.id)) persist(client)
                        joining = null
                        log("房间成员验证通过")
                        if (s.pendingRoom == null) {
                            brain.begin(b, room)
                            event(ListenSignal.RoomJoined)
                        }
                    }
                    if (room.chat != s.room?.chat) { stopChannel() }
                    s = s.copy(room = room)
                    if (room.canChat && channel?.isActive != true) {
                        channel = launch { receive(client, b, room) }
                    }
                    if (music == null) music = launch { followMusic(client, b, room.id) }
                    if (verifying) {
                        val ack = CompletableDeferred<Unit>()
                        syncAck = ack
                        try {
                            refresh?.trySend(Unit)
                            check(withTimeoutOrNull(ListenConfig.confirmTimeout) { ack.await() } != null)
                        } finally { syncAck = null }
                        ensureActive()
                        if (s.binding !== b || s.stopping) break
                        if (brain.resume(b,room)) {
                            s = s.copy(paused = false, resuming = false, pendingRoom = null)
                            if (room.canChat) reconnect() // SDK requests missed history on connect.
                            status("已恢复监听")
                        } else {
                            s = s.copy(resuming = false)
                            status("无法恢复，请检查原对话分支")
                        }
                    } else if (s.paused) status("已暂停监听，保留房间连接")
                    else status(if (!room.canChat) "已入房，聊天室 ID 不可用" else "已入房")
                }
                attempts = 0
                withTimeoutOrNull(if (room == null) ListenConfig.inboxPoll else ListenConfig.roomPoll) { checkNow.receive() }
            } catch (e: Exception) {
                ensureActive()
                if (expired(e)) throw e
                if (s.resuming) s = s.copy(resuming = false)
                status((if (s.paused) "暂时无法确认房间，仍暂停 · " else "连接异常，退避重试 · ") + problem(e))
                withTimeoutOrNull(ListenConfig.retry(attempts++)) { checkNow.receive() }
            }
        }
        music?.cancelAndJoin()
        stopChannel()
    }

    fun importLyrics(song: String, uri: Uri) {
        accountScope.launch {
            try {
                val lines = withContext(Dispatchers.IO) {
                    val bytes = app.contentResolver.openInputStream(uri)!!.buffered().use { input ->
                        val buf = ByteArray(512 * 1024 + 1)
                        var size = 0
                        while (size < buf.size) {
                            val n = input.read(buf, size, buf.size - size)
                            if (n <= 0) break
                            size += n
                        }
                        buf.copyOf(size)
                    }
                    lyrics.save(song, bytes)
                }
                if (s.playback?.song == song) s = s.copy(lyrics = lines)
                log("已保存本地歌词")
            } catch (_: Exception) { log("歌词导入失败，请选择 512 KB 内的 UTF-8 时间轴 LRC") }
        }
    }

    private suspend fun followMusic(client: MusicApi, b: Binding, id: String) = coroutineScope {
        val wake = Channel<Unit>(Channel.CONFLATED)
        refresh = wake
        launch {
            state.first { it.playback != null }
            while (isActive) {
                try {
                    val p = s.playback ?: break
                    client.heartbeat(id, p.copy(progress = p.position(SystemClock.elapsedRealtime())))
                    log("心跳已确认")
                } catch (e: Exception) {
                    ensureActive()
                    log("心跳未确认 · " + problem(e))
                }
                delay(ListenConfig.pulse)
            }
        }
        var failures = 0
        var metadata: Job? = null
        try {
            while (isActive && s.binding === b && s.room?.id == id) {
                val wait = try {
                    val awaiting = syncAck
                    val sample = client.playback(id)
                    val old = s.playback
                    val now = SystemClock.elapsedRealtime()
                    val current = sample.calibrate(old, now)
                    val changed = old?.song != current.song
                    s = s.copy(playback = current, lyrics = if (changed) emptyList() else s.lyrics)
                    brain.playback(current)
                    if (changed) {
                        metadata?.cancel()
                        if (current.song.isNotBlank()) {
                            log("歌曲变化")
                            event(ListenSignal.TrackChanged)
                        }
                    }
                    if (old?.status != current.status) event(ListenSignal.PlaybackStateChanged)
                    if (current.song.isNotBlank() && current.name.isBlank() && metadata?.isActive != true) {
                        metadata = launch {
                            val lines = withContext(Dispatchers.IO) { lyrics.load(current.song) }
                            if (s.lyrics.isEmpty()) s = s.copy(lyrics = lines)
                            try {
                                val detail = client.details(current.song)
                                val latest = s.playback ?: return@launch
                                if (latest.song == current.song) s = s.copy(playback = latest.copy(
                                    name = detail.name, artist = detail.artist, cover = detail.cover, duration = detail.duration))
                                s.playback?.let(brain::playback)
                            } catch (_: Exception) { ensureActive(); log("歌曲详情暂不可用") }
                        }
                    }
                    failures = 0
                    awaiting?.complete(Unit)
                    if (awaiting === syncAck) wake.tryReceive()
                    current.pollDelay(now)
                } catch (e: Exception) {
                    ensureActive()
                    log("播放状态同步失败 · " + problem(e))
                    ListenConfig.retry(failures++)
                }
                if (failures > 0) delay(wait) else withTimeoutOrNull(wait) { wake.receive() }
            }
        } finally {
            if (refresh === wake) refresh = null
            wake.close()
        }
    }

    private suspend fun stopChannel() {
        gate.advance()
        channel?.cancelAndJoin()
        channel = null
        attemptJob = null
        s = s.copy(reception = Reception.Idle)
    }

    fun reconnect() {
        if (s.stopping || channel?.isActive != true || s.room?.canChat != true) return
        log("手动重连气泡通道")
        gate.advance()
        attemptJob?.cancel()
    }

    private suspend fun receive(client: MusicApi, b: Binding, room: Room) = coroutineScope {
        var attempt = 0
        while (isActive) {
            val ticket = gate.advance()
            val job = launch(start = CoroutineStart.LAZY) {
                var connectedAt: Long? = null
                val trace = ChannelTrace(SystemClock::elapsedRealtime, ::log)
                fun current() = isActive && gate.current(ticket, b, room, s)
                s = s.copy(reception = Reception.Connecting)
                log("请求云信凭据")
                try {
                    val login = client.nim()
                    trace.step("云信凭据已获取", "SDK 获取与校验")
                    listenToRoom(app, login, room.chat, brain.historyStart, trace, ::log) { data ->
                        if (current()) when (data.str("kind")) {
                            "connected" -> {
                                connectedAt = SystemClock.elapsedRealtime()
                                s = s.copy(reception = trace.status)
                                event(ListenSignal.ConnectionChanged)
                            }
                            "text" -> incoming(data, b)
                        }
                    }
                } catch (e: Exception) {
                    ensureActive()
                    if (!current()) return@launch
                    trace.failed(channelProblem(e))
                    s = s.copy(reception = trace.status)
                    event(ListenSignal.ConnectionChanged)
                    connectedAt?.let { if (SystemClock.elapsedRealtime() - it >= ListenConfig.pulse) attempt = 0 }
                    val wait = ListenConfig.retry(attempt++)
                    val next = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(System.currentTimeMillis() + wait))
                    log("气泡重连第 $attempt 次 · ${wait / 1000} 秒后 $next")
                    delay(wait)
                }
            }
            attemptJob = job
            job.join()
        }
    }

    private fun incoming(data: JsonObject, b: Binding) {
        val msg = data.bubble(b) { log("过滤气泡 · $it") } ?: return
        if (s.binding !== b || !brain.accepts(b, msg.time)) return
        if (msg.sender != b.uid && msg.sender != b.peer) return
        val echo = if (msg.sender == b.uid) s.bubbles.firstOrNull { it.matchesEcho(msg) } else null
        val next = s.bubbles.received(msg, b.uid)
        if (next === s.bubbles) return
        s = s.copy(bubbles = next)
        if (!s.paused && data.str("history") != "true" && msg.sender == b.peer) {
            event(ListenSignal.UserMessageReceived, msg)
            if (SystemClock.elapsedRealtime() - (s.playback?.checked ?: 0) > 3500L) refresh?.trySend(Unit)
        } else when {
            echo != null -> brain.confirmEcho(echo.id, msg)
            data.str("history") == "true" -> brain.accept(ListenSignal.ConnectionChanged, msg)
            else -> brain.accept(if (msg.sender == b.uid) ListenSignal.OwnMessageConfirmed
                else ListenSignal.UserMessageReceived, msg)
        }
    }

    suspend fun sendReply(text: String, batch: String, b: Binding, room: Room, valid: () -> Boolean): Boolean {
        if (s.paused || !valid() || !room.canChat || text.isBlank() || text.length > ListenConfig.maxText) return false
        return deliver(api ?: return false, text, batch, b, room, valid)
    }

    private suspend fun deliver(client: MusicApi, text: String, batch: String, b: Binding, room: Room, valid: () -> Boolean): Boolean {
        val local = Bubble(UUID.randomUUID().toString(), b.uid, text, System.currentTimeMillis(), Delivery.Pending, batch = batch)
        s = s.copy(bubbles = (s.bubbles + local).takeLast(200))
        var sent = false
        try {
            val fresh = client.status()
            currentCoroutineContext().ensureActive()
            require(fresh?.confirms(room, b) == true && s.binding === b && !s.stopping &&
                s.room?.confirms(room, b) == true && valid())
            client.send(room, text)
            sent = true
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
        } finally {
            if (s.binding === b) {
                val echoed = if (s.bubbles.none { it.id == local.id })
                    s.bubbles.firstOrNull { it.remote && local.matchesEcho(it) } else null
                s = s.copy(bubbles = s.bubbles.map {
                    if (it.id == local.id) it.copy(delivery = if (sent) Delivery.Sent else Delivery.Failed) else it
                })
                if (sent || echoed != null) event(ListenSignal.OwnMessageConfirmed, echoed?.copy(batch = batch) ?: local.copy(delivery = Delivery.Sent))
                log(if (sent) "发送接口已确认" else "发送未确认，未自动重发")
            }
        }
        return sent
    }

    private fun endVisit(reason: String) {
        if (brain.end(reason)) event(ListenSignal.RoomExited)
    }

    fun stop() {
        if (s.binding == null || s.stopping) return
        endVisit("主动结束本次一起听")
        s = s.copy(stopping = true)
        status("正在停止")
        running?.cancel()
        if (running == null) finish("已停止监听")
    }

    // The end endpoint may close the room for both participants. Never call it from service cleanup.
    fun leave(owner: Binding, target: Room?) {
        val client = api ?: return
        val id = target?.id ?: s.pendingRoom ?: return
        if (s.binding !== owner || s.stopping || (s.room?.id ?: s.pendingRoom) != id) return
        s = s.copy(busy = true)
        val task = running
        endVisit("主动退出房间")
        stop()
        accountScope.launch {
            task?.join()
            status("正在确认退出房间")
            try {
                withTimeout(ListenConfig.confirmTimeout) {
                    val current = client.status()
                    if (current != null) {
                        require(current.id == id && current.valid(owner.uid,owner.peer) && client.profile().uid == owner.uid)
                        client.leave(id)
                        check(client.status() == null)
                    }
                }
                status("已退出房间并停止监听")
            } catch (_: Exception) {
                status("监听已停止，退出未确认，请在网易云检查房间")
            } finally {
                s = s.copy(busy = false)
            }
        }
    }

    fun finish(label: String) {
        if (s.binding == null) return
        gate.advance()
        channel?.cancel()
        channel = null
        attemptJob = null
        accept = null
        joining = null
        brain.interrupt()
        status(label)
        s = s.copy(binding = null, reception = Reception.Idle, stopping = false, paused = false, resuming = false, pendingRoom = null, room = null, invite = null,
            playback = null, lyrics = emptyList(), bubbles = emptyList())
        running = null
    }
}
