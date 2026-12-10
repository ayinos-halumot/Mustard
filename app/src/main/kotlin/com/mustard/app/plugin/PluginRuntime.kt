package com.mustard.app.plugin

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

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

        main.postDelayed({
            if (finished.compareAndSet(false, true)) {
                callback.onResult(null)
                runCatching { web.destroy() }
            }
        }, timeoutSec * 1000L)
    }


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
    finish: function (p) { try { N.finish(JSON.stringify(p || {})); } catch (e) {} }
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
            String(file.readBytes(), Charsets.UTF_8)
                .replaceFirst("<head>", "<head>" + FACADE)
                .replaceFirst("<script", FACADE + "<script")
                .toByteArray()
        } else file.readBytes()
        return WebResourceResponse(mime, "utf-8", ByteArrayInputStream(bytes))
    }

    /**
     * JS 桥。方法名与插件里 `window.mustard.*` 一一对应。
     *
     * 权限模型：未声明即拒绝（`request:<domain>` / `download` / `session` / `login` / `webview`）。
     */
    class PluginBridge(
        private val context: Context,
        private val plugin: PluginManifest,
        private val onFinish: (JSONObject?) -> Unit
    ) {
        private var web: WebView? = null
        @Volatile private var closed = false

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
