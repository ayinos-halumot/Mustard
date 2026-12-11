package com.mustard.app.plugin

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 插件用「隐藏 WebView」跑脚本的通道（`mustard.webviewEval`）。
 *
 * ★ 为什么必须要真的 WebView：有些站点的数据只有在页面里跑完 JS 才存在（JS 挑战、
 *   渲染进 DOM 的数据）。纯 HTTP 请求拿不到，宿主也不能替插件去逆向每个站点。
 *
 * ★ 线程：`WebView` 只能在创建它的线程上操作，所以整段都在主线程；**调用方是 JS 桥线程**
 *   （绝不能是主线程，否则 `await` 会把主线程锁死 —— 这里的 [eval] 会先挡掉这种调用）。
 *
 * ★ 收摊：无论成功 / 失败 / 超时，最后都在主线程 `stopLoading` + 从窗口摘掉 + `destroy()`，
 *   不会留下野 WebView。硬超时 [EVAL_TIMEOUT_MS]（30s）是兜底，超时也会走同一条收摊路径。
 */
object PluginWebHost {

    /** 一次 `webviewEval` 的硬超时（含页面加载 + waitMs + 脚本执行） */
    const val EVAL_TIMEOUT_MS = 30_000L

    /** `waitMs` 上限：等页面自己跑完初始化用的，太长只会白占资源 */
    private const val MAX_WAIT_MS = 20_000L

    private val main = Handler(Looper.getMainLooper())

    /**
     * 打开 [url]，页面加载完成后再等 [waitMs] 毫秒，注入 [script] 并把它的返回值拿回来。
     *
     * @return `{ok:true, value:"<脚本返回值，字符串化>"}` 或 `{ok:false, error:{code,message}}`。
     *         脚本自己抛异常时返回 `E_EVAL`，页面打不开返回 `E_PAGE_ERROR`，30s 没结果返回 `E_EVAL_TIMEOUT`。
     */
    fun eval(context: Context, url: String, script: String, waitMs: Long): JSONObject {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return fail("E_THREAD", "webviewEval 不能在主线程调用")
        }
        val latch = CountDownLatch(1)
        val holder = AtomicReference<JSONObject>()
        val finished = AtomicBoolean(false)
        var web: WebView? = null

        /** 主线程收摊：摘窗口 + destroy，结果只交付一次 */
        fun close(payload: JSONObject) {
            val w = web
            web = null
            if (!finished.compareAndSet(false, true)) return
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

        fun inject(js: String) {
            val w = web ?: return
            if (finished.get()) return
            // 包一层 try/catch：evaluateJavascript 拿不到「脚本抛异常」这件事（回调只会是 "null"），
            // 包起来以后插件能分清「脚本挂了」和「脚本返回了 null」。
            val wrapped = "(function(){try{var __v=eval(" + JSONObject.quote(js) + ");" +
                "return JSON.stringify({ok:true,value:(__v===undefined?null:__v)});}" +
                "catch(e){return JSON.stringify({ok:false,error:String((e&&e.message)||e)});}})()"
            w.evaluateJavascript(wrapped) { raw -> close(parseEval(raw)) }
        }

        fun spawn() {
            try {
                val activity = attachActivity()
                val w = WebView(activity ?: context)
                web = w
                w.settings.javaScriptEnabled = true
                w.settings.domStorageEnabled = true
                w.settings.databaseEnabled = true
                if (activity != null) {
                    // 1×1 全透明挂到窗口：不挂窗口时 requestAnimationFrame 不跑、visibilityState 也不对，
                    // 站点的初始化脚本（尤其 JS 挑战）会一直卡在初始化。
                    activity.addContentView(w, ViewGroup.LayoutParams(1, 1))
                    w.alpha = 0f
                }
                w.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, pageUrl: String?) {
                        main.postDelayed({ inject(script) }, waitMs.coerceIn(0L, MAX_WAIT_MS))
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        if (request?.isForMainFrame != true) return
                        close(fail("E_PAGE_ERROR", "页面加载失败：" + (error?.description ?: "未知错误")))
                    }
                }
                w.loadUrl(url)
                main.postDelayed(
                    { close(fail("E_EVAL_TIMEOUT", "webviewEval 超时（${EVAL_TIMEOUT_MS / 1000}s）")) },
                    EVAL_TIMEOUT_MS
                )
            } catch (t: Throwable) {
                close(fail("E_EVAL", t.message ?: "隐藏 WebView 创建失败"))
            }
        }

        main.post { spawn() }
        val done = latch.await(EVAL_TIMEOUT_MS + 5_000L, TimeUnit.MILLISECONDS)
        if (!done) {
            // 理论上走不到（30s 的定时器先到），留一条后路：再往主线程排一次收摊
            main.post { close(fail("E_EVAL_TIMEOUT", "webviewEval 超时（宿主回收）")) }
            return fail("E_EVAL_TIMEOUT", "webviewEval 超时（${EVAL_TIMEOUT_MS / 1000}s）")
        }
        return holder.get() ?: fail("E_EVAL", "隐藏 WebView 没有返回结果")
    }

    /** 能挂隐藏 WebView 的前台 Activity（没有就退回普通 Context：加载/求值仍可用，只是不跑 rAF） */
    private fun attachActivity(): Activity? =
        com.mustard.app.data.network.video.HeadlessWebView.currentActivity()
            ?.takeIf { !it.isFinishing && !it.isDestroyed }

    /**
     * `evaluateJavascript` 的回调是「返回值再 JSON 序列化」的文本：
     * 我们的包装脚本返回的是字符串，所以这里先脱一层引号，再解析里面的 `{ok,value}`。
     */
    private fun parseEval(raw: String?): JSONObject {
        if (raw.isNullOrBlank() || raw == "null") return fail("E_EVAL", "脚本没有返回值")
        val text = runCatching {
            val v = org.json.JSONTokener(raw).nextValue()
            if (v is String) v else null
        }.getOrNull() ?: return fail("E_EVAL", "脚本返回了非字符串结果")
        val inner = runCatching { JSONObject(text) }.getOrNull()
            ?: return fail("E_EVAL", "脚本结果不是预期 JSON")
        if (!inner.optBoolean("ok", false)) {
            return fail("E_EVAL", inner.optString("error").ifBlank { "脚本执行失败" })
        }
        val value = inner.opt("value")
        val asText: String = when {
            value == null || value === JSONObject.NULL -> ""
            value is String -> value
            else -> value.toString()
        }
        return JSONObject().put("ok", true).put("value", asText)
    }

    private fun fail(code: String, message: String): JSONObject =
        JSONObject().put("ok", false)
            .put("error", JSONObject().put("code", code).put("message", message))
}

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
