package com.mustard.app.plugin

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 插件运行时：一个插件 = 一个隐藏 WebView，跑插件包里的 `ui/index.html`。
 *
 * 宿主通过 query 把参数传进去（`?url=` / `?action=`），插件用 `window.mustard.*`
 * 调用宿主能力，最后 `mustard.finish(payload)` 交回结果。
 */
object PluginRuntime {

    private const val ORIGIN = "https://mustard.local/"

    /** 一次调用的结果回调 */
    fun interface Callback {
        fun onResult(payload: JSONObject?)
    }

    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newCachedThreadPool()

    // ---------------- 能力层配额（见各 API 的注释） ----------------

    /** `mustard.batch`：单次最多几条、全局并发上限、等全部的硬上限 */
    private const val MAX_BATCH = 20
    private const val BATCH_CONCURRENCY = 4
    private const val BATCH_WAIT_SEC = 180L

    /** `mustard.openWeb`：等用户扫码/滑块的最长时间（超过就回 E_WEB_TIMEOUT 并关掉授权页） */
    private const val OPEN_WEB_TIMEOUT_MS = 300_000L

    /** 用户在授权页里操作时，宿主按这个间隔轮询「还要不要继续等」，而不是直接判插件超时 */
    private const val OPEN_WEB_POLL_MS = 1_000L

    /** 宿主超时后给插件 `onCancel` 收尾的宽限（期间插件若 finish 了，就以插件的结果为准） */
    private const val CANCEL_GRACE_MS = 400L

    /** batch 的并发池：全局 4 条，多个插件同时 batch 也不会把并发抬上去 */
    private val batchPool = Executors.newFixedThreadPool(BATCH_CONCURRENCY)

    /**
     * 跑一次插件。
     *
     * @param plugin  已安装插件
     * @param query   传给插件的参数（如 mapOf("url" to link)）
     * @param host    宿主导航上下文（WebView 需要 Activity context 才能正常渲染/取 Cookie）
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun run(
        host: Context,
        plugin: PluginManifest,
        query: Map<String, String>,
        timeoutSec: Int = plugin.timeoutSec,
        callback: Callback
    ) {
        val finished = AtomicBoolean(false)
        val bridge = PluginBridge(host.applicationContext, plugin) { payload ->
            if (finished.compareAndSet(false, true)) {
                main.post { callback.onResult(payload) }
            }
        }

        val web = WebView(host)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        bridge.attach(web)

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                val url = request.url.toString()
                if (!url.startsWith(ORIGIN)) return null
                val path = url.removePrefix(ORIGIN).substringBefore('?')
                return serveAsset(host, plugin, path)
            }
        }

        val q = query.entries.joinToString("&") { (k, v) ->
            "$k=" + java.net.URLEncoder.encode(v, "UTF-8")
        }
        val entry = ORIGIN + "ui/index.html" + if (q.isBlank()) "" else "?$q"
        web.loadUrl(entry)

        // 宿主超时：插件如果正停在 openWeb 的授权页等用户操作，那不算「插件卡住」——
        // 轮询等它（授权页自己有 5 分钟硬上限），直到超出「插件超时 + 5 分钟」这条硬死线才收摊。
        // 收摊分两步：先叫插件的 onCancel（给它收尾/自己 finish 的机会），宽限 [CANCEL_GRACE_MS]
        // 再交付「超时」并销毁 WebView。宽限期内插件 finish 了就以插件的结果为准。
        val hardDeadline = System.currentTimeMillis() + timeoutSec * 1000L + OPEN_WEB_TIMEOUT_MS
        fun arm(delayMs: Long) {
            main.postDelayed({
                if (finished.get()) return@postDelayed
                if (bridge.hasOpenWeb() && System.currentTimeMillis() < hardDeadline) {
                    arm(OPEN_WEB_POLL_MS)
                    return@postDelayed
                }
                bridge.notifyCancel("timeout")
                main.postDelayed({
                    if (finished.compareAndSet(false, true)) {
                        callback.onResult(null)
                        bridge.destroy()
                    }
                }, CANCEL_GRACE_MS)
            }, delayMs)
        }
        arm(timeoutSec * 1000L)
    }


    /**
     * 注入到插件页面的 `window.mustard` 门面。
     *
     * ★ 老 API（request / device / session / setting / log / finish）的名字、入参、返回**一个字都没动**，
     *   失败形状仍是 `{__error, message}` —— 现有插件全是按这个判断失败的。
     * ★ 新 API 也走同一条桥（参数与返回值都是 JSON 字符串），但失败统一成
     *   `{ok:false, error:{code, message}}`：新插件想区分「没权限」还是「请求挂了」都能拿到 code。
     */
    private val FACADE = """
<script>
(function () {
  if (window.mustard) return;
  var N = window.mustardNative;
  if (!N) return;
  function call(name, arg) {
    try { return JSON.parse(N[name](JSON.stringify(arg || {})) || '{}'); }
    catch (e) { return { __error: 'E_BRIDGE', message: String(e) }; }
  }
  window.mustard = {
    request: function (o) { return Promise.resolve(call('request', o)); },
    device: function (o) { return Promise.resolve(call('device', o)); },
    session: function () { try { return JSON.parse(N.session() || '{}'); } catch (e) { return {}; } },
    setting: function (k) { try { return N.setting(k); } catch (e) { return ''; } },
    log: function (m) { try { N.log(String(m)); } catch (e) {} },
    finish: function (p) { try { N.finish(JSON.stringify(p || {})); } catch (e) {} },

    /* ---- 进度与取消 ---- */
    progress: function (o) {
      try { N.progress(JSON.stringify(o || {})); } catch (e) {}
      return { ok: true };
    },
    onCancel: function (cb) {
      window.__mustardOnCancel = (typeof cb === 'function') ? cb : null;
      return { ok: true };
    },

    /* ---- 插件私有 KV（需要 kv 权限，256KB/插件） ---- */
    kv: {
      get: function (k) { return call('kvGet', { key: String(k) }); },
      set: function (k, v) { return call('kvSet', { key: String(k), value: v }); },
      remove: function (k) { return call('kvRemove', { key: String(k) }); },
      keys: function () { return call('kvKeys', {}); }
    },

    /* ---- WebView 能力 ---- */
    webviewEval: function (o) { return Promise.resolve(call('webviewEval', o)); },
    openWeb: function (o) { return Promise.resolve(call('openWeb', o)); },

    /* ---- 下载（交给宿主下载器） ---- */
    download: function (o) { return Promise.resolve(call('download', o)); },

    /* ---- 批量请求（并发上限 4，单条失败不影响其它） ---- */
    batch: function (list) { return Promise.resolve(call('batch', { requests: list })); }
  };
})();
</script>
"""

    /** 把插件包里的文件当作 `https://mustard.local/` 下的资源提供 */
    private fun serveAsset(context: Context, plugin: PluginManifest, path: String): WebResourceResponse? {
        val dir = java.io.File(java.io.File(context.filesDir, "plugins"), plugin.id)
        val file = java.io.File(dir, path.ifBlank { "ui/index.html" })
        if (!file.exists() || !file.canonicalPath.startsWith(dir.canonicalPath)) return null
        val mime = when (file.extension.lowercase()) {
            "html", "htm" -> "text/html"
            "js" -> "application/javascript"
            "css" -> "text/css"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            else -> "application/octet-stream"
        }
        val bytes = if (mime == "text/html") {
            val html = String(file.readBytes(), Charsets.UTF_8)
            // ★ 只注入一次：以前先替 `<head>` 再替 `<script`，两处都会命中 ⇒ FACADE 被插两遍
            //   （靠它自己的 `if (window.mustard) return` 兜住了，但等于白跑一遍脚本）。
            val injected = if (html.contains("<head>", ignoreCase = true)) {
                html.replaceFirst("<head>", "<head>" + FACADE, ignoreCase = true)
            } else {
                html.replaceFirst("<script", FACADE + "<script")
            }
            injected.toByteArray()
        } else file.readBytes()
        return WebResourceResponse(mime, "utf-8", ByteArrayInputStream(bytes))
    }

    /**
     * JS 桥。方法名与插件里 `window.mustard.*` 一一对应。
     *
     * 权限模型：未声明即拒绝。老能力 `request:<domain>` / `session` / `login` / `download` / `webview`；
     * 能力层新增 `kv`（KV）/ `eval`（隐藏 WebView 求值）/ `web`（可见 WebView 抓 Cookie），
     * 名字集中定义在 [PluginPermissions]。
     *
     * 返回约定：老 API `request` 失败仍是 `{__error, message}`（老插件按它判断，不能改）；
     * 能力层 API（与 [batch] 的每一条）失败统一 `{ok:false, error:{code, message}}`，
     * 权限缺失一律 `E_PERM`，不会出现「静默失败」。
     */
    class PluginBridge(
        private val context: Context,
        private val plugin: PluginManifest,
        private val onFinish: (JSONObject?) -> Unit
    ) {
        private var web: WebView? = null
        @Volatile private var closed = false

        /** 正在等用户的 openWeb 请求 id（宿主超时/取消时要把这些授权页一起关掉） */
        private val openWebIds: MutableSet<String> = ConcurrentHashMap.newKeySet<String>()

        fun attach(webView: WebView) {
            web = webView
            webView.addJavascriptInterface(this, "mustardNative")
        }

        private fun requirePerm(perm: String) {
            if (!plugin.has(perm)) throw SecurityException("插件未声明权限 $perm")
        }

        // ---------------- 供 JS 调用的方法 ----------------

        @JavascriptInterface
        fun request(argsJson: String): String {
            val args = runCatching { JSONObject(argsJson) }.getOrDefault(JSONObject())
            return try {
                requirePerm("request")
                val url = args.optString("url")
                val host = runCatching { URL(url).host }.getOrNull().orEmpty()
                require(plugin.allowsHost(host)) { "域名不在白名单：$host" }
                doRequest(url, args)
            } catch (e: Throwable) {
                JSONObject().put("__error", "E_FAIL").put("message", e.message ?: "请求失败").toString()
            }
        }

        @JavascriptInterface
        fun device(argsJson: String): String {
            val args = runCatching { JSONObject(argsJson) }.getOrDefault(JSONObject())
            val fields = args.optJSONArray("fields")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it) }
            } ?: listOf("androidId", "brand", "model", "sdk", "screenW", "screenH")
            val out = JSONObject()
            val resolver = context.contentResolver
            fields.forEach { f ->
                out.put(
                    f,
                    when (f) {
                        "androidId" -> android.provider.Settings.Secure.getString(resolver, android.provider.Settings.Secure.ANDROID_ID).orEmpty()
                        "brand" -> android.os.Build.BRAND
                        "manufacturer" -> android.os.Build.MANUFACTURER
                        "model" -> android.os.Build.MODEL
                        "device" -> android.os.Build.DEVICE
                        "sdk" -> android.os.Build.VERSION.SDK_INT
                        "osVersion" -> android.os.Build.VERSION.RELEASE
                        "screenW" -> context.resources.displayMetrics.widthPixels
                        "screenH" -> context.resources.displayMetrics.heightPixels
                        "density" -> context.resources.displayMetrics.density
                        "xunleiDeviceId" -> runCatching { com.mustard.app.data.network.XunleiDeviceFingerprint.deviceId() }.getOrDefault("")
                        "xunleiPeerId" -> runCatching { com.mustard.app.data.network.XunleiDeviceFingerprint.peerId() }.getOrDefault("")
                        "xunleiDeviceSign" -> runCatching { com.mustard.app.data.network.XunleiDeviceFingerprint.deviceSign() }.getOrDefault("")
                        else -> ""
                    }
                )
            }
            return out.toString()
        }

        @JavascriptInterface
        fun session(): String {
            val acc = PluginAccounts.active(context, plugin.id)
            val out = org.json.JSONObject()
                .put("cookie", acc?.cookie.orEmpty())
                .put("accountId", acc?.id.orEmpty())
                .put("label", acc?.label.orEmpty())
            // ★ extra 里存的是登录时抓到的 token/deviceId 等（JSON 字符串）：展开到顶层，
            //   否则插件读到的是「字符串里的 JSON」，取不到 token（迅雷取直链会一直 NEED_LOGIN）
            val extra = acc?.extra.orEmpty()
            if (extra.isNotBlank()) {
                runCatching { org.json.JSONObject(extra) }.getOrNull()?.let { e ->
                    e.keys().forEach { k -> out.put(k, e.opt(k)) }
                    out.put("extra", extra)
                }
            }
            return out.toString()
        }

        @JavascriptInterface
        fun setting(key: String): String =
            PluginStore.setting(context, plugin.id, key)
                ?: plugin.settings.firstOrNull { it.key == key }?.default.orEmpty()

        @JavascriptInterface
        fun log(message: String) {
            android.util.Log.d("MustardPlugin/${plugin.id}", message)
        }

        @JavascriptInterface
        fun finish(payloadJson: String) {
            if (closed) return
            closed = true
            val payload = runCatching { JSONObject(payloadJson) }.getOrNull()
            onFinish(payload)
            main.post { runCatching { web?.destroy() } }
        }

        // ---------------- 能力层：KV / WebView / 下载 / 批量 / 进度 ----------------
        //
        // 约定：参数与返回值都是 JSON 字符串；失败统一 `{ok:false, error:{code,message}}`。
        // 老 API `request` 的历史失败形状 `{__error, message}` 保持不动（老插件按它判断）。

        /** 读插件 KV：`{key}` → `{ok:true, value:<JSON 值>}`（没有该 key 时 value 为 null） */
        @JavascriptInterface
        fun kvGet(argsJson: String): String = respond(PluginPermissions.KV) {
            val key = jsonOf(argsJson).optString("key")
            if (key.isBlank()) return@respond fail("E_ARGS", "缺少 key")
            PluginKv.get(context, plugin.id, key)
        }

        /** 写插件 KV：`{key, value}` → `{ok:true, bytes:n}`；超 256KB 回 `E_QUOTA`（旧数据不动） */
        @JavascriptInterface
        fun kvSet(argsJson: String): String = respond(PluginPermissions.KV) {
            val args = jsonOf(argsJson)
            val key = args.optString("key")
            if (key.isBlank()) return@respond fail("E_ARGS", "缺少 key")
            // value 必须是「能被 JSON 表示的」东西：JS 那边 JSON.stringify 会把函数/undefined 丢掉，
            // 到这里就是「根本没有 value 这个字段」——直接报错，别写成 null 让插件以为存上了。
            if (!args.has("value")) return@respond fail("E_ARGS", "缺少 value（值必须可 JSON 序列化）")
            PluginKv.set(context, plugin.id, key, args.opt("value"))
        }

        /** 删插件 KV：`{key}` → `{ok:true, removed:true|false}` */
        @JavascriptInterface
        fun kvRemove(argsJson: String): String = respond(PluginPermissions.KV) {
            val key = jsonOf(argsJson).optString("key")
            if (key.isBlank()) return@respond fail("E_ARGS", "缺少 key")
            PluginKv.remove(context, plugin.id, key)
        }

        /** 列插件 KV 的 key：`{ok:true, keys:[...]}` */
        @JavascriptInterface
        fun kvKeys(argsJson: String): String = respond(PluginPermissions.KV) {
            PluginKv.keys(context, plugin.id)
        }

        /**
         * 隐藏 WebView 跑脚本：`{url, script, waitMs}` → `{ok:true, value:"<脚本返回值>"}`。
         *
         * 限制：整次调用硬超时 30s（[PluginWebHost.EVAL_TIMEOUT_MS]），`waitMs` 上限 20s；
         * url 的主机必须在 `request:` 白名单里；脚本抛异常回 `E_EVAL`，页面打不开回 `E_PAGE_ERROR`。
         */
        @JavascriptInterface
        fun webviewEval(argsJson: String): String = respond(PluginPermissions.EVAL) {
            val args = jsonOf(argsJson)
            val url = args.optString("url")
            if (url.isBlank()) return@respond fail("E_ARGS", "缺少 url")
            val host = runCatching { URL(url).host }.getOrNull().orEmpty()
            if (!plugin.allowsHost(host)) return@respond fail("E_DOMAIN", "域名不在白名单：$host")
            val script = args.optString("script")
            if (script.isBlank()) return@respond fail("E_ARGS", "缺少 script")
            PluginWebHost.eval(context, url, script, args.optLong("waitMs", 0L))
        }

        /**
         * 打开可见 WebView 让用户操作（扫码/滑块）：`{url, domains?, title?}`。
         *
         * 用户点「完成」→ `{ok:true, cookies:{<domain>:<cookie>}, cookie:"拼好的一整串"}`；
         * 用户返回 → `{ok:false, canceled:true}`；等满 5 分钟 → `E_WEB_TIMEOUT`。
         * domains 缺省取 url 的主机；每个 domain 都必须在 `request:` 白名单里（防插件借用户之手读别的站 Cookie）。
         */
        @JavascriptInterface
        fun openWeb(argsJson: String): String = respond(PluginPermissions.WEB) {
            val args = jsonOf(argsJson)
            val url = args.optString("url")
            if (url.isBlank()) return@respond fail("E_ARGS", "缺少 url")
            val host = runCatching { URL(url).host }.getOrNull().orEmpty()
            if (!plugin.allowsHost(host)) return@respond fail("E_DOMAIN", "域名不在白名单：$host")

            val domains = ArrayList<String>()
            args.optJSONArray("domains")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val d = arr.optString(i).trim()
                    if (d.isNotBlank()) domains.add(d)
                }
            }
            if (domains.isEmpty()) domains.add(host)
            var badDomain: String? = null
            domains.forEach { d ->
                val h = if (d.startsWith("http://") || d.startsWith("https://")) {
                    runCatching { URL(d).host }.getOrNull().orEmpty()
                } else {
                    d
                }
                if (badDomain == null && !plugin.allowsHost(h)) badDomain = d
            }
            if (badDomain != null) return@respond fail("E_DOMAIN", "domains 里的 $badDomain 不在白名单")

            // 没有前台 Activity 时拉起授权页会被系统拦下（Android 10+ 后台启动限制）：
            // 与其让插件干等 5 分钟，不如立刻回一个明确的错误。
            if (com.mustard.app.data.network.video.HeadlessWebView.currentActivity() == null) {
                return@respond fail("E_WEB", "应用不在前台，无法打开授权页")
            }

            val requestId = java.util.UUID.randomUUID().toString()
            val latch = CountDownLatch(1)
            val holder = AtomicReference<JSONObject>()
            PluginWebBus.register(requestId) { result ->
                holder.set(result)
                latch.countDown()
            }
            openWebIds.add(requestId)
            try {
                val intent = Intent(context, PluginWebActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(PluginWebActivity.EXTRA_REQUEST_ID, requestId)
                    .putExtra(PluginWebActivity.EXTRA_URL, url)
                    .putExtra(PluginWebActivity.EXTRA_TITLE, args.optString("title").ifBlank { plugin.name })
                    .putStringArrayListExtra(PluginWebActivity.EXTRA_DOMAINS, domains)
                context.startActivity(intent)
            } catch (t: Throwable) {
                PluginWebBus.deliver(requestId, fail("E_WEB", "打不开授权页：" + (t.message ?: "未知错误")))
            }
            val done = latch.await(OPEN_WEB_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            openWebIds.remove(requestId)
            if (!done) {
                PluginWebBus.close(requestId)
                return@respond fail("E_WEB_TIMEOUT", "等待用户操作超时（${OPEN_WEB_TIMEOUT_MS / 1000 / 60} 分钟）")
            }
            holder.get() ?: fail("E_WEB", "授权页没有返回结果")
        }

        /**
         * 把直链交给宿主下载器：`{url, filename?, headers?}` → `{ok:true, taskId:n}`。
         *
         * 需要 `download` 权限，且 url 主机在 `request:` 白名单里；带 `session` 权限时会自动补当前账号 Cookie
         * （插件自己给了 Cookie 头就不覆盖）。宿主下载器没就绪（应用没进主界面）时回 `E_NO_HOST`。
         */
        @JavascriptInterface
        fun download(argsJson: String): String = respond(PluginPermissions.DOWNLOAD) {
            val args = jsonOf(argsJson)
            val url = args.optString("url")
            if (url.isBlank()) return@respond fail("E_ARGS", "缺少 url")
            val host = runCatching { URL(url).host }.getOrNull().orEmpty()
            if (!plugin.allowsHost(host)) return@respond fail("E_DOMAIN", "域名不在白名单：$host")

            val headers = LinkedHashMap<String, String>()
            args.optJSONObject("headers")?.let { obj ->
                obj.keys().forEach { k ->
                    val v = obj.optString(k)
                    if (k.isNotBlank() && v.isNotBlank()) headers[k] = v
                }
            }
            if (plugin.has(PluginPermissions.SESSION) &&
                headers.keys.none { it.equals("Cookie", ignoreCase = true) }
            ) {
                val cookie = PluginAccounts.cookieForActive(context, plugin.id)
                if (cookie.isNotBlank()) headers["Cookie"] = cookie
            }
            if (!PluginDownloads.isReady) {
                return@respond fail("E_NO_HOST", "宿主下载器未就绪（应用主界面没起来时不可用）")
            }
            val taskId = runBlocking { PluginDownloads.enqueue(url, args.optString("filename"), headers) }
            JSONObject().put("ok", true).put("taskId", taskId).put("url", url)
        }

        /**
         * 批量请求：`{requests:[{url, method?, headers?, body?, as?, timeoutSec?}, ...]}` → `{ok:true, results:[...]}`。
         *
         * 并发上限 4（全局共享，多个插件一起 batch 也不会加码），单次最多 [MAX_BATCH] 条，
         * 全部完成最多等 [BATCH_WAIT_SEC] 秒；**某一条失败只影响它自己**，其余照常返回。
         * 结果里每条成功是 `{ok:true, status, headers, body}`，失败是 `{ok:false, error:{code,message}}`。
         */
        @JavascriptInterface
        fun batch(argsJson: String): String = respond(PluginPermissions.REQUEST) {
            val args = jsonOf(argsJson)
            val requests = args.optJSONArray("requests")
                ?: return@respond fail("E_ARGS", "缺少 requests 数组")
            val count = requests.length()
            if (count == 0) return@respond JSONObject().put("ok", true).put("results", JSONArray())
            if (count > MAX_BATCH) {
                return@respond fail("E_ARGS", "batch 单次最多 $MAX_BATCH 条，本次 $count 条")
            }
            // ★ 结果先放定长数组、最后再拼 JSONArray：JSONArray.put(index, …) 在「index > 当前长度」时
            //   会抛 IndexOutOfRange，并发写各个下标时正好会踩到，所以不拿它当并发容器用。
            val slot = arrayOfNulls<JSONObject>(count)
            val latch = CountDownLatch(count)
            for (i in 0 until count) {
                val item = requests.optJSONObject(i)
                try {
                    batchPool.execute {
                        val one = try {
                            if (item == null) fail("E_ARGS", "第 ${i + 1} 条不是对象") else requestOne(item)
                        } catch (t: Throwable) {
                            fail("E_FAIL", t.message ?: "请求失败")
                        }
                        synchronized(slot) { slot[i] = one }
                        latch.countDown()
                    }
                } catch (t: Throwable) {
                    // 线程池拒绝（理论上不会）：这一条算失败，别把整批卡死
                    synchronized(slot) { slot[i] = fail("E_FAIL", t.message ?: "任务被拒绝") }
                    latch.countDown()
                }
            }
            val allDone = latch.await(BATCH_WAIT_SEC, TimeUnit.SECONDS)
            val results = JSONArray()
            synchronized(slot) {
                for (i in 0 until count) {
                    results.put(
                        slot[i] ?: fail("E_TIMEOUT", "第 ${i + 1} 条等到 ${BATCH_WAIT_SEC}s 仍未完成")
                    )
                }
            }
            val out = JSONObject().put("ok", true).put("results", results)
            if (!allDone) out.put("partial", true)
            out
        }

        /** 上报进度：只落宿主日志（控制台能看到），不参与结果 */
        @JavascriptInterface
        fun progress(argsJson: String) {
            val args = jsonOf(argsJson)
            val done = args.optInt("done", 0)
            val total = args.optInt("total", 0)
            val text = args.optString("text")
            android.util.Log.i("MustardPlugin/${plugin.id}", "progress $done/$total $text")
        }

        // ---------------- 能力层：宿主侧辅助 ----------------

        /** 有没有 openWeb 正在等用户（有的话宿主超时要让路，见 [PluginRuntime.run]） */
        fun hasOpenWeb(): Boolean = openWebIds.isNotEmpty()

        /**
         * 宿主超时/取消：先关掉还开着的授权页，再叫插件的 `mustard.onCancel(cb)`。
         * 插件可以在这里自己 `finish`（有结果总比「超时」有用），宿主会等 [CANCEL_GRACE_MS] 再收摊。
         */
        fun notifyCancel(reason: String) {
            openWebIds.forEach { PluginWebBus.close(it) }
            val arg = JSONObject().put("reason", reason).toString()
            main.post {
                if (closed) return@post
                runCatching {
                    web?.evaluateJavascript("window.__mustardOnCancel&&window.__mustardOnCancel($arg);", null)
                }
            }
        }

        /** 宿主收摊：销毁 WebView（主线程）。[notifyCancel] 之后再调 */
        fun destroy() {
            main.post { runCatching { web?.destroy() } }
        }

        /** batch 的单条：权限/白名单与 [request] 同口径，但失败用统一的 `{ok:false,error}` */
        private fun requestOne(item: JSONObject): JSONObject {
            if (!plugin.has(PluginPermissions.REQUEST)) return fail("E_PERM", "插件未声明权限 request")
            val url = item.optString("url")
            if (url.isBlank()) return fail("E_ARGS", "缺少 url")
            val host = runCatching { URL(url).host }.getOrNull().orEmpty()
            if (!plugin.allowsHost(host)) return fail("E_DOMAIN", "域名不在白名单：$host")
            return JSONObject(doRequest(url, item)).put("ok", true)
        }

        private fun jsonOf(raw: String): JSONObject =
            runCatching { JSONObject(raw) }.getOrDefault(JSONObject())

        private fun fail(code: String, message: String): JSONObject =
            JSONObject().put("ok", false)
                .put("error", JSONObject().put("code", code).put("message", message))

        /** 统一包裹：权限缺失 → `E_PERM`，抛异常 → `E_FAIL`。任何情况下都不会「静默失败」 */
        private fun respond(perm: String?, block: () -> JSONObject): String {
            return try {
                if (perm != null) requirePerm(perm)
                block().toString()
            } catch (e: SecurityException) {
                fail("E_PERM", e.message ?: "缺少权限 $perm").toString()
            } catch (e: Throwable) {
                fail("E_FAIL", e.message ?: "调用失败").toString()
            }
        }

        // ---------------- 宿主侧请求实现 ----------------

        /** 插件自己是否已经给了某个请求头（大小写不敏感、空值不算） */
        private fun hasHeader(headers: JSONObject?, name: String): Boolean {
            if (headers == null) return false
            val keys = headers.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key.equals(name, ignoreCase = true) && headers.optString(key).isNotBlank()) return true
            }
            return false
        }

        private fun doRequest(url: String, args: JSONObject): String {
            val method = args.optString("method", "GET").uppercase()
            val timeout = args.optInt("timeoutSec", 20).coerceIn(1, 120) * 1000
            val headers = args.optJSONObject("headers")
            val body = args.optString("body")
            val asJson = args.optString("as", "text") == "json"

            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = timeout
            conn.readTimeout = timeout
            conn.instanceFollowRedirects = true
            conn.requestMethod = method
            conn.setRequestProperty("User-Agent", plugin.ua.ifBlank { "Mozilla/5.0 (Linux; Android 14) Mustard/2.0" })
            headers?.keys()?.forEach { k -> conn.setRequestProperty(k, headers.optString(k)) }
            // ★ 分段/流式：`range: "bytes=0-1023"` 透传成 Range 头（206 + content-range 由下面回传）。
            //   插件自己在 headers 里写了 Range 就以它为准 —— 同一个头设两次，后设的会盖掉前一个。
            val range = args.optString("range")
            if (range.isNotBlank() && !hasHeader(headers, "Range")) {
                conn.setRequestProperty("Range", range)
            }
            // 带上插件登录态（session 权限）
            // ★ 插件自己给了 Cookie 头就不再覆盖：插件最清楚自己要哪几个字段（小红书插件就会把
            //   session().cookie 显式写进请求头）。以前是无条件覆盖，插件写的 Cookie 会被宿主
            //   静默替换成账号表里那份，排障时从请求上看不出差别，等于白写。
            if (plugin.has("session") && !hasHeader(headers, "Cookie")) {
                // 多账号：带「当前生效账号」的 Cookie
                val cookie = PluginAccounts.cookieForActive(context, plugin.id)
                if (cookie.isNotBlank()) conn.setRequestProperty("Cookie", cookie)
            }
            if (method != "GET" && body.isNotBlank()) {
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray()) }
            }

            val code = conn.responseCode
            // 响应头（插件要拿 Set-Cookie / x-captcha-token 这类东西）
            val respHeaders = JSONObject()
            conn.headerFields.forEach { (k, v) ->
                if (k != null && v != null && v.isNotEmpty()) {
                    respHeaders.put(k, v.joinToString("\n"))
                    if (k.equals("Set-Cookie", ignoreCase = true)) {
                        val cookies = v.mapNotNull { it.substringBefore(';').takeIf { c -> c.contains('=') } }
                        if (cookies.isNotEmpty()) respHeaders.put("set-cookie", cookies.joinToString("; "))
                    }
                }
            }
            // ★ 206 分段请求要把 content-range 原样交回插件：`headerFields` 的键在
            //   HttpURLConnection 各实现里大小写不统一（"Content-Range" / "content-range" 都出现过），
            //   这里额外压一个小写别名，插件读 `r.headers['content-range']` 一定拿得到。
            runCatching {
                val contentRange = conn.getHeaderField("content-range")
                    ?: conn.getHeaderField("Content-Range")
                if (!contentRange.isNullOrBlank()) respHeaders.put("content-range", contentRange)
            }
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            conn.disconnect()

            val bodyValue: Any = if (asJson) {
                runCatching { JSONObject(text) }.getOrNull() ?: JSONArray()
            } else text

            return JSONObject()
                .put("status", code)
                .put("headers", respHeaders)
                .put("body", bodyValue)
                .toString()
        }
    }
}
