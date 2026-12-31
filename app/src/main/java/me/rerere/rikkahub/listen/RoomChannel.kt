package me.rerere.rikkahub.listen

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.webkit.*
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.Request

// The Web SDK is proprietary. Fetch only the pinned official distribution (no
// account headers), verify even on cache hits, and serve it from an isolated origin.
private suspend fun sdkBytes(context: Context) = withContext(Dispatchers.IO) {
    val file = File(context.cacheDir, "listen-" + ListenConfig.digest)
    fun valid(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) } == ListenConfig.digest
    if (file.length() in 1..2_000_000) file.readBytes().takeIf(::valid)?.let { return@withContext it }
    val bytes = Request.Builder().url(ListenConfig.sdk).build().read { res ->
        val source = res.body.source()
        require(!source.request(2_000_001))
        source.readByteArray()
    }
    require(valid(bytes))
    runCatching { file.writeBytes(bytes) }
    bytes
}

private const val origin = "https://listen.invalid"
private const val page = """
<!doctype html><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'self' 'unsafe-inline' https://*.netease.im; connect-src https://*.netease.im https://*.yunxinapi.com wss:">
<script src="/nim.js"></script><script>
window.addEventListener('message', function start(e) {
  if (!e.ports || !e.ports[0]) return;
  window.removeEventListener('message', start);
  const port = e.ports[0], auth = JSON.parse(e.data);
  const post = (kind, fields={}) => port.postMessage(JSON.stringify({kind,...fields}));
  console.log = console.info = console.debug = console.warn = console.error = () => {};
  let stage = 'login';
  const down = () => post('down', {stage});
  function receive(list, history) {
    for (const m of list || []) {
      if (m.type !== 'text' || !m.text) continue;
      let sender = String(m.from || '');
      try {
        const custom = typeof m.custom === 'string' ? JSON.parse(m.custom) : m.custom;
        const ext = typeof custom.serverExt === 'string' ? JSON.parse(custom.serverExt) : custom.serverExt;
        if (ext.userId) sender = String(ext.userId);
      } catch (_) {}
      post('text', {sender, self: String(m.from) === auth.account, history,
        id: String(m.idServer && String(m.idServer) !== '0' ? m.idServer : m.idClient || ''),
        text: m.text, time: Number(m.time)});
    }
  }
  try {
    const opts = {account: auth.account, token: auth.token, appKey: auth.key,
      debug: false, db: false, https: true, onerror: down, ondisconnect: down, onwillreconnect: down};
    let room;
    const nim = SDK.NIM.getInstance({...opts, syncSessionUnread:false, syncFriends:false,
      syncTeams:false, syncRoamingMsgs:false, syncExtraTeamInfo:false, onconnect() {
        stage = 'address';
        nim.getChatroomAddress({chatroomId:auth.chat, done(error,result) {
          if (error || !result || !result.address) return down();
          stage = 'join';
          room = SDK.Chatroom.getInstance({...opts, chatroomId:auth.chat, chatroomAddresses:result.address,
            onmsgs: msgs => receive(msgs, false),
            onconnect() {
              stage = 'live';
              post('connected');
              room.getHistoryMsgs({timetag:Date.now(), limit:50, done(err,resp) {
                if (err || !resp) return post('historyError');
                receive(resp.msgs, true);
                post('history');
              }});
            }});
        }});
      }});
    window.closeRoom = () => { if (room) room.disconnect(); nim.disconnect(); };
  } catch (_) { down(); }
});
</script>
"""

@SuppressLint("SetJavaScriptEnabled")
internal suspend fun listenToRoom(
    context: Context, login: NimLogin, chat: String, onEvent: (JsonObject) -> Unit,
) = withContext(Dispatchers.Main.immediate) {
    require(ListenConfig.chatId.matches(chat))
    val sdk = sdkBytes(context)
    val connected = CompletableDeferred<Unit>()
    val ended = CompletableDeferred<Unit>()
    val web = WebView(context)
    var port: WebMessagePort? = null
    try {
        web.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage) = true
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val uri = request.url
                if (uri.toString() == "$origin/nim.js")
                    return WebResourceResponse("application/javascript", "UTF-8", ByteArrayInputStream(sdk))
                val host = uri.host.orEmpty()
                if (uri.scheme == "https" && (host.endsWith(".netease.im") || host.endsWith(".yunxinapi.com"))) return null
                return WebResourceResponse("text/plain", "UTF-8", null)
            }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                ended.complete(Unit)
                connected.complete(Unit)
                return true
            }
            override fun onPageFinished(view: WebView, url: String) {
                if (port != null || ended.isCompleted || url != "$origin/") return
                val pair = web.createWebMessageChannel()
                port = pair[0]
                pair[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                    override fun onMessage(p: WebMessagePort, message: WebMessage) {
                        if (ended.isCompleted) return
                        val obj = runCatching { json(message.data.orEmpty()) }.getOrNull() ?: return
                        when (obj.str("kind")) {
                            "down" -> { onEvent(obj); ended.complete(Unit); connected.complete(Unit) }
                            "connected" -> { connected.complete(Unit); onEvent(obj) }
                            "text", "history", "historyError" -> if (connected.isCompleted) onEvent(obj)
                        }
                    }
                })
                val data = buildJsonObject {
                    put("key", ListenConfig.nimApp); put("token", login.token)
                    put("account", login.account); put("chat", chat)
                }
                web.postWebMessage(WebMessage(data.toString(), arrayOf(pair[1])), Uri.parse(origin))
            }
        }
        web.loadDataWithBaseURL("$origin/", page, "text/html", "UTF-8", null)
        if (withTimeoutOrNull(ListenConfig.connectTimeout) { connected.await() } == null) throw IOException()
        ended.await()
    } finally {
        ended.complete(Unit)
        runCatching { port?.close() }
        runCatching { web.evaluateJavascript("window.closeRoom && window.closeRoom()", null) }
        web.destroy()
    }
}
