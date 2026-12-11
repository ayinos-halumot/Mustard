package com.mustard.app.plugin

import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.mustard.app.ui.theme.ComposeEmptyActivityTheme
import org.json.JSONObject

/**
 * 插件授权页：给插件一个**看得见、能操作**的 WebView（扫码登录、滑块、点「同意」之类），
 * 用户点「完成」后宿主把 [EXTRA_DOMAINS] 这些域的 Cookie 抓出来交给插件（`mustard.openWeb`）。
 *
 * ★ 为什么不让插件自己开 WebView：插件跑在隐藏 WebView 里，拿不到前台窗口，也没法保证
 *   用户操作完是「哪一刻」结束。这页由宿主管生命周期，插件只等一个结果。
 *
 * ★ 取消：用户按返回/点左上角 → Activity 结束 → [onDestroy] 补一条
 *   `{ok:false, canceled:true}`，插件的 `openWeb` 立刻返回（不会一直挂着）。
 *
 * ★ 泄漏：WebView 在 [onDestroy] 里 `destroy()`；结果总线只存 Activity 的弱引用。
 */
class PluginWebActivity : ComponentActivity() {

    companion object {
        const val EXTRA_REQUEST_ID = "plugin_web_request_id"
        const val EXTRA_URL = "plugin_web_url"
        const val EXTRA_TITLE = "plugin_web_title"
        const val EXTRA_DOMAINS = "plugin_web_domains"
    }

    private var requestId = ""
    private var domains: List<String> = emptyList()
    private var delivered = false
    private var webRef: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        requestId = intent.getStringExtra(EXTRA_REQUEST_ID).orEmpty()
        val url = intent.getStringExtra(EXTRA_URL).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "插件授权" }
        domains = intent.getStringArrayListExtra(EXTRA_DOMAINS)
            ?.mapNotNull { it.trim().takeIf { d -> d.isNotBlank() } }
            ?: emptyList()
        if (domains.isEmpty()) {
            domains = listOfNotNull(runCatching { java.net.URI(url).host }.getOrNull())
        }
        if (requestId.isBlank() || url.isBlank()) {
            // 参数不全：直接结束，桥那边会等到超时（正常流程不会走到这里）
            finish()
            return
        }

        PluginWebBus.attach(requestId, this)

        setContent {
            ComposeEmptyActivityTheme {
                WebScreen(
                    url = url,
                    title = title,
                    onWeb = { webRef = it },
                    onDone = { finishWithCookies() },
                    onCancel = { finish() }
                )
            }
        }
    }

    /** 抓 Cookie → 交付 → 关闭页面 */
    private fun finishWithCookies() {
        deliver(harvest())
        finish()
    }

    /** 抓 [domains] 的 Cookie：既给「按域分组」的，也给一份拼好的整串，插件用哪种都行 */
    private fun harvest(): JSONObject {
        val cm = CookieManager.getInstance()
        runCatching { cm.flush() }
        val map = JSONObject()
        val joined = ArrayList<String>()
        domains.forEach { d ->
            val cookie = runCatching { cm.getCookie(httpUrl(d)) }.getOrNull()
            if (!cookie.isNullOrBlank()) {
                map.put(d, cookie)
                joined.add(cookie)
            }
        }
        return JSONObject()
            .put("ok", true)
            .put("url", intent.getStringExtra(EXTRA_URL).orEmpty())
            .put("cookies", map)
            .put("cookie", joined.joinToString("; "))
    }

    private fun httpUrl(domain: String): String =
        if (domain.startsWith("http://") || domain.startsWith("https://")) domain else "https://$domain"

    private fun deliver(result: JSONObject) {
        if (delivered) return
        delivered = true
        PluginWebBus.deliver(requestId, result)
    }

    override fun onDestroy() {
        webRef?.let { w -> runCatching {
            w.stopLoading()
            w.destroy()
        } }
        webRef = null
        if (!delivered) {
            deliver(
                JSONObject()
                    .put("ok", false)
                    .put("canceled", true)
                    .put(
                        "error",
                        JSONObject().put("code", "E_CANCELED").put("message", "用户取消了操作")
                    )
            )
        }
        PluginWebBus.detach(requestId)
        super.onDestroy()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebScreen(
    url: String,
    title: String,
    onWeb: (WebView) -> Unit,
    onDone: () -> Unit,
    onCancel: () -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onCancel) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "取消")
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            AndroidView(
                modifier = Modifier.fillMaxWidth().weight(1f),
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.databaseEnabled = true
                        CookieManager.getInstance().setAcceptCookie(true)
                        // 扫码/登录经常是「主站页面 + 第三方域」的组合，不放开第三方 Cookie 会一直转圈
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        // 与 YunX 登录页一致：window.open / alert 缺 WebChromeClient 会卡住流程
                        webChromeClient = WebChromeClient()
                        webViewClient = WebViewClient()
                        loadUrl(url)
                        onWeb(this)
                    }
                }
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "完成扫码 / 滑块 / 登录后点「完成」，宿主会把该站点的 Cookie 交给插件",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f)
                )
                Button(onClick = onDone) { Text("完成") }
            }
        }
    }
}
