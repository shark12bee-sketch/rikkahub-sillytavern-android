package me.rerere.rikkahub.listen

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.webkit.*
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.Request

// The Web SDK is proprietary. Fetch only the pinned official distribution (no
// account headers), verify even on cache hits, and serve it from an isolated origin.
private suspend fun sdkBytes(context: Context, log: (String) -> Unit) = withContext(Dispatchers.IO) {
    val file = File(context.cacheDir, "listen-" + ListenConfig.digest)
    fun valid(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) } == ListenConfig.digest
    if (file.length() in 1..2_000_000) {
        val cached = runCatching { file.readBytes() }.getOrNull()
        if (cached != null && valid(cached)) {
            withContext(Dispatchers.Main) { log("使用已校验 SDK 缓存") }
            return@withContext cached
        }
    }
    withContext(Dispatchers.Main) { log("正在下载 SDK") }
    val bytes = Request.Builder().url(ListenConfig.sdk).build().read { res ->
        val source = res.body.source()
        require(!source.request(2_000_001))
        source.readByteArray()
    }
    if (!valid(bytes)) throw ChannelFault("SDK 校验失败")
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
  const port = e.ports[0];
  const post = (kind, fields={}) => port.postMessage(JSON.stringify({kind,...fields}));
  const code = err => Number(err && (err.code || err.status)) || 0;
  const down = err => post('down', {code:code(err)});
  const disconnected = err => post('disconnect', {code:code(err)});
  const retry = err => post('retry', {code:code(err)});
  window.addEventListener('error', () => post('jsError'));
  window.addEventListener('unhandledrejection', () => post('promiseError'));
  window.addEventListener('securitypolicyviolation', e => {
    if (!e.blockedURI.includes('statistic')) post('blocked');
  });
  if (!window.SDK || !SDK.NIM || !SDK.Chatroom) return post('sdkError');
  let nim, room;
  window.closeRoom = () => { if (room) room.disconnect(); if (nim) nim.disconnect(); };
  port.onmessage = function begin(evt) {
    port.onmessage = null;
    try {
      const auth = JSON.parse(evt.data);
      const opts = {account:auth.account,token:auth.token,appKey:auth.key,debug:false,
        db:false,https:true,autoConnect:true, onerror:down,ondisconnect:disconnected,onwillreconnect:retry};
      function receive(list, history) {
        if (!Array.isArray(list)) return post('invalid');
        let skipped = 0;
        for (const m of list) {
          if (!m || m.type !== 'text') { skipped++; continue; }
          let sender = String(m.from || '');
          try {
            const parse = v => typeof v === 'string' ? JSON.parse(v) : v;
            const ext = parse(parse(m.custom || '{}').serverExt);
            if (ext && ext.userId) sender = String(ext.userId);
          } catch (_) { post('mapping'); }
          const id = m.idServer && String(m.idServer) !== '0' ? m.idServer : m.idClient;
          post('text',{sender,self:sender===auth.account || String(m.from)===auth.account,history,
            id:String(id || ''),text:typeof m.text==='string'?m.text:'',time:Number(m.time)||0});
        }
        post(history?'history':'live',{count:list.length,skipped});
      }
      post('login');
      nim = SDK.NIM.getInstance({...opts, syncSessionUnread:false,syncFriends:false,
        syncTeams:false,syncRoamingMsgs:false,syncExtraTeamInfo:false,onconnect() {
          post('address');
          nim.getChatroomAddress({chatroomId:auth.chat,done(error,result) {
            if (error || !result || !result.address || !result.address.length) return down(error);
            post('join');
            room = SDK.Chatroom.getInstance({...opts,chatroomId:auth.chat,chatroomAddresses:result.address,
              onmsgs: msgs => receive(msgs,false),
              onconnect() {
                post('connected');
                post('historyRequest');
                function historyBefore(cursor) {
                  const pageSize = 50;
                  room.getHistoryMsgs({timetag:cursor,limit:pageSize,done(err,resp) {
                    if (err || !Array.isArray(resp?.msgs)) return post('historyError',{code:code(err)});
                    const batch = resp.msgs;
                    receive(batch.filter(m => Number(m?.time) >= auth.since),true);
                    const earliest = Math.min(...batch.map(m => Number(m?.time)).filter(t => t > 0));
                    if (batch.length >= pageSize && earliest > auth.since && earliest < cursor)
                      setTimeout(() => historyBefore(earliest),250);
                  }});
                }
                historyBefore(Date.now());
              }});
          }});
        }});
    } catch (_) { post('jsError'); }
  };
  port.start();
  post('ready');
});
</script>
"""

@SuppressLint("SetJavaScriptEnabled")
internal suspend fun listenToRoom(
    context: Context, login: NimLogin, chat: String, since: Long, trace: ChannelTrace,
    log: (String) -> Unit, onEvent: (JsonObject) -> Unit,
): Unit = withContext(Dispatchers.Main.immediate) {
    require(ListenConfig.chatId.matches(chat))
    val sdk = sdkBytes(context, log)
    trace.step("SDK 校验通过", "WebView 初始化")
    val connected = CompletableDeferred<Unit>()
    val ended = CompletableDeferred<String>()
    val web = WebView(context)
    var destroyed = false
    var port: WebMessagePort? = null
    fun fail(reason: String) {
        ended.complete(reason)
        connected.complete(Unit)
    }
    val notices = mutableSetOf<String>()
    fun notice(reason: String) {
        if (!ended.isCompleted && notices.add(reason)) log(reason)
    }
    try {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    val raw = message.message()
                    notice(when {
                        "Content Security Policy" in raw -> "页面策略拦截资源"
                        "WebSocket" in raw -> "WebSocket 连接错误"
                        "ERR_NAME_NOT_RESOLVED" in raw -> "WebView DNS 错误"
                        "Uncaught" in raw -> "脚本运行异常"
                        else -> "WebView 控制台错误"
                    })
                }
                return true
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val uri = request.url
                if (request.isForMainFrame && uri.toString() == "$origin/")
                    return WebResourceResponse("text/html", "UTF-8", page.byteInputStream())
                if (!request.isForMainFrame && uri.toString() == "$origin/nim.js")
                    return WebResourceResponse("application/javascript", "UTF-8", ByteArrayInputStream(sdk))
                val host = uri.host.orEmpty()
                if (!request.isForMainFrame && uri.scheme == "https" &&
                    (host.endsWith(".netease.im") || host.endsWith(".yunxinapi.com"))) return null
                return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), null)
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) fail("页面加载失败 ${error.errorCode}")
                else notice("子资源网络错误 ${error.errorCode}")
            }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                destroyed = true
                fail("WebView 渲染进程退出")
                return true
            }
            override fun onPageFinished(view: WebView, url: String) {
                if (port != null || ended.isCompleted || destroyed) return
                if (url != "$origin/" || web.url != url) return fail("页面来源不符")
                trace.step("本地页面加载完成", "SDK 与端口握手")
                try {
                    val pair = web.createWebMessageChannel()
                    port = pair[0]
                    var authenticated = false
                    pair[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                        override fun onMessage(p: WebMessagePort, message: WebMessage) {
                            if (ended.isCompleted) return
                            val obj = runCatching { json(message.data.orEmpty()) }.getOrNull()
                                ?: return notice("端口消息解析失败")
                            val code = obj.str("code").toIntOrNull()?.takeIf { it in -99999..99999 && it != 0 }
                                ?.let { " · 码 $it" }.orEmpty()
                            when (obj.str("kind")) {
                                "sdkError" -> fail("云信脚本未加载")
                                "ready" -> if (!authenticated) {
                                    trace.step("云信 SDK 已加载，双向端口就绪", "发送云信登录参数")
                                    authenticated = true
                                    val data = buildJsonObject {
                                        put("key", ListenConfig.nimApp); put("token", login.token)
                                        put("account", login.account); put("chat", chat); put("since", since)
                                    }
                                    try { p.postMessage(WebMessage(data.toString())) }
                                    catch (_: Exception) { fail("端口传输失败") }
                                }
                                "login" -> trace.step("开始云信登录", "云信登录")
                                "address" -> trace.step("云信登录成功，获取聊天室地址", "地址获取")
                                "join" -> trace.step("地址已获取，进入聊天室", "进入聊天室")
                                "down" -> fail("SDK 错误$code")
                                "disconnect" -> fail("SDK 连接断开$code")
                                "retry" -> fail("SDK 请求重连$code")
                                "jsError" -> fail("JS 执行异常")
                                "promiseError" -> notice("JS 异步异常")
                                "blocked" -> notice("CSP 拦截子资源")
                                "mapping" -> notice("发送者扩展解析失败，使用云信标识")
                                "invalid" -> notice("气泡回调结构异常")
                                "connected" -> if (!connected.isCompleted) {
                                    trace.connected()
                                    onEvent(obj)
                                    connected.complete(Unit)
                                }
                                "historyRequest" -> log("请求近期气泡")
                                "historyError" -> log("历史请求失败$code")
                                "live", "history" -> {
                                    val label = if (obj.str("kind") == "live") "实时回调" else "历史回调"
                                    log("$label ${obj.str("count").toIntOrNull() ?: 0} 条，跳过非文本 ${obj.str("skipped").toIntOrNull() ?: 0} 条")
                                }
                                "text" -> if (authenticated) onEvent(obj)
                            }
                        }
                    })
                    web.postWebMessage(WebMessage("init", arrayOf(pair[1])), Uri.parse(origin))
                } catch (_: Exception) { fail("无法建立消息端口") }
            }
        }
        trace.step("WebView 已初始化", "本地页面加载")
        web.loadUrl("$origin/")
        if (withTimeoutOrNull(ListenConfig.connectTimeout) { connected.await() } == null)
            throw ChannelFault("连接超时")
        val reason = ended.await()
        yield()
        throw ChannelFault(reason)
    } finally {
        ended.complete("已停止")
        runCatching { port?.close() }
        if (!destroyed) runCatching { web.evaluateJavascript("window.closeRoom && window.closeRoom()", null) }
        web.destroy()
    }
}
