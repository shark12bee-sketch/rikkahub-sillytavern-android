package me.rerere.rikkahub.listen

import java.io.IOException
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.*

internal object ListenConfig {
    const val web = "https://music.163.com"
    const val mobile = "https://interface.music.163.com"
    const val sdk = "https://cdn.jsdelivr.net/npm/@yxim/nim-web-sdk@9.21.20/dist/SDK/NIM_Web_SDK.js"
    const val digest = "7156c39e3196c29af60ee33cb4754e62cccaafa213ca9e5b86dbce8172180962"
    // Public music chatroom application identifier. Never a user token.
    const val nimApp = "3a6a3e48f6854dfa4e4464f3bdaec3b4"
    const val qrPoll = 2500L
    const val inboxPoll = 12000L
    const val roomPoll = 8000L
    const val pulse = 30000L
    const val expiry = 300000L
    const val connectTimeout = 30000L
    const val confirmTimeout = 15000L
    const val maxText = 500
    val chatId = Regex("[1-9]\\d{0,19}")
    const val maxDelay = 60000L
    fun retry(n: Int) = (2000L shl n.coerceIn(0, 5)).coerceAtMost(maxDelay)
    // No application logging, cookie jar, redirects, disk cache or automatic replay of sends.
    val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(20, TimeUnit.SECONDS).build()
}

internal class MusicFailure(val code: Int) : IOException()
internal class Identity(val uid: String, val name: String, val avatar: String)
internal class Invite(val id: String, val time: Long, val sender: String) {
    fun allowed(binding: Binding, now: Long) = binding.peer == sender && binding.uid != sender &&
        (sender.toLongOrNull() ?: 0) > 0 && now - time in 0..ListenConfig.expiry
}
internal data class Member(val uid: String, val name: String, val avatar: String = "")
internal data class Room(val id: String, val chat: String, val members: List<Member>) {
    val canChat get() = ListenConfig.chatId.matches(chat)
    fun valid(self: String, peer: String) =
        self != peer && members.size == 2 && members.map { it.uid }.toSet() == setOf(self, peer)

    fun confirms(expected: Room, binding: Binding) =
        id == expected.id && chat == expected.chat && valid(binding.uid, binding.peer)
}
internal data class Playback(
    val song: String, val status: String, val progress: Long?, val updated: Long,
    val name: String = "", val artist: String = "", val duration: Long? = null, val cover: String = "",
    val sequence: String = "", val reported: Long? = progress,
    val anchor: Long = 0L, val checked: Long = 0L
)
internal class NimLogin(val account: String, val token: String)
internal fun JsonObject.str(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
internal fun JsonObject.obj(key: String) = get(key) as? JsonObject ?: JsonObject(emptyMap())
internal fun JsonObject.rows(key: String) = (get(key) as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
internal fun json(text: String) = Json.parseToJsonElement(text).jsonObject

internal fun findInvite(rows: List<JsonObject>, peer: String, now: Long, ignored: Set<String>): Invite? =
    rows.mapNotNull { row ->
        val time = row.str("time").toLongOrNull() ?: return@mapNotNull null
        if (now - time !in 0..ListenConfig.expiry || row.obj("fromUser").str("userId") != peer) return@mapNotNull null
        runCatching {
            val msg = row["msg"] as? JsonObject ?: json(row.str("msg"))
            require(msg.str("type").ifEmpty { row.str("type") }.ifEmpty { msg.str("resType") } == "23")
            var link = msg.obj("generalMsg").str("nativeUrl")
            repeat(2) { link = URLDecoder.decode(link, "UTF-8") }
            require(link.contains("listenTogether", true) || link.contains("listen-together", true))
            val id = Regex("[?&]roomId=([\\w-]{1,128})(?:[&#]|$)").find(link)!!.groupValues[1]
            require(Regex("[?&]inviterId=(\\d+)(?:[&#]|$)").find(link)!!.groupValues[1] == peer)
            Invite(id, time, peer)
        }.getOrNull()
    }.maxByOrNull { it.time }?.takeUnless { it.id in ignored }

internal suspend fun <T> Request.read(block: (Response) -> T): T = suspendCancellableCoroutine { cont ->
    val call = ListenConfig.http.newCall(this)
    cont.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = cont.resumeWith(Result.failure(e))
        override fun onResponse(call: Call, response: Response) {
            cont.resumeWith(runCatching {
                response.use {
                    if (!it.isSuccessful) throw MusicFailure(it.code)
                    block(it)
                }
            })
        }
    })
}

internal class MusicApi(private val device: String = CloudWire.device(), cookie: String = "") {
    private val cookies = cookie.split("; ").filter { it.contains('=') }.associate {
        it.substringBefore('=') to it.substringAfter('=')
    }.toMutableMap()

    fun credentials() = buildJsonObject {
        put("device", device)
        put("cookie", cookies.entries.joinToString("; ") { it.key + "=" + it.value })
    }.toString()

    private suspend fun request(
        path: String, mobile: Boolean = false, qr: Boolean = false,
        params: JsonObjectBuilder.() -> Unit = {},
    ): JsonObject = withContext(Dispatchers.IO) {
        val csrf = cookies["__csrf"].orEmpty()
        val input = buildJsonObject { params(); if (!mobile) put("csrf_token", csrf) }
        val fields = if (mobile) CloudWire.mobile("/api/" + path, input) else CloudWire.web(input)
        val profile = if (mobile) "os=iPhone%20OS; osver=16.2; appver=9.0.90; channel=distribution"
            else "os=pc; appver=3.1.17.204416; channel=netease"
        val url = if (mobile) ListenConfig.mobile + "/eapi/" else ListenConfig.web + "/weapi/"
        val result = Request.Builder().url(url + path)
            .header("Referer", ListenConfig.web + "/")
            .header("User-Agent", if (mobile) "NeteaseMusic 9.0.90/5038 (iPhone; iOS 16.2; zh_CN)" else "Mozilla/5.0")
            .header("Cookie", (listOf(profile, "deviceId=" + device) +
                cookies.map { it.key + "=" + it.value }).joinToString("; "))
            .post(FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build())
            .build().read { response ->
                if (qr) Cookie.parseAll(response.request.url, response.headers).forEach {
                    if (it.name in setOf("MUSIC_U", "__csrf", "NMTID", "MUSIC_A")) cookies[it.name] = it.value
                }
                json(response.body.string())
            }
        val code = result.str("code").toIntOrNull() ?: throw MusicFailure(-1)
        if (code != 200 && !(qr && code in 800..803)) throw MusicFailure(code)
        result
    }

    suspend fun qrKey() = request("login/qrcode/unikey", qr = true) { put("type", 3) }
        .str("unikey").also { require(it.matches(Regex("[\\w-]+"))) }

    suspend fun qrCheck(key: String) = request("login/qrcode/client/login", qr = true) {
        put("key", key); put("type", 3)
    }.str("code").toInt()

    suspend fun profile(): Identity {
        val p = request("w/nuser/account/get").obj("profile")
        val uid = p.str("userId")
        if (uid.toLongOrNull() == null || cookies["MUSIC_U"].isNullOrBlank()) throw MusicFailure(301)
        return Identity(uid, p.str("nickname"), p.str("avatarUrl").replaceFirst("http://", "https://"))
    }

    suspend fun invitation(peer: String, ignored: Set<String>): Invite? {
        val rows = request("msg/private/history") {
            put("userId", peer); put("limit", 30); put("time", 0); put("total", true)
        }.rows("msgs")
        return findInvite(rows, peer, System.currentTimeMillis(), ignored)
    }

    suspend fun accept(room: String, peer: String) {
        request("listen/together/play/invitation/accept", true) {
            put("roomId", room); put("inviterId", peer); put("listenTogetherRefer", "1")
        }
    }

    suspend fun status(): Room? {
        val data = request("listen/together/status/get", true).obj("data")
        if (data.str("inRoom") == "false") return null
        require(data.str("inRoom") == "true")
        val info = data.obj("roomInfo")
        return Room(info.str("roomId").also { require(it.isNotBlank()) }, info.str("chatRoomId"),
            info.rows("roomUsers").map { Member(it.str("userId"), it.str("nickname"), it.str("avatarUrl").replaceFirst("http://", "https://")) })
    }

    suspend fun playback(room: String): Playback {
        val c = request("listen/together/sync/playlist/get", true) { put("roomId", room) }
            .obj("data").obj("playCommand")
        val song = listOf(c.str("targetSongId"), c.str("formerSongId"))
            .firstOrNull { (it.toLongOrNull() ?: 0) > 0 }.orEmpty()
        return Playback(song, c.str("playStatus"), c.str("progress").toLongOrNull()?.takeIf { it >= 0 },
            System.currentTimeMillis(), sequence = c.str("clientSeq"))
    }

    suspend fun details(song: String): Playback {
        val s = request("v3/song/detail") { put("c", "[{\"id\":" + song.toLong() + "}]") }.rows("songs").first()
        return Playback(song, "", null, 0, s.str("name"), s.rows("ar").joinToString("、") { it.str("name") },
            s.str("dt").toLongOrNull(), s.obj("al").str("picUrl").replaceFirst("http://", "https://"))
    }

    suspend fun heartbeat(room: String, p: Playback) {
        request("listen/together/heartbeat", true) {
            put("roomId", room)
            if (p.song.isNotEmpty()) put("songId", p.song)
            p.progress?.let { put("progress", it.toString()) }
            when (p.status.uppercase()) {
                "PLAY", "PLAYING" -> put("playStatus", "playing")
                "PAUSE", "PAUSED" -> put("playStatus", "paused")
            }
        }
    }

    suspend fun leave(id: String) {
        request("listen/together/end/v2", true) { put("roomId", id) }
    }

    suspend fun nim(): NimLogin {
        val d = request("middle/im/token/get").obj("data")
        return NimLogin(d.str("accId").ifBlank { d.str("uid") }, d.str("token")).also {
            require(it.account.isNotBlank() && it.token.isNotBlank())
        }
    }

    suspend fun send(room: Room, text: String) {
        require(room.canChat)
        request("middle/im/chatroom/send") {
            put("chatroomId", room.chat); put("msgType", "0")
            put("clientExt", buildJsonObject { put("bizType", "listenTogether"); put("roomId", room.id) }.toString())
            put("msgBody", buildJsonObject { put("msg", text); put("msgType", 0) }.toString())
        }
    }
}
