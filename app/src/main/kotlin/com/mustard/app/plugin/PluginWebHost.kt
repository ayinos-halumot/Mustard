package com.mustard.app.plugin

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.mustard.app.ui.login.alignClientHintsWith
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** 主线程 Handler：隐藏 WebView 的一切操作都排到这里 */
private val webHostMain = Handler(Looper.getMainLooper())

/** `waitFor` / 旧 `waitMs` 的等待上限：再久也只是白占资源 */
private const val MAX_WAIT_MS = 20_000L

/** `waitFor` 轮询间隔 */
private const val POLL_MS = 250L

/** 脚本结果轮询间隔（脚本可能返回 Promise，宿主要轮询 `window.__mustardResult`） */
private const val SCRIPT_POLL_MS = 60L

/** 等脚本给出结果的上限（整段仍受 [PluginWebHost.Spec.timeoutSec] 约束） */
private const val SCRIPT_WAIT_MS = 25_000L

/** `hook.timeoutMs` 缺省：脚本跑完后继续收 hook 的窗口 */
private const val HOOK_DRAIN_MS = 800L

/** `hook.timeoutMs` 上限 */
private const val HOOK_DRAIN_MAX_MS = 15_000L

/** 收 hook 时的轮询间隔 */
private const val HOOK_POLL_MS = 150L

/**
 * 插件用「隐藏 WebView」跑脚本的通道（`mustard.webviewEval`，v2）。
 *
 * ★ 为什么必须要真的 WebView：有些站点的数据只有在页面里跑完 JS 才存在（JS 挑战、渲染进 DOM 的数据、
 *   页面自己发出的带签名的 XHR）。纯 HTTP 请求拿不到，宿主也不能替插件去逆向每个站点。
 *
 * ★ v2 相对 v1 多出来的四件事（v1 只能「加载完 + 等固定 waitMs + 执行一次脚本」）：
 *   1. `ua`：改 `settings.userAgentString`，并同步 client hints（`Sec-CH-UA*` / `navigator.userAgentData`）
 *      与 `navigator.platform` —— 只改 UA 不改这两处会留下自相矛盾的指纹，抖音/Instagram 会据此降级。
 *   2. `waitFor`：轮询（250ms）等「选择器出现」或「JS 表达式为真」，任一满足即继续；
 *      两者都缺省时退回 v1 的语义（`onPageFinished` + 可选固定延迟）。
 *   3. `hook`：在**文档开始前**注入 fetch / XMLHttpRequest 包装，把命中 URL 正则的响应体缓存进
 *      `window.__mustardHooked`，收尾时取回。页面自己发的带签名的接口因此可以被插件拿到。
 *   4. `cookies`：收尾时把 `CookieManager` 里该域（以及插件点名的域）的 Cookie 一并回传。
 *
 * ★ 线程：`WebView` 只能在创建它的线程上操作，所以整段都在主线程；**调用方是 JS 桥线程**
 *   （绝不能是主线程，否则 `await` 会把主线程锁死 —— 这里的 [eval] 会先挡掉这种调用）。
 *
 * ★ 收摊：无论成功 / 失败 / 超时，最后都在主线程 `stopLoading` + 从窗口摘掉 + `destroy()`，
 *   并把所有排出去的定时任务摘掉，不会留下野 WebView 或野轮询。
 */
object PluginWebHost {

    /** `timeoutSec` 缺省值：覆盖「加载 + waitFor + hook 排空 + 脚本（含异步）」整段 */
    const val DEFAULT_TIMEOUT_SEC = 45L

    /** `timeoutSec` 上限 */
    const val MAX_TIMEOUT_SEC = 90L

    /** 兼容旧引用（v1 的硬超时名字）；实际超时按 [Spec.timeoutSec] 走 */
    const val EVAL_TIMEOUT_MS = DEFAULT_TIMEOUT_SEC * 1000L

    /**
     * 一次 `webviewEval` 的全部参数。
     *
     * @param url            要打开的页面
     * @param script         在页面里求值的 JS（表达式或 IIFE；也可返回 Promise，宿主会等它 settle）
     * @param ua             覆盖 UA（留空 = 插件清单的 `ua`，再留空 = WebView 默认 UA）
     * @param waitSelector   等到 `document.querySelector(selector)` 命中
     * @param waitJs         等到该 JS 表达式为真（表达式，不是语句）
     * @param waitMs         v1 语义：`onPageFinished` 之后固定等这么久再执行
     * @param waitForMs      `waitFor.ms`：条件等待的总预算（`waitFor` 只给了 `ms` 时等价于固定等待）
     * @param hookPattern    监听页面 XHR/fetch 的 URL 正则（无效正则时按子串匹配）
     * @param hookTimeoutMs  脚本跑完后继续收 hook 的窗口（缺省 800ms）
     * @param timeoutSec     整次调用硬超时（缺省 45，上限 90）
     * @param cookieDomains  额外要回传 Cookie 的域（调用方已按白名单校验；缺省只回传 url 的主机）
     * @param cookie         加载页面前写进 CookieManager 的整串 Cookie（`a=1; b=2`），落在 [url] 的主机上
     * @param cookies        按主机注入的 Cookie（`{host: "a=1; b=2"}`）；调用方已用 `allowsHost` 逐个校验
     */
    data class Spec(
        val url: String,
        val script: String,
        val ua: String = "",
        val waitSelector: String = "",
        val waitJs: String = "",
        val waitMs: Long = 0L,
        val waitForMs: Long = 0L,
        val hookPattern: String = "",
        val hookTimeoutMs: Long = 0L,
        val timeoutSec: Long = DEFAULT_TIMEOUT_SEC,
        val cookieDomains: List<String> = emptyList(),
        val cookie: String = "",
        val cookies: Map<String, String> = emptyMap()
    )

    /**
     * 打开 [Spec.url]，按 [Spec.waitSelector] / [Spec.waitJs] 等条件满足（或缺省直接执行），
     * 注入 [Spec.script]，可选地从页面抓一批被 hook 的响应体，最后连同 Cookie 一起交回。
     *
     * @return `{ok:true, value, cookies:{domain:cookie}, cookie, hooked:[{url, body}], url}`
     *         或 `{ok:false, error:{code,message}}`。
     *         脚本自己抛异常 → `E_EVAL`；页面打不开 → `E_PAGE_ERROR`；
     *         条件/脚本/整段超时 → `E_EVAL_TIMEOUT`。
     */
    fun eval(context: Context, spec: Spec): JSONObject {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return webHostFail("E_THREAD", "webviewEval 不能在主线程调用")
        }
        val timeoutMs = spec.timeoutSec.coerceIn(3L, MAX_TIMEOUT_SEC) * 1000L
        val latch = CountDownLatch(1)
        val holder = AtomicReference<JSONObject>()
        val session = WebEvalSession(context, spec, timeoutMs, latch, holder)

        webHostMain.post { session.start() }

        val done = latch.await(timeoutMs + 5_000L, TimeUnit.MILLISECONDS)
        if (!done) {
            // 理论上走不到（硬超时定时器先到），留一条后路：再往主线程排一次收摊
            webHostMain.post { session.abort() }
            return webHostFail("E_EVAL_TIMEOUT", "webviewEval 超时（${timeoutMs / 1000}s，宿主回收）")
        }
        return holder.get() ?: webHostFail("E_EVAL", "隐藏 WebView 没有返回结果")
    }

    /** 能挂隐藏 WebView 的前台 Activity（没有就退回普通 Context：加载/求值仍可用，只是不跑 rAF） */
    internal fun attachActivity(): Activity? =
        com.mustard.app.data.network.video.HeadlessWebView.currentActivity()
            ?.takeIf { !it.isFinishing && !it.isDestroyed }
}

/** 一次 `webviewEval` 的状态机（全部方法都在主线程跑） */
private class WebEvalSession(
    private val context: Context,
    private val spec: PluginWebHost.Spec,
    private val timeoutMs: Long,
    private val latch: CountDownLatch,
    private val holder: AtomicReference<JSONObject>
) {
    private val finished = AtomicBoolean(false)
    private val waitArmed = AtomicBoolean(false)
    private val scriptArmed = AtomicBoolean(false)
    private var web: WebView? = null

    /** 当前阶段（超时消息里带上，排障时能看出卡在哪一步） */
    private var stage: String = "创建隐藏 WebView"
    private var waitDeadline = 0L
    private var scriptDeadline = 0L
    private var hookDrainDeadline = 0L

    private var timeoutTask: Runnable? = null
    private var waitTask: Runnable? = null
    private var scriptTask: Runnable? = null
    private var hookTask: Runnable? = null

    fun start() {
        stage = "加载页面"
        try {
            val activity = PluginWebHost.attachActivity()
            val w = WebView(activity ?: context)
            web = w
            w.settings.javaScriptEnabled = true
            w.settings.domStorageEnabled = true
            w.settings.databaseEnabled = true
            w.settings.javaScriptCanOpenWindowsAutomatically = true
            if (spec.ua.isNotBlank()) applyUserAgent(w, spec.ua)
            runCatching {
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
            }
            // ★ 必须在 loadUrl 之前写 Cookie：页面第一批请求（HTML 本身 + 内联接口）就已经要带登录态，
            //   加载完再写只能影响后续请求，站点早把这一页判成未登录了。
            applyCookies()
            // ★ hook 必须在 loadUrl 之前挂上：document-start 注入才能覆盖页面自己发起的第一批请求
            installDocumentStartHook(w)
            if (activity != null) {
                // 1×1 全透明挂到窗口：不挂窗口时 requestAnimationFrame 不跑、visibilityState 也不对，
                // 站点的初始化脚本（尤其 JS 挑战）会一直卡在初始化。
                activity.addContentView(w, ViewGroup.LayoutParams(1, 1))
                w.alpha = 0f
            }
            // 页面里的 alert/confirm 没有 WebChromeClient 会把渲染线程卡死
            w.webChromeClient = WebChromeClient()
            w.webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    // document-start 不支持时的兜底（脚本自身有幂等 guard，重复注入无害）
                    injectHookNow()
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    injectHookNow()
                }

                override fun onPageFinished(view: WebView?, pageUrl: String?) {
                    armWait()
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    if (request?.isForMainFrame != true) return
                    close(webHostFail("E_PAGE_ERROR", "页面加载失败：" + (error?.description ?: "未知错误")))
                }
            }
            w.loadUrl(spec.url)

            val t = Runnable {
                close(webHostFail("E_EVAL_TIMEOUT", "webviewEval 超时（${timeoutMs / 1000}s）：$stage"))
            }
            timeoutTask = t
            webHostMain.postDelayed(t, timeoutMs)
        } catch (t: Throwable) {
            close(webHostFail("E_EVAL", t.message ?: "隐藏 WebView 创建失败"))
        }
    }

    /** 调用方等主线程超时的兜底：再排一次收摊 */
    fun abort() {
        webHostMain.post { close(webHostFail("E_EVAL_TIMEOUT", "webviewEval 超时（宿主回收）：$stage")) }
    }

    /** UA + client hints + `navigator.platform` 三处对齐（只改 UA 会留下矛盾指纹） */
    private fun applyUserAgent(w: WebView, ua: String) {
        runCatching {
            w.settings.userAgentString = ua
            // client hints 跟着 UA 走：否则服务端看到「UA 说桌面 Chrome、client hints 说 Android WebView」
            w.settings.alignClientHintsWith(ua)
        }
        val platform = when {
            ua.contains("Windows", ignoreCase = true) -> "Win32"
            ua.contains("Macintosh", ignoreCase = true) || ua.contains("Mac OS X", ignoreCase = true) -> "MacIntel"
            else -> return
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        val js = "(function(){try{Object.defineProperty(navigator,'platform'," +
            "{get:function(){return '" + platform + "';},configurable:true});}catch(e){}})()"
        runCatching { WebViewCompat.addDocumentStartJavaScript(w, js, setOf("*")) }
    }

    /**
     * 把插件给的 Cookie 写进 `CookieManager`（[start] 里在 `loadUrl` 之前调用）。
     *
     * - [PluginWebHost.Spec.cookie]：整串 Cookie，落到 [PluginWebHost.Spec.url] 的主机；
     * - [PluginWebHost.Spec.cookies]：`{主机: 整串}`，key 已由桥按 `request:` 白名单逐个过 `allowsHost`；
     * - 写完 `flush()` 再加载页面，页面首个请求即带登录态（与「用户真的打开过网页」同一份 Cookie jar）；
     * - **收尾不清除**：注入的 Cookie 就留在 jar 里，后续 `webviewEval` / `openWeb` / 下载都能复用。
     *
     * ★ `CookieManager.setCookie` 只认「单个 `name=value[; path=/]`」，整串 `a=1; b=2` 写进去会被当成
     *   一个畸形 Cookie，所以这里按 `;` 拆成单条逐条写（`cookiePairs`），并给没写 Path 的补 `path=/`
     *   （站点根页面要能读到）。
     */
    private fun applyCookies() {
        val byHost = LinkedHashMap<String, String>()
        val pageHost = hostOfUrl(spec.url)
        if (spec.cookie.isNotBlank() && pageHost.isNotBlank()) byHost[pageHost] = spec.cookie.trim()
        for ((rawHost, rawCookie) in spec.cookies) {
            val h = hostOfUrl(rawHost).ifBlank { rawHost.trim().removePrefix(".") }
            val c = rawCookie.trim()
            if (h.isBlank() || c.isEmpty()) continue
            // 同一主机既有 cookie 又有 cookies 时合并成一串，交给下面统一拆分
            byHost[h] = listOfNotNull(byHost[h]?.takeIf { it.isNotBlank() }, c).joinToString("; ")
        }
        if (byHost.isEmpty()) return
        val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        // CookieManager 按「scheme://host」存 Cookie：页面自己是 http 时要按 http 写，
        // 否则这批 Cookie 不会随首个请求发出去（其余主机按 https 处理）。
        val pageIsHttp = spec.url.trim().startsWith("http://", ignoreCase = true)
        for ((h, cookie) in byHost) {
            val scheme = if (pageIsHttp && h == pageHost) "http" else "https"
            for (pair in cookiePairs(cookie)) {
                val value = if (pair.contains("path=", ignoreCase = true)) pair else "$pair; path=/"
                runCatching { cm.setCookie("$scheme://$h", value) }
            }
        }
        // flush 是异步落盘的排队动作：调用后紧接着 loadUrl，WebView 的首个请求已经能看到这些 Cookie
        runCatching { cm.flush() }
    }

    private fun installDocumentStartHook(w: WebView) {
        if (spec.hookPattern.isBlank()) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        runCatching { WebViewCompat.addDocumentStartJavaScript(w, hookJs(), setOf("*")) }
    }

    /** 运行期再注一次 hook（document-start 不支持的 WebView 就靠这条） */
    private fun injectHookNow() {
        if (spec.hookPattern.isBlank()) return
        if (finished.get()) return
        val w = web ?: return
        runCatching { w.evaluateJavascript(hookJs(), null) }
    }

    private fun hookJs(): String = HOOK_JS.replace("__MUSTARD_HOOK_PATTERN__", JSONObject.quote(spec.hookPattern))

    // ---------------- 等条件 ----------------

    private fun armWait() {
        if (finished.get()) return
        if (!waitArmed.compareAndSet(false, true)) return
        injectHookNow()
        val sel = spec.waitSelector.trim()
        val js = spec.waitJs.trim()

        if (sel.isEmpty() && js.isEmpty()) {
            // 没有 await 条件：v1 语义（onPageFinished + 可选固定延迟）
            val delay = (if (spec.waitForMs > 0L) spec.waitForMs else spec.waitMs).coerceIn(0L, MAX_WAIT_MS)
            if (delay <= 0L) {
                runScript()
                return
            }
            stage = "等待页面稳定 ${delay}ms"
            val t = Runnable { if (!finished.get()) runScript() }
            waitTask = t
            webHostMain.postDelayed(t, delay)
            return
        }

        val budget = (if (spec.waitForMs > 0L) spec.waitForMs else MAX_WAIT_MS).coerceIn(0L, MAX_WAIT_MS)
        waitDeadline = System.currentTimeMillis() + budget
        stage = "等待条件（最多 ${budget}ms）"
        pollWait(sel, js)
    }

    private fun pollWait(selector: String, js: String) {
        if (finished.get()) return
        val w = web ?: return
        val cond = StringBuilder()
        if (selector.isNotEmpty()) {
            cond.append("document.querySelector(").append(JSONObject.quote(selector)).append(")")
        }
        if (js.isNotEmpty()) {
            if (cond.isNotEmpty()) cond.append(" || ")
            cond.append("(").append(js).append(")")
        }
        val probe = "(function(){try{return !!(($cond))}catch(e){return false}})()"
        w.evaluateJavascript(probe) { raw ->
            if (finished.get()) return@evaluateJavascript
            if (raw?.trim() == "true") {
                runScript()
                return@evaluateJavascript
            }
            if (System.currentTimeMillis() >= waitDeadline) {
                close(webHostFail("E_EVAL_TIMEOUT", "waitFor 条件未满足（最多等 ${MAX_WAIT_MS}ms）"))
                return@evaluateJavascript
            }
            val t = Runnable { pollWait(selector, js) }
            waitTask = t
            webHostMain.postDelayed(t, POLL_MS)
        }
    }

    // ---------------- 跑脚本 ----------------

    private fun runScript() {
        if (finished.get()) return
        if (!scriptArmed.compareAndSet(false, true)) return
        val w = web
        if (w == null) {
            close(webHostFail("E_EVAL", "隐藏 WebView 已关闭"))
            return
        }
        injectHookNow()
        stage = "执行脚本"
        scriptDeadline = System.currentTimeMillis() + SCRIPT_WAIT_MS
        val js = "(function(){" +
            "try{window.__mustardResult=null;" +
            "var __done=function(o){try{window.__mustardResult=JSON.stringify(o);}catch(e){}};" +
            "var __v=eval(" + JSONObject.quote(spec.script) + ");" +
            "if(__v&&typeof __v.then==='function'){" +
            "__v.then(function(r){__done({ok:true,value:(r===undefined?null:r)});}," +
            "function(e){__done({ok:false,error:String((e&&e.message)||e)});});" +
            "}else{__done({ok:true,value:(__v===undefined?null:__v)});}" +
            "}catch(e){try{window.__mustardResult=JSON.stringify({ok:false,error:String((e&&e.message)||e)});}catch(_){}}" +
            "return 'PENDING';})()"
        w.evaluateJavascript(js) { _ -> pollScript() }
    }

    private fun pollScript() {
        if (finished.get()) return
        val w = web ?: return
        w.evaluateJavascript("window.__mustardResult||''") { raw ->
            if (finished.get()) return@evaluateJavascript
            val text = decodeJsString(raw)
            if (text.isNotBlank()) {
                afterScript(parseScriptResult(text))
                return@evaluateJavascript
            }
            if (System.currentTimeMillis() >= scriptDeadline) {
                close(webHostFail("E_EVAL_TIMEOUT", "脚本没有在 ${SCRIPT_WAIT_MS / 1000}s 内给出结果"))
                return@evaluateJavascript
            }
            val t = Runnable { pollScript() }
            scriptTask = t
            webHostMain.postDelayed(t, SCRIPT_POLL_MS)
        }
    }

    // ---------------- 收 hook ----------------

    private fun afterScript(result: JSONObject) {
        if (!result.optBoolean("ok", false) || spec.hookPattern.isBlank()) {
            collectHooks(result)
            return
        }
        val drain = (if (spec.hookTimeoutMs > 0L) spec.hookTimeoutMs else HOOK_DRAIN_MS)
            .coerceIn(0L, HOOK_DRAIN_MAX_MS)
        hookDrainDeadline = System.currentTimeMillis() + drain
        stage = "收集 hook 响应（最多 ${drain}ms）"
        drainHooks(result)
    }

    private fun drainHooks(result: JSONObject) {
        if (finished.get()) return
        val w = web
        if (w == null) {
            close(result)
            return
        }
        w.evaluateJavascript("(window.__mustardHooked?window.__mustardHooked.length:0)") { raw ->
            if (finished.get()) return@evaluateJavascript
            val count = raw?.trim()?.toIntOrNull() ?: 0
            if (count > 0 || System.currentTimeMillis() >= hookDrainDeadline) {
                collectHooks(result)
                return@evaluateJavascript
            }
            val t = Runnable { drainHooks(result) }
            hookTask = t
            webHostMain.postDelayed(t, HOOK_POLL_MS)
        }
    }

    private fun collectHooks(result: JSONObject) {
        if (finished.get()) return
        val w = web
        if (w == null) {
            close(result)
            return
        }
        if (spec.hookPattern.isBlank()) {
            close(result)
            return
        }
        w.evaluateJavascript("JSON.stringify(window.__mustardHooked||[])") { raw ->
            if (finished.get()) return@evaluateJavascript
            val arr = runCatching {
                val v = JSONTokener(raw ?: "[]").nextValue()
                if (v is String) JSONArray(v) else JSONArray()
            }.getOrNull() ?: JSONArray()
            runCatching { result.put("hooked", arr) }
            close(result)
        }
    }

    // ---------------- 收摊 ----------------

    fun close(payload: JSONObject) {
        if (!finished.compareAndSet(false, true)) return
        timeoutTask?.let { runCatching { webHostMain.removeCallbacks(it) } }
        waitTask?.let { runCatching { webHostMain.removeCallbacks(it) } }
        scriptTask?.let { runCatching { webHostMain.removeCallbacks(it) } }
        hookTask?.let { runCatching { webHostMain.removeCallbacks(it) } }
        timeoutTask = null
        waitTask = null
        scriptTask = null
        hookTask = null

        val w = web
        web = null

        if (!payload.has("url")) runCatching { payload.put("url", spec.url) }
        if (payload.optBoolean("ok", false)) {
            val map = cookiesJson()
            runCatching { payload.put("cookies", map) }
            // 拼一份「整串 Cookie」：插件塞进请求头/下载器时不用再自己拼
            val flat = ArrayList<String>()
            val keys = map.keys()
            while (keys.hasNext()) {
                val d = keys.next()
                cookiePairs(map.optString(d)).forEach { flat.add(it) }
            }
            runCatching { payload.put("cookie", flat.joinToString("; ")) }
        }
        holder.set(payload)

        runCatching {
            if (w != null) {
                w.stopLoading()
                (w.parent as? ViewGroup)?.removeView(w)
                w.destroy()
            }
        }
        latch.countDown()
    }

    /** 收尾时读 CookieManager（主线程；`getCookie` 依赖当前线程的 Looper） */
    private fun cookiesJson(): JSONObject {
        val map = JSONObject()
        val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return map
        runCatching { cm.flush() }
        val hosts = LinkedHashSet<String>()
        hostOfUrl(spec.url).takeIf { it.isNotBlank() }?.let { hosts.add(it) }
        spec.cookieDomains.forEach { d -> hostOfUrl(d).takeIf { it.isNotBlank() }?.let { hosts.add(it) } }
        for (h in hosts) {
            val c = runCatching { cm.getCookie("https://$h") }.getOrNull()
            if (!c.isNullOrBlank()) runCatching { map.put(h, c) }
        }
        return map
    }
}

// ---------------- 文件级辅助（隐藏 WebView 与桥共用） ----------------

/** 统一的失败形状 `{ok:false, error:{code,message}}` */
internal fun webHostFail(code: String, message: String): JSONObject =
    JSONObject().put("ok", false)
        .put("error", JSONObject().put("code", code).put("message", message))

/**
 * 把 `https://a.b/c?d=1` / `.a.b` / `a.b:8080/x` 统一成主机名（解析不出来返回空串）。
 *
 * ★ 给 CookieManager.getCookie 用：它要的是 URL 形态的主机（带 scheme 才认），
 *   而插件清单里的白名单是「主机名」形态。
 */
internal fun hostOfUrl(raw: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return ""
    val h = if (t.startsWith("http://", true) || t.startsWith("https://", true)) {
        runCatching { java.net.URI(t).host }.getOrNull()
    } else {
        t.substringBefore('/').substringBefore('?').removePrefix(".")
    }
    return h?.trim()?.removePrefix(".")?.removeSuffix(".") ?: ""
}

/** `evaluateJavascript` 回传的是「再把返回值 JSON 序列化一次」的文本，这里脱一层 */
private fun decodeJsString(raw: String?): String {
    if (raw.isNullOrBlank() || raw == "null") return ""
    return runCatching {
        val v = JSONTokener(raw).nextValue()
        if (v is String) v else ""
    }.getOrDefault("")
}

/** 包一层脚本返回的 `{ok,value|error}` → 宿主的统一形状 */
private fun parseScriptResult(text: String): JSONObject {
    val inner = runCatching { JSONObject(text) }.getOrNull()
        ?: return webHostFail("E_EVAL", "脚本结果不是预期 JSON")
    if (!inner.optBoolean("ok", false)) {
        return webHostFail("E_EVAL", inner.optString("error").ifBlank { "脚本执行失败" })
    }
    val value = inner.opt("value")
    val asText: String = when {
        value == null || value === JSONObject.NULL -> ""
        value is String -> value
        else -> value.toString()
    }
    return JSONObject().put("ok", true).put("value", asText)
}

/** `a=1; b=2` → `["a=1","b=2"]`（丢掉不合法的片段） */
private fun cookiePairs(cookie: String): List<String> =
    cookie.split(';').mapNotNull { part ->
        val p = part.trim()
        val eq = p.indexOf('=')
        if (eq <= 0) null else p
    }

/**
 * hook 脚本：把页面自己的 `fetch` / `XMLHttpRequest` 包一层，命中 URL 正则的响应体
 * 缓存到 `window.__mustardHooked`（最多 20 条、单条截断 200KB，防止把整站数据灌进内存）。
 *
 * ★ 整段包在 try/catch 里：任何异常都只吞掉，绝不影响页面自身脚本。
 * ★ 有 `__mustardHookOn` 幂等 guard：document-start 注入 + 运行期兜底注入可以并存。
 * ★ 用 `resp.clone()` 读响应体，不消费页面自己的 body；XHR 只读 `responseText`/`response`。
 */
private const val HOOK_JS: String = """
(function(){
  try {
    if (window.__mustardHookOn) return;
    window.__mustardHookOn = true;
    if (!window.__mustardHooked) window.__mustardHooked = [];
    var P = __MUSTARD_HOOK_PATTERN__;
    var re = null;
    try { re = new RegExp(P, 'i'); } catch (e) { re = null; }
    function hit(u) {
      try {
        var s = String(u);
        return re ? re.test(s) : s.indexOf(P) >= 0;
      } catch (e) { return false; }
    }
    var CAP = 200000, MAXN = 20;
    function rec(u, b) {
      try {
        if (window.__mustardHooked.length >= MAXN) return;
        if (!hit(u)) return;
        var s = (typeof b === 'string') ? b : String(b);
        if (s.length > CAP) s = s.slice(0, CAP);
        window.__mustardHooked.push({ url: String(u), body: s });
      } catch (e) {}
    }
    var of = window.fetch;
    if (typeof of === 'function' && !of.__mustardWrapped) {
      var nf = function (input, init) {
        var u = (typeof input === 'string') ? input : (input && input.url) || '';
        var p = of.apply(this, arguments);
        try {
          if (hit(u) && p && typeof p.then === 'function') {
            p.then(function (resp) {
              try { resp.clone().text().then(function (t) { rec(u, t); }, function () {}); } catch (e) {}
            }, function () {});
          }
        } catch (e) {}
        return p;
      };
      nf.__mustardWrapped = true;
      window.fetch = nf;
    }
    var X = window.XMLHttpRequest;
    if (X && X.prototype && !X.prototype.__mustardWrapped) {
      var op = X.prototype.open, sd = X.prototype.send;
      X.prototype.open = function (m, u) {
        try { this.__mustardUrl = u; } catch (e) {}
        return op.apply(this, arguments);
      };
      X.prototype.send = function () {
        var x = this;
        try {
          x.addEventListener('load', function () {
            try {
              var u = x.__mustardUrl || '';
              var t = '';
              var rt = x.responseType;
              if (rt === '' || rt === 'text') t = x.responseText;
              else if (rt === 'json') t = JSON.stringify(x.response);
              rec(u, t);
            } catch (e) {}
          });
        } catch (e) {}
        return sd.apply(this, arguments);
      };
      X.prototype.__mustardWrapped = true;
    }
  } catch (e) {}
})()
"""

/**
 * `openWeb` 的结果总线：桥（[PluginRuntime.PluginBridge]）阻塞等，[PluginWebActivity] 交付。
 *
 * ★ 为什么用「请求 id → 回调」而不是单例字段：插件可以并发跑（不同插件的 WebView 各跑各的），
 *   单例字段会串台。id 由桥在调用时生成，交付后立刻从表里删掉。
 * ★ Activity 只存弱引用：页面被系统回收时不该被这里攥住。
 */
object PluginWebBus {

    private val main = Handler(Looper.getMainLooper())
    private val pending = ConcurrentHashMap<String, (JSONObject) -> Unit>()
    private val windows = ConcurrentHashMap<String, WeakReference<Activity>>()

    fun register(requestId: String, onResult: (JSONObject) -> Unit) {
        pending[requestId] = onResult
    }

    fun attach(requestId: String, activity: Activity) {
        windows[requestId] = WeakReference(activity)
    }

    fun detach(requestId: String) {
        windows.remove(requestId)
    }

    /** 交付结果（只有第一次有效，之后表里已经没有这条 id 了） */
    fun deliver(requestId: String, result: JSONObject) {
        windows.remove(requestId)
        pending.remove(requestId)?.invoke(result)
    }

    /** 宿主超时/取消：让页面自己退出（退出时 `onDestroy` 会补一条 canceled） */
    fun close(requestId: String) {
        val activity = windows.remove(requestId)?.get() ?: return
        main.post { runCatching { if (!activity.isFinishing) activity.finish() } }
    }
}
