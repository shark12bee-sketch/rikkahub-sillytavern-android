package me.rerere.rikkahub.listen

import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlinx.serialization.json.JsonObject

internal enum class Reception { Idle, Connecting, Live, Retry }

internal class ChannelTrace(private val clock: () -> Long, private val log: (String) -> Unit) {
    private val start = clock()
    private var last = start
    private var completed = "开始"
    private var waiting = "云信凭据"
    var status = Reception.Connecting
        private set

    fun step(label: String, next: String) {
        val now = clock()
        log("$label · ${now - last}ms / 累计 ${now - start}ms")
        completed = label
        waiting = next
        last = now
    }

    fun connected() {
        step("聊天室长连接已建立", "接收消息")
        status = Reception.Live
    }

    fun failed(reason: String) {
        status = Reception.Retry
        log("$waiting · $reason · 上一步 $completed · 累计 ${clock() - start}ms")
    }
}

internal class ChannelFault(val detail: String) : Exception()

internal fun channelProblem(e: Exception): String = when (e) {
    is ChannelFault -> e.detail
    is MusicFailure -> "接口错误 ${e.code}"
    is UnknownHostException -> "DNS 解析失败"
    is SSLException -> "TLS 连接失败"
    is SocketTimeoutException -> "网络超时"
    is ConnectException -> "网络连接失败"
    is java.io.IOException -> "网络读写失败"
    is IllegalArgumentException -> "响应格式不符"
    else -> "初始化异常"
}

// A retry, including a manual retry of the same room, invalidates every older callback.
internal class ChannelGate {
    private var generation = 0L
    fun advance() = ++generation
    fun current(ticket: Long, owner: Binding, expected: Room, state: ListenState) =
        ticket == generation && !state.stopping && state.binding === owner &&
            state.room?.confirms(expected, owner) == true
}

internal fun JsonObject.bubble(b: Binding, reject: (String) -> Unit): Bubble? {
    val text = str("text")
    val sender = if (str("self") == "true") b.uid else str("sender")
    val time = str("time").toLongOrNull()
    if (sender.isBlank()) { reject("缺少发送者"); return null }
    if (text.isBlank()) { reject("空文本"); return null }
    if (time == null || time <= 0) { reject("时间无效"); return null }
    val id = str("id").takeUnless { it.isEmpty() || it == "0" }
    return Bubble(id ?: java.util.UUID.randomUUID().toString(), sender, text, time,
        if (sender == b.uid) Delivery.Sent else Delivery.Received, remote = true, fallbackId = id == null)
}
