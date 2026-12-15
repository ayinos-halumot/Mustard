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
import com.mustard.app.data.network.HttpClients
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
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
        // 调用记录（PluginCallLog）：唯一记录点，四类动作都在这里落账。
        val startedAt = System.currentTimeMillis()
        val action = actionOf(query)
        val bridge = PluginBridge(host.applicationContext, plugin) { payload ->
            if (finished.compareAndSet(false, true)) {
                PluginCallLog.record(
                    plugin.id, action, System.currentTimeMillis() - startedAt, PluginCallLog.errorCodeOf(payload)
                )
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
                        PluginCallLog.record(
                            plugin.id, action, System.currentTimeMillis() - startedAt, "E_TIMEOUT"
                        )
                        callback.onResult(null)
                        bridge.destroy()
                    }
                }, CANCEL_GRACE_MS)
            }, delayMs)
        }
        arm(timeoutSec * 1000L)
    }

    /** `settings[].type="button"` 的超时：用户点一下之后最多等这么久（见 [runSetting]） */
    const val SETTING_ACTION_TIMEOUT_SEC = 20

    /**
     * 跑一次「设置按钮」动作：宿主用 `?action=setting&key=<key>` 打开插件，
     * 插件 `finish({ok, toast})`，宿主把 `toast` 当 Snackbar 显示。
     *
     * 超时 [SETTING_ACTION_TIMEOUT_SEC] 秒；回调 `null` = 插件没给出结果（超时/崩了），
     * 这次调用同样会进 [PluginCallLog]（action = `setting`）。
     */
    fun runSetting(
        host: Context,
        plugin: PluginManifest,
        key: String,
        callback: Callback
    ) {
        run(
            host = host,
            plugin = plugin,
            query = linkedMapOf("action" to PluginCallLog.ACTION_SETTING, "key" to key),
            timeoutSec = SETTING_ACTION_TIMEOUT_SEC,
            callback = callback
        )
    }

    /** 这次调用属于哪一类（记录用）：`?action=list|direct|setting`，没有 action 就是媒体解析 `url` */
    private fun actionOf(query: Map<String, String>): String =
        when (query["action"]?.trim()?.lowercase()) {
            PluginCallLog.ACTION_LIST -> PluginCallLog.ACTION_LIST
            PluginCallLog.ACTION_DIRECT -> PluginCallLog.ACTION_DIRECT
            PluginCallLog.ACTION_SETTING -> PluginCallLog.ACTION_SETTING
            else -> PluginCallLog.ACTION_URL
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
  /* session 仍是那个「直接返回对象」的老函数，只是额外挂了 .save（会话回写，需要 session 权限） */
  var sessionFn = function () { try { return JSON.parse(N.session() || '{}'); } catch (e) { return {}; } };
  sessionFn.save = function (o) { return Promise.resolve(call('sessionSave', o)); };

  var api = {
    /* ---- 能力自证：{ok, app, spec, apis}（不需要任何权限） ---- */
    caps: function () { return call('caps', {}); },

    request: function (o) { return Promise.resolve(call('request', o)); },
    device: function (o) { return Promise.resolve(call('device', o)); },
    session: sessionFn,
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

    /* ---- 读 Cookie jar（需要 session 权限） ---- */
    cookies: function (o) { return Promise.resolve(call('cookies', o)); },

    /* ---- 批量请求（并发上限 4，单条失败不影响其它） ---- */
    batch: function (list) { return Promise.resolve(call('batch', { requests: list })); }
  };

  /* ★ 未知 API：新插件撞上老宿主时，插件调的名字在这里根本不存在。以前是 JS 抛 TypeError
     （或者被 call() 包成 E_BRIDGE），调用方分不清「宿主不支持」与「请求失败」。
     现在统一回 {ok:false, error:{code:'E_UNSUPPORTED_HOST'}}，宿主侧再翻成
     「该插件需要更新版本的应用」（PluginHostContract.readableError）。 */
  window.mustard = (typeof Proxy === 'function') ? new Proxy(api, {
    get: function (t, p) {
      if (typeof p !== 'string' || p in t) return t[p];
      var missing = call('unsupported', { api: p });
      return function () { return Promise.resolve(missing); };
    }
  }) : api;
})();
</script>
"""

    /** 把插件包里的文件当作 `https://mustard.local/` 下的资源提供 */
    private fun serveAsset(context: Context, plugin: PluginManifest, path: String): WebResourceResponse? =
        servePluginFile(context, plugin, path, FACADE)

    /**
     * 同 [serveAsset]，但注入的脚本由调用方决定。
     *
     * ★ 插件自带登录页（[PluginLoginWebActivity]）需要「同一套供货机制、不同的门面」：
     *   它只暴露登录页用得上的 API，并用 `mustard.loginDone` 交回结果，**不注入插件解析用的 `finish`**。
     * ★ 注入落点与隐藏 WebView 完全一致（有 `<head>` 插在它后面，否则插在第一个 `<script` 前，且只插一次），
     *   两条路径共用这一份实现，避免以后改一处漏一处。
     */
    internal fun servePluginFile(
        context: Context,
        plugin: PluginManifest,
        path: String,
        facade: String
    ): WebResourceResponse? {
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
                html.replaceFirst("<head>", "<head>" + facade, ignoreCase = true)
            } else {
                html.replaceFirst("<script", facade + "<script")
            }
            injected.toByteArray()
        } else file.readBytes()
        return WebResourceResponse(mime, "utf-8", ByteArrayInputStream(bytes))
    }

    /**
     * 插件页面的伪 URL：`https://mustard.local/<插件id>/<path>`。
     *
     * 登录页按这个地址加载（`<path>` = 清单里的 `login.page`，查询串由调用方自己拼）。
     */
    fun pageUrl(pluginId: String, path: String): String =
        ORIGIN + pluginId + "/" + path.trimStart('/')

    /**
     * 从伪 URL 里取出「插件包内的相对路径」（不含查询串/锚点）。
     *
     * 运行时的供货目录是 `files/plugins/<插件id>/`，所以 URL 里的 `<插件id>/` 前缀要剥掉；
     * 不是该插件的 URL（含跨插件路径）返回 `null` —— 调用方据此放行给真实网络。
     */
    fun pagePath(pluginId: String, url: String): String? {
        val prefix = ORIGIN + pluginId + "/"
        if (pluginId.isBlank() || !url.startsWith(prefix)) return null
        return url.removePrefix(prefix)
            .substringBefore('?')
            .substringBefore('#')
            .trim()
            .ifBlank { null }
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
            } catch (e: PrivateHostException) {
                // 私网拦截：老形状仍是 `{__error, message}`（老插件只判 __error 有没有），
                // 只是 code 换成 E_PRIVATE，新插件能区分出来。
                JSONObject().put("__error", "E_PRIVATE").put("message", e.message ?: "目标地址不允许").toString()
            } catch (e: SecurityException) {
                JSONObject().put("__error", "E_PERM").put("message", e.message ?: "缺少权限").toString()
            } catch (e: Throwable) {
                JSONObject().put("__error", "E_FAIL").put("message", e.message ?: "请求失败").toString()
            }
        }

        @JavascriptInterface
        fun device(argsJson: String): String {
            // ★ 审计补的洞：device() 以前不校验权限，不声明也能读 Android ID / 设备指纹。
            //   device 是新权限名，而现有 22 个插件一个都没写它（它们写的是 session），
            //   所以把 device 当 session 的**子权限**：声明了 session 就允许，两者都没有才拒绝。
            if (!hasDevicePerm()) return fail("E_PERM", "插件未声明权限 device（或 session）").toString()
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
            // ★ 审计补的洞：session() 以前不校验权限，不声明也能读 Cookie。
            //   失败形状按能力层约定 `{ok:false, error:{code:'E_PERM'}}`；成功形状**保持原样**（老插件按字段读）。
            if (!plugin.has(PluginPermissions.SESSION)) {
                return fail("E_PERM", "插件未声明权限 session").toString()
            }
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

        /**
         * 能力自证（无需权限）：`mustard.caps()` → `{ok:true, app:"2.0.0-dev1", spec:1, apis:[…]}`。
         *
         * 插件可以先用它判断「宿主会不会这项能力」，而不是调一下再拿 E_BRIDGE 猜。
         * 能力表由 [PluginHostContract.APIS] 单一维护。
         */
        @JavascriptInterface
        fun caps(): String = PluginHostContract.caps(context).toString()

        /**
         * 未知 API 兜底：FACADE 的 Proxy 在插件访问不存在的名字时会调这里（见 FACADE 的注释）。
         *
         * 回 `E_UNSUPPORTED_HOST`，宿主侧再翻成「该插件需要更新版本的应用」。
         */
        @JavascriptInterface
        fun unsupported(argsJson: String): String {
            val api = jsonOf(argsJson).optString("api")
            android.util.Log.w("MustardPlugin/${plugin.id}", "unsupported api: $api")
            return fail("E_UNSUPPORTED_HOST", "宿主不支持 API：${api.ifBlank { "（未指名）" }}").toString()
        }

        /**
         * 会话回写：`mustard.session.save({cookie?, extra?, merge?})` → `{ok:true, accountId, cookieBytes}`。
         *
         * 写入**当前插件账号**（复用 [PluginAccounts.upsert]，多账号模型不变）：
         * - `merge` 缺省 `true`：与现有 Cookie 做「同名新值覆盖」的合并；`false` = 整体替换；
         * - `cookie` 与 `extra` 至少给一个，否则 `E_ARGS`；
         * - 权限：`session`（与读会话同一个权限，语义是「这个插件被允许碰自己的登录态」）。
         */
        @JavascriptInterface
        fun sessionSave(argsJson: String): String = respond(PluginPermissions.SESSION) {
            val args = jsonOf(argsJson)
            val cookie = args.optString("cookie")
            val extraRaw = args.opt("extra")
            val extra = when {
                extraRaw == null || extraRaw == JSONObject.NULL -> ""
                extraRaw is String -> extraRaw
                else -> extraRaw.toString()
            }
            if (cookie.isBlank() && extra.isBlank()) {
                return@respond fail("E_ARGS", "cookie 与 extra 至少要给一个")
            }
            val merge = args.optBoolean("merge", true)
            val accountId = persistSession(cookie, extra, merge)
            JSONObject().put("ok", true).put("accountId", accountId)
                .put("cookieBytes", PluginAccounts.active(context, plugin.id)?.cookie?.length ?: 0)
        }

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
         * 隐藏 WebView 跑脚本（v2）：
         * `{url, ua?, waitFor?, hook?, script, timeoutSec?, waitMs?, cookieDomains?, cookie?, cookies?}`
         * → `{ok:true, value, cookies:{domain:cookie}, cookie, hooked:[{url, body}], url}`。
         *
         * - `cookie: "a=1; b=2"` / `cookies: {"<host>": "a=1; b=2"}`：加载**之前**写进 CookieManager
         *   （`cookie` 落在 url 的主机；`cookies` 的每个 key 都必须是 `request:` 白名单内的主机，
         *   越权回 `E_DOMAIN`）。收尾**不清除**，等同「用户真的在这个站登录过」。
         * - `waitFor: {selector?, js?, ms?}`：任一满足即继续；都缺省 = `onPageFinished` 即执行
         *   （此时 `ms` 等同 v1 的固定等待，`waitMs` 也仍然认）。
         * - `hook: {urlPattern, timeoutMs?}`：在文档开始前包住 fetch/XHR，命中 URL 正则的响应体回传，
         *   最多 20 条、单条截断 200KB。
         * - 硬超时 `timeoutSec`（缺省 45、上限 90）；`waitFor` / `waitMs` 内部再压到 20s。
         *   实际生效值还会被插件自身运行预算压住（清单 `timeoutSec` - 2s），
         *   免得宿主先按「插件超时」收摊、插件却还在等 WebView。
         * - url 与 `cookieDomains` 的主机都必须在 `request:` 白名单里；脚本抛异常回 `E_EVAL`，
         *   页面打不开回 `E_PAGE_ERROR`，条件/脚本/整段超时回 `E_EVAL_TIMEOUT`。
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

            // 要回传 Cookie 的域：缺省是本页主机；插件点名的域同样要过白名单
            val cookieDomains = ArrayList<String>()
            cookieDomains.add(host)
            args.optJSONArray("cookieDomains")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val h = hostOfUrl(arr.optString(i))
                    if (h.isNotBlank() && h !in cookieDomains) cookieDomains.add(h)
                }
            }
            for (d in cookieDomains) {
                if (!plugin.allowsHost(d)) return@respond fail("E_DOMAIN", "cookieDomains 里的 $d 不在白名单")
            }

            // 要注入的 Cookie：`cookie` 归 url 主机（上面已过白名单），`cookies` 的每个主机再逐个校验。
            // ★ 越权一律 E_DOMAIN：不然插件能借宿主把别人的登录态塞进任意域（等于凭空拿到那个站的会话）。
            val injectCookie = args.optString("cookie").trim()
            val injectByHost = LinkedHashMap<String, String>()
            val cookieObj = args.optJSONObject("cookies")
            if (cookieObj != null) {
                val keys = cookieObj.keys()
                while (keys.hasNext()) {
                    val rawKey = keys.next()
                    val value = cookieObj.optString(rawKey).trim()
                    if (value.isEmpty()) continue
                    if (rawKey.contains('*')) return@respond fail("E_ARGS", "cookies 的 key 必须是具体主机：$rawKey")
                    val h = hostOfUrl(rawKey).ifBlank { rawKey.trim().removePrefix(".").lowercase() }
                    if (h.isBlank()) return@respond fail("E_ARGS", "cookies 里有空主机")
                    if (!plugin.allowsHost(h)) return@respond fail("E_DOMAIN", "cookies 里的 $h 不在白名单")
                    injectByHost[h] = value
                }
            }

            val waitFor = args.optJSONObject("waitFor")
            val hook = args.optJSONObject("hook")
            // ★ 超时不能超过插件自己的运行预算：插件清单 `timeoutSec`（缺省 40s）到点宿主会直接收摊并
            //   判「超时」，WebView 里再等下去也拿不到结果。所以这里压到「插件预算 - 2s」，
            //   让插件先拿到一个明确的 E_EVAL_TIMEOUT，而不是被宿主静默掐掉。
            val pluginBudget = (plugin.timeoutSec - 2).coerceAtLeast(5).toLong()
            val cap = minOf(PluginWebHost.MAX_TIMEOUT_SEC, pluginBudget)
            PluginWebHost.eval(
                context,
                PluginWebHost.Spec(
                    url = url,
                    script = script,
                    ua = args.optString("ua").ifBlank { plugin.ua },
                    waitSelector = waitFor?.optString("selector").orEmpty(),
                    waitJs = waitFor?.optString("js").orEmpty(),
                    waitMs = args.optLong("waitMs", 0L),
                    waitForMs = waitFor?.optLong("ms", 0L) ?: 0L,
                    hookPattern = hook?.optString("urlPattern").orEmpty(),
                    hookTimeoutMs = hook?.optLong("timeoutMs", 0L) ?: 0L,
                    timeoutSec = args.optLong("timeoutSec", PluginWebHost.DEFAULT_TIMEOUT_SEC).coerceIn(3L, cap),
                    cookieDomains = cookieDomains,
                    cookie = injectCookie,
                    cookies = injectByHost
                )
            )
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
            val result = holder.get() ?: return@respond fail("E_WEB", "授权页没有返回结果")
            // ★ 会话回写（自动落库）：用户在授权页登录成功后，抓到的 Cookie 直接写进本插件账号，
            //   插件不必再调一次 session.save。`autoSave:false` 可关掉（插件想自己决定存什么时）。
            //   用合并语义（同名新值覆盖）：不覆盖用户此前登录的其它域 Cookie。
            if (result.optBoolean("ok", false) && args.optBoolean("autoSave", true)) {
                val cookie = result.optString("cookie")
                if (cookie.isNotBlank()) {
                    val saved = runCatching { persistSession(cookie, "", true) }.getOrNull()
                    if (saved != null) result.put("autoSaved", true)
                }
            }
            result
        }

        /**
         * 把直链交给宿主下载器：
         * `{url, filename?, headers?, size?, mergeAudioUrl?, mergeAudioHeaders?, audioOnly?, motionUrl?,
         *   fallbackUrl?, platform?}` → `{ok:true, taskId:n, url}`。
         *
         * 需要 `download` 权限，且 url（以及 mergeAudioUrl / motionUrl / fallbackUrl）的主机都在
         * `request:` 白名单里；带 `session` 权限时会自动补当前账号 Cookie（插件自己给了 Cookie 头就不覆盖）。
         * 宿主下载器没就绪（应用没进主界面）时回 `E_NO_HOST`。
         *
         * ★ 参数名逐字对齐 [com.mustard.app.data.download.DownloadManager.enqueue]：
         *   `size` → `size`、`mergeAudioUrl` → `mergeAudioUrl`、`mergeAudioHeaders` → `mergeAudioHeaders`、
         *   `audioOnly` → `audioOnly`、`motionUrl` → `motionUrl`、`fallbackUrl` → `fallbackUrl`、
         *   `platform` → `platform`。合轨 / 动图 / 只留音频这三类任务宿主会强制走内置下载器。
         *   `platform` 决定按平台保存的线程数：插件显式传什么就原样用什么；未传或空串时回落为当前插件 [plugin.id]。
         */
        @JavascriptInterface
        fun download(argsJson: String): String = respond(PluginPermissions.DOWNLOAD) {
            val args = jsonOf(argsJson)
            val url = args.optString("url")
            if (url.isBlank()) return@respond fail("E_ARGS", "缺少 url")
            val host = runCatching { URL(url).host }.getOrNull().orEmpty()
            if (!plugin.allowsHost(host)) return@respond fail("E_DOMAIN", "域名不在白名单：$host")

            /** 把插件的 headers 对象转成宿主下载器要的 Map（丢空键/空值） */
            fun headMap(obj: JSONObject?): LinkedHashMap<String, String> {
                val out = LinkedHashMap<String, String>()
                obj?.keys()?.forEach { k ->
                    val v = obj.optString(k)
                    if (k.isNotBlank() && v.isNotBlank()) out[k] = v
                }
                return out
            }

            val headers = headMap(args.optJSONObject("headers"))
            val mergeAudioUrl = args.optString("mergeAudioUrl")
            val mergeAudioHeaders = headMap(args.optJSONObject("mergeAudioHeaders"))
            val motionUrl = args.optString("motionUrl")
            val fallbackUrl = args.optString("fallbackUrl")

            // 这三个也是宿主会去拉的直链：同样要过白名单，不能拿它当跳板
            val extraLinks = listOf(
                "mergeAudioUrl" to mergeAudioUrl,
                "motionUrl" to motionUrl,
                "fallbackUrl" to fallbackUrl
            )
            for (pair in extraLinks) {
                if (pair.second.isBlank()) continue
                val h = runCatching { URL(pair.second).host }.getOrNull().orEmpty()
                if (!plugin.allowsHost(h)) return@respond fail("E_DOMAIN", pair.first + " 的域名不在白名单：" + h)
            }

            if (plugin.has(PluginPermissions.SESSION)) {
                val cookie = PluginAccounts.cookieForActive(context, plugin.id)
                if (cookie.isNotBlank()) {
                    if (headers.keys.none { it.equals("Cookie", ignoreCase = true) }) {
                        headers["Cookie"] = cookie
                    }
                    // 音轨与主轨通常同一站点：音轨没给 Cookie 时也补上（各平台都校验）
                    if (mergeAudioUrl.isNotBlank() &&
                        mergeAudioHeaders.keys.none { it.equals("Cookie", ignoreCase = true) }
                    ) {
                        mergeAudioHeaders["Cookie"] = cookie
                    }
                }
            }
            if (!PluginDownloads.isReady) {
                return@respond fail("E_NO_HOST", "宿主下载器未就绪（应用主界面没起来时不可用）")
            }
            val taskId = runBlocking {
                PluginDownloads.enqueue(
                    url = url,
                    filename = args.optString("filename"),
                    headers = headers,
                    size = args.optLong("size", -1L),
                    mergeAudioUrl = mergeAudioUrl,
                    mergeAudioHeaders = mergeAudioHeaders,
                    audioOnly = args.optBoolean("audioOnly", false),
                    motionUrl = motionUrl,
                    platform = args.optString("platform").ifBlank { plugin.id },
                    fallbackUrl = fallbackUrl
                )
            }
            JSONObject().put("ok", true).put("taskId", taskId).put("url", url)
        }

        /**
         * 读宿主的 Cookie jar：`{domain, domains?}` → `{ok:true, domain, cookie:"...", cookies:{domain:cookie}}`。
         *
         * 需要 `session` 权限，且每个域都要在 `request:` 白名单里（否则插件能借这里读任意站的 Cookie）。
         * 值来自 WebView 的 [android.webkit.CookieManager]：插件在授权页（`openWeb`）或
         * `webviewEval` 里登录过的站，这里能直接读到；HttpOnly 的 Cookie 也能读到。
         *
         * ★ CookieManager 只能在有 Looper 的线程用，桥线程没有，所以这里切主线程读。
         */
        @JavascriptInterface
        fun cookies(argsJson: String): String = respond(PluginPermissions.SESSION) {
            val args = jsonOf(argsJson)
            val requested = LinkedHashSet<String>()
            val single = hostOfUrl(args.optString("domain"))
            if (single.isNotBlank()) requested.add(single)
            args.optJSONArray("domains")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val h = hostOfUrl(arr.optString(i))
                    if (h.isNotBlank()) requested.add(h)
                }
            }
            if (requested.isEmpty()) return@respond fail("E_ARGS", "缺少 domain")
            for (d in requested) {
                if (!plugin.allowsHost(d)) return@respond fail("E_DOMAIN", "域名不在白名单：$d")
            }
            val map = JSONObject()
            val flat = ArrayList<String>()
            for (d in requested) {
                val c = cookieOnMain(d)
                if (c.isBlank()) continue
                map.put(d, c)
                c.split(';').forEach { part ->
                    val p = part.trim()
                    if (p.indexOf('=') > 0) flat.add(p)
                }
            }
            JSONObject()
                .put("ok", true)
                .put("domain", single.ifBlank { requested.first() })
                .put("cookie", flat.joinToString("; "))
                .put("cookies", map)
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
            return try {
                JSONObject(doRequest(url, item)).put("ok", true)
            } catch (e: PrivateHostException) {
                fail("E_PRIVATE", e.message ?: "目标地址不允许")
            } catch (e: SecurityException) {
                fail("E_PERM", e.message ?: "缺少权限")
            }
        }

        /** 主线程读 CookieManager（`getCookie` 依赖当前线程的 Looper；桥线程没有） */
        private fun cookieOnMain(host: String): String {
            val read = {
                runCatching {
                    android.webkit.CookieManager.getInstance().getCookie("https://$host")
                }.getOrNull().orEmpty()
            }
            if (Looper.myLooper() == Looper.getMainLooper()) return read()
            val holder = AtomicReference("")
            val latch = CountDownLatch(1)
            if (!main.post { holder.set(read()); latch.countDown() }) return ""
            return if (latch.await(3, TimeUnit.SECONDS)) holder.get() else ""
        }

        /**
         * 把 Cookie / extra 写进「当前生效的插件账号」，返回账号 id。
         *
         * 没有账号时新建一个（label = 插件名）。[merge] = 同名新值覆盖（见 [mergeCookie] / [mergeExtra]）。
         */
        private fun persistSession(cookie: String, extra: String, merge: Boolean): String {
            val existing = PluginAccounts.active(context, plugin.id)
            val accountId = existing?.id?.takeIf { it.isNotBlank() }
                ?: java.util.UUID.randomUUID().toString()
            val savedCookie = if (merge && existing != null) mergeCookie(existing.cookie, cookie) else cookie
            val savedExtra = if (merge && existing != null) mergeExtra(existing.extra, extra) else extra
            PluginAccounts.upsert(
                context,
                plugin.id,
                PluginAccounts.Account(
                    id = accountId,
                    label = existing?.label?.takeIf { it.isNotBlank() } ?: plugin.name,
                    cookie = savedCookie,
                    extra = savedExtra
                )
            )
            return accountId
        }

        /** Cookie 合并：`a=1; b=2` + `b=3; c=4` → `a=1; b=3; c=4`（同名新值覆盖，顺序按首次出现） */
        private fun mergeCookie(old: String, new: String): String {
            if (old.isBlank()) return new
            if (new.isBlank()) return old
            val merged = LinkedHashMap<String, String>()
            (old.split(';') + new.split(';')).forEach { part ->
                val s = part.trim()
                if (s.isEmpty()) return@forEach
                val name = s.substringBefore('=').trim()
                if (name.isEmpty()) return@forEach
                merged[name] = s.substringAfter('=', "").trim()
            }
            return merged.entries.joinToString("; ") { (k, v) -> if (v.isEmpty()) k else "$k=$v" }
        }

        /** extra 合并：两边都是 JSON 对象时按 key 覆盖；任一边不是对象（或个人凭证那种裸串）就整体用新的 */
        private fun mergeExtra(old: String, new: String): String {
            if (old.isBlank()) return new
            if (new.isBlank()) return old
            val oldObj = runCatching { JSONObject(old) }.getOrNull() ?: return new
            val newObj = runCatching { JSONObject(new) }.getOrNull() ?: return new
            newObj.keys().forEach { k -> oldObj.put(k, newObj.opt(k)) }
            return oldObj.toString()
        }

        /** device 的能力：显式 `device` 或老清单的 `session`（子权限，见 [device]） */
        private fun hasDevicePerm(): Boolean =
            plugin.has(PluginPermissions.DEVICE) || plugin.has(PluginPermissions.SESSION)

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

        /**
         * 宿主代发 HTTP（v2）。
         *
         * 老参数（`url` / `method` / `headers` / `body` / `as:'text'|'json'` / `timeoutSec` / `range`）
         * 行为不变，新增：
         * - `as:"base64"`：`body` 是响应的 base64（二进制、加密 blob、验证码图；另带 `size` / `encoding`）
         * - `charset:"gbk"|"gb18030"|"utf-8"|...`：按指定编码解码；缺省读 `Content-Type` 的 charset，
         *   再缺省 UTF-8（老版本恒按 UTF-8 读，GBK 站点必然乱码）
         * - `retry:{times, backoffMs}`：只对「5xx」和「连接/读超时等 IO 异常」重试，times 上限 3，
         *   线性退避（backoffMs × 第几次）
         * - `allowPrivate:true`：允许访问私网/本机地址（**必须**同时声明 `private` 权限）
         *
         * ★ 私网拦截：目标主机解析到 `127/8` / `10/8` / `172.16/12` / `192.168/16` / `169.254/16` /
         *   `::1`（以及 `0/8`、`fc00::/7`、`localhost`）时直接抛 [PrivateHostException]，一个字节都不发。
         *   重定向**自己跟**（最多 [MAX_REDIRECTS] 跳）：自动跟随会跳过每一跳的校验，
         *   公开站点一个 302 就能把宿主引到 127.0.0.1 —— 那是最典型的绕法。
         */
        private fun doRequest(url: String, args: JSONObject): String {
            val method = args.optString("method", "GET").uppercase()
            val timeout = args.optInt("timeoutSec", 20).coerceIn(1, 120) * 1000
            val headers = args.optJSONObject("headers")
            val body = args.optString("body")
            val asMode = args.optString("as", "text").lowercase()
            val charsetArg = args.optString("charset")
            val range = args.optString("range")
            val retry = args.optJSONObject("retry")
            val retryTimes = (retry?.optInt("times", 0) ?: args.optInt("retry", 0)).coerceIn(0, 3)
            val backoffMs = (retry?.optLong("backoffMs", 300L) ?: 300L).coerceIn(0L, 5_000L)
            val allowPrivate = args.optBoolean("allowPrivate", false)
            // 放行私网是「声明 + 调用」双闸：只有清单里的 private 权限还不够，还得显式传 allowPrivate；
            // 反过来传了 allowPrivate 却没声明权限，按缺权限处理（不回退成「静默拦截」）。
            if (allowPrivate && !plugin.has(PluginPermissions.PRIVATE)) {
                throw SecurityException("插件未声明权限 private（allowPrivate:true 需要它）")
            }

            var attempt = 0
            while (true) {
                if (attempt > 0 && backoffMs > 0L) Thread.sleep(backoffMs * attempt)
                try {
                    return executeOnce(
                        url, method, body, headers, timeout, asMode, charsetArg, range, allowPrivate
                    ).toString()
                } catch (e: HttpServerError) {
                    // 5xx：还有重试次数就再来一次，否则把这次的响应原样交回（状态码/响应体对插件都有用）
                    if (attempt >= retryTimes) return e.payload.toString()
                    attempt++
                } catch (e: java.net.SocketTimeoutException) {
                    if (attempt >= retryTimes) throw e
                    attempt++
                } catch (e: java.io.IOException) {
                    if (attempt >= retryTimes) throw e
                    attempt++
                }
            }
        }

        /**
         * 发一次请求（内部自己跟 3xx）；5xx 抛 [HttpServerError] 让上层决定要不要重试。
         *
         * ★ 走 [HttpClients.pluginClient]（插件桥专用实例：独立连接池，不与 apiClient / downloadClient 抢）。
         * ★ **不自动跟随重定向**：`followRedirects(false)` + `followSslRedirects(false)`，3xx 全部由下面的
         *   循环手动逐跳，**每一跳都重新过 [guardPrivateHost]**。自动跟随会跳过每一跳的校验，公开站点
         *   一个 302 就能把宿主引到 127.0.0.1 —— 那是最典型的绕法。
         * ★ **每请求独立超时**用 `pluginClient().newBuilder()` 克隆，而不是每次 `OkHttpClient.Builder()
         *   .build()`：newBuilder 复制的是**同一个** ConnectionPool / Dispatcher / 拦截器链，只覆盖超时与
         *   重定向开关。每次新建客户端等于每次新开一套连接池 —— 每个请求都要重新握手、keep-alive 全废，
         *   并发一高连接数直接顶上去，插件桥的「共享连接池」就白做了。
         */
        private fun executeOnce(
            url: String,
            method: String,
            body: String,
            headers: JSONObject?,
            timeout: Int,
            asMode: String,
            charsetArg: String,
            range: String,
            allowPrivate: Boolean
        ): JSONObject {
            var currentUrl = url
            var currentMethod = method
            var currentBody = body
            var hops = 0
            while (true) {
                guardPrivateHost(currentUrl, allowPrivate)
                // 每一跳克隆一份：只改超时与重定向开关，连接池 / Dispatcher / 拦截器还是共享的那一套
                val client = HttpClients.pluginClient().newBuilder()
                    // 3xx 一律不跟：下面手动逐跳，每跳都过私网校验
                    .followRedirects(false)
                    // 跨协议重定向（http↔https）也一起关掉：否则这一跳会在客户端内部被跟掉、绕过校验
                    .followSslRedirects(false)
                    // 整次调用的硬上限：老实现只有 connect/read 两个超时，服务端「慢速滴水」能把一次请求拖很久
                    .callTimeout(timeout.toLong(), TimeUnit.MILLISECONDS)
                    .readTimeout(timeout.toLong(), TimeUnit.MILLISECONDS)
                    .writeTimeout(timeout.toLong(), TimeUnit.MILLISECONDS)
                    .build()

                val builder = Request.Builder().url(currentUrl)
                builder.method(currentMethod, okhttpRequestBody(currentMethod, currentBody))
                builder.header(
                    "User-Agent",
                    plugin.ua.ifBlank { "Mozilla/5.0 (Linux; Android 14) Mustard/2.0" }
                )
                // 插件自定义头原样透传（Cookie / Range / Referer 都在这里）；同名后设覆盖先设，
                // 与老实现 setRequestProperty 的语义一致
                headers?.keys()?.forEach { k -> builder.header(k, headers.optString(k)) }
                // ★ 分段/流式：`range: "bytes=0-1023"` 透传成 Range 头（206 + content-range 由下面回传）。
                //   插件自己在 headers 里写了 Range 就以它为准 —— 同一个头设两次，后设的会盖掉前一个。
                if (range.isNotBlank() && !hasHeader(headers, "Range")) {
                    builder.header("Range", range)
                }
                // 带上插件登录态（session 权限）
                // ★ 插件自己给了 Cookie 头就不再覆盖：插件最清楚自己要哪几个字段（小红书插件就会把
                //   session().cookie 显式写进请求头）。以前是无条件覆盖，插件写的 Cookie 会被宿主
                //   静默替换成账号表里那份，排障时从请求上看不出差别，等于白写。
                if (plugin.has("session") && !hasHeader(headers, "Cookie")) {
                    val cookie = PluginAccounts.cookieForActive(context, plugin.id)
                    if (cookie.isNotBlank()) builder.header("Cookie", cookie)
                }

                // ★ 响应体只取**原始字节**：`as:'base64'` 要的就是原始字节，文本/JSON 交给下面 decodeBody
                //   自己的 charset 逻辑（显式 charset > Content-Type 的 charset > UTF-8）。
                //   **不用 body.string()** —— 那个会先按 OkHttp 的 charset 规则解一次，和现有口径对不上
                //   （GBK 站点必乱码），也会把 base64 分支污染成文本。
                val response = client.newCall(builder.build()).execute()
                var nextUrl: String? = null
                response.use { resp ->
                    val code = resp.code
                    // 3xx 自己跟（304 没有 Location 语义，不进这个分支）
                    if (code in 300..399 && code != 304) {
                        val location = resp.header("Location")
                        if (!location.isNullOrBlank() && hops < MAX_REDIRECTS) {
                            val next = runCatching { URL(URL(currentUrl), location).toString() }.getOrNull()
                            if (next != null) {
                                if (code == 303 ||
                                    ((code == 301 || code == 302) &&
                                        currentMethod != "GET" && currentMethod != "HEAD")
                                ) {
                                    currentMethod = "GET"
                                    currentBody = ""
                                }
                                nextUrl = next
                            }
                        }
                    }
                    // 有下一跳：不读响应体，直接交给 use 关掉连接，回到循环开头重新校验 + 重新计时
                    if (nextUrl == null) {
                        // 响应头（插件要拿 Set-Cookie / x-captcha-token 这类东西）
                        val respHeaders = JSONObject()
                        for (name in resp.headers.names()) {
                            val values = resp.headers.values(name)
                            if (values.isEmpty()) continue
                            respHeaders.put(name, values.joinToString("\n"))
                            if (name.equals("Set-Cookie", ignoreCase = true)) {
                                val cookies = values.mapNotNull { one ->
                                    one.substringBefore(';').takeIf { it.contains('=') }
                                }
                                if (cookies.isNotEmpty()) respHeaders.put("set-cookie", cookies.joinToString("; "))
                            }
                        }
                        // ★ 206 分段请求要把 content-range 原样交回插件：这个头的键在各实现里大小写不统一
                        //   （"Content-Range" / "content-range" 都出现过），这里额外压一个小写别名，
                        //   插件读 `r.headers['content-range']` 一定拿得到。
                        runCatching {
                            val contentRange = resp.header("content-range")
                                ?: resp.header("Content-Range")
                            if (!contentRange.isNullOrBlank()) respHeaders.put("content-range", contentRange)
                        }

                        val bytes = runCatching { resp.body?.bytes() }.getOrNull() ?: ByteArray(0)
                        val contentType = resp.header("Content-Type")

                        val out = JSONObject().put("status", code).put("headers", respHeaders)
                        when (asMode) {
                            "base64" -> {
                                out.put("body", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
                                out.put("size", bytes.size)
                                out.put("encoding", "base64")
                            }
                            "json" -> {
                                val text = decodeBody(bytes, charsetArg, contentType)
                                out.put("body", runCatching { JSONObject(text) }.getOrNull() ?: JSONArray())
                            }
                            else -> out.put("body", decodeBody(bytes, charsetArg, contentType))
                        }
                        if (code >= 500) throw HttpServerError(out)
                        // 非局部返回：use 会关掉响应（连接回池），不是泄漏
                        return out
                    }
                }
                currentUrl = nextUrl!!
                hops++
            }
        }

        /**
         * 请求体：按 OkHttp 4 的规则换算，口径与老实现（非 GET/HEAD 且有内容才写体）保持一致。
         *
         * - GET / HEAD → 无体（老实现也不写体）；
         * - 有内容 → 原样字节。contentType 传 null：老实现用 HttpURLConnection 时也没自动加 Content-Type，
         *   插件在 headers 里写了什么就发什么（OkHttp 只在 body 自带 contentType 时才覆盖该头）；
         * - POST/PUT/PATCH/PROPPATCH/REPORT 但内容为空 → 空体。这几种方法 OkHttp 强制要有体，传 null
         *   会直接抛 IllegalArgumentException（老实现是发一个没有体的 POST）。
         */
        private fun okhttpRequestBody(method: String, body: String): RequestBody? = when {
            method == "GET" || method == "HEAD" -> null
            body.isNotBlank() -> body.toRequestBody(null)
            method in REQUIRES_BODY_METHODS -> ByteArray(0).toRequestBody(null)
            else -> null
        }

        /** 私网/本机地址拦截（`allowPrivate` 为 true 时整段跳过） */
        private fun guardPrivateHost(rawUrl: String, allowPrivate: Boolean) {
            if (allowPrivate) return
            val host = runCatching { URL(rawUrl).host }.getOrNull().orEmpty().trim()
            if (host.isBlank()) return
            // IPv6 字面量在 URL 里带方括号（[::1]），InetAddress 不认方括号
            val bare = host.removePrefix("[").removeSuffix("]")
            if (bare.equals("localhost", ignoreCase = true)) throw PrivateHostException(host)
            val addrs = runCatching { java.net.InetAddress.getAllByName(bare) }.getOrNull() ?: return
            for (a in addrs) {
                if (isPrivateAddress(a)) throw PrivateHostException(host)
            }
        }

        /** 字节 → 文本；显式 `charset` 优先，其次 `Content-Type` 里的 charset，最后 UTF-8 */
        private fun decodeBody(bytes: ByteArray, charsetArg: String, contentType: String?): String {
            val name = charsetArg.trim().ifBlank { charsetOfContentType(contentType) }
            val data = stripUtf8Bom(bytes)
            return runCatching { String(data, resolveCharset(name)) }
                .getOrElse { String(data, Charsets.UTF_8) }
        }
    }
}

/** 插件请求打到私网/本机：不重试、不吞掉，由桥翻成 `E_PRIVATE` */
internal class PrivateHostException(host: String) : RuntimeException(
    "目标主机 $host 解析到私网/本机地址（127/8、10/8、172.16/12、192.168/16、169.254/16、::1），已拒绝；" +
        "确需访问请声明 private 权限并传 allowPrivate:true"
)

/** 5xx 响应：带着已读好的响应体往上抛，让重试逻辑决定「再来一次」还是「原样交回」 */
private class HttpServerError(val payload: JSONObject) : Exception("HTTP 5xx")

/** 手动跟随重定向的上限 */
private const val MAX_REDIRECTS = 5

/** OkHttp 4：这些方法必须带请求体（哪怕 0 字节），否则 `Request.Builder.method()` 直接抛 */
private val REQUIRES_BODY_METHODS = setOf("POST", "PUT", "PATCH", "PROPPATCH", "REPORT")

/** 从 `Content-Type` 里抠 charset（`text/html; charset=GBK` → `GBK`） */
private fun charsetOfContentType(contentType: String?): String {
    if (contentType.isNullOrBlank()) return ""
    val m = Regex("charset\\s*=\\s*\"?([A-Za-z0-9_.\\-]+)", RegexOption.IGNORE_CASE).find(contentType)
    return m?.groupValues?.get(1).orEmpty()
}

/**
 * 解析字符集。
 *
 * ★ Android 上 `gb2312` / `gbk` 的别名注册不齐（部分内核只认 GBK / GB18030），
 *   `Charset.forName("gb2312")` 会抛 UnsupportedCharsetException —— 落到 GB18030（GBK 的超集，
 *   覆盖 GB2312/GBK 的全部字符）比回退 UTF-8 正确得多。
 */
private fun resolveCharset(name: String): java.nio.charset.Charset {
    val raw = name.trim().ifBlank { "utf-8" }
    runCatching { return java.nio.charset.Charset.forName(raw) }
    if (raw.lowercase().startsWith("gb")) {
        runCatching { return java.nio.charset.Charset.forName("GB18030") }
        runCatching { return java.nio.charset.Charset.forName("GBK") }
    }
    return Charsets.UTF_8
}

/** 去掉 UTF-8 BOM：带 BOM 的 JSON 交给 `JSONObject` 会直接解析失败 */
private fun stripUtf8Bom(bytes: ByteArray): ByteArray =
    if (bytes.size >= 3 &&
        bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
    ) {
        bytes.copyOfRange(3, bytes.size)
    } else {
        bytes
    }

/** 是不是「插件不该碰的地址」：本机 / 私网 / 链路本地 / 云元数据 */
private fun isPrivateAddress(a: java.net.InetAddress): Boolean {
    if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress) return true
    val b = a.address
    if (b.size == 4) {
        val o0 = b[0].toInt() and 0xFF
        val o1 = b[1].toInt() and 0xFF
        return when {
            o0 == 0 -> true                    // 0/8（「本机」的别名）
            o0 == 127 -> true                  // 127/8
            o0 == 10 -> true                   // 10/8
            o0 == 172 && o1 in 16..31 -> true  // 172.16/12
            o0 == 192 && o1 == 168 -> true     // 192.168/16
            o0 == 169 && o1 == 254 -> true     // 169.254/16（云厂商元数据 169.254.169.254）
            else -> false
        }
    }
    if (b.size == 16) {
        val first = b[0].toInt() and 0xFF
        if (first and 0xFE == 0xFC) return true // fc00::/7（IPv6 ULA）
    }
    return false
}
