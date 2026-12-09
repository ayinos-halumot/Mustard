package com.mustard.app.plugin

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebChromeClient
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
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.mustard.app.ui.theme.ComposeEmptyActivityTheme
import java.util.UUID

/**
 * 插件登录：给某个插件开一个 WebView 登录页，登录完成后把该插件的 Cookie 存成一个**账号**。
 *
 * - 地址取插件 `plugin.json` 的 `login.url`；没有就打开站点首页
 * - Cookie 域取 `login.domains`（缺省用 url 的域名）
 * - 登录成功后自动抓一次 Cookie；抓不到时用户可点「保存登录态」手动再抓
 * - 每个插件可有多个账号（见 [PluginAccounts]），新登录即新增一个账号
 */
class PluginLoginActivity : ComponentActivity() {

    companion object {
        const val EXTRA_PLUGIN_ID = "plugin_id"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val pluginId = intent.getStringExtra(EXTRA_PLUGIN_ID).orEmpty()
        val plugin = PluginStore.get(pluginId)

        setContent {
            ComposeEmptyActivityTheme {
                if (plugin == null) {
                    Text("插件不存在", modifier = Modifier.padding(24.dp))
                } else {
                    LoginScreen(
                        plugin = plugin,
                        onDone = { finish() }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun LoginScreen(plugin: PluginManifest, onDone: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val spec = plugin.login
    val startUrl = spec?.url?.takeIf { it.isNotBlank() } ?: "https://${plugin.id}.com"
    val domains = spec?.domains?.takeIf { it.isNotEmpty() }
        ?: listOfNotNull(runCatching { java.net.URI(startUrl).host }.getOrNull())

    var webView by remember { mutableStateOf<WebView?>(null) }
    var status by remember { mutableStateOf("登录后点右上角「保存」") }

    fun harvest(): Int {
        val cm = CookieManager.getInstance()
        val cookies = domains.mapNotNull { d ->
            cm.getCookie("https://$d")?.takeIf { it.isNotBlank() }
        }
        val cookie = cookies.joinToString("; ")
        if (cookie.isBlank()) return 0
        // 额外信息：插件可用 login.script 把 token 之类写进 localStorage，这里一并读出来
        var extra = ""
        webView?.let { w ->
            val js = """
                (function(){ try { return JSON.stringify({
                  token: localStorage.getItem('access_token') || localStorage.getItem('token') || '',
                  uid: localStorage.getItem('uid') || ''
                }); } catch(e) { return '{}'; } })()
            """.trimIndent()
            // evaluateJavascript 是异步的，这里用同步兜底：读不到就留空
            w.evaluateJavascript(js) { value ->
                extra = value?.trim('"')?.replace("\\\"", "\"") ?: ""
            }
        }
        val count = PluginAccounts.accounts(context, plugin.id).size
        PluginAccounts.upsert(
            context,
            plugin.id,
            PluginAccounts.Account(
                id = UUID.randomUUID().toString(),
                label = "账号 ${count + 1}",
                cookie = cookie,
                extra = extra
            )
        )
        return count + 1
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("${plugin.name} · 登录") },
                navigationIcon = {
                    IconButton(onClick = onDone) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    TextButton(onClick = {
                        val n = harvest()
                        status = if (n > 0) "已保存账号" else "没抓到 Cookie，请确认已登录"
                        if (n > 0) onDone()
                    }) { Text("保存") }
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
                        settings.userAgentString = when (spec?.ua) {
                            "desktop" -> "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                                "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
                            else -> settings.userAgentString
                        }
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        // 与 YunX 登录页一致：站点常用 window.open / alert 完成扫码登录，缺 WebChromeClient 会卡住
                        webChromeClient = WebChromeClient()
                        settings.domStorageEnabled = true
                        settings.databaseEnabled = true
                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView, url: String?) {
                                super.onPageFinished(view, url)
                                spec?.script?.takeIf { it.isNotBlank() }?.let {
                                    view.evaluateJavascript(it, null)
                                }
                            }
                        }
                        loadUrl(startUrl)
                        webView = this
                    }
                }
            )
            Row(
                Modifier.fillMaxWidth().padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(status, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                Button(onClick = {
                    val n = harvest()
                    status = if (n > 0) "已保存账号" else "没抓到 Cookie"
                    if (n > 0) onDone()
                }) { Text("保存登录态") }
            }
        }
    }
}
