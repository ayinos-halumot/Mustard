package com.mustard.app.plugin

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.mustard.app.R
import com.mustard.app.ui.theme.ComposeEmptyActivityTheme
import com.mustard.app.ui.theme.LocaleController
import com.mustard.app.util.AppStrings
import com.mustard.app.util.DiagnosticLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 插件自带登录页容器：把插件包里的 `login.html` 当成一个**看得见、可操作**的登录界面打开。
 *
 * 目的只有一个：**以后改登录不用重编译 APK** —— 作者把登录页放进插件包（`files/plugins/<id>/login.html`），
 * 在 `plugin.json` 里写 `login: {mode:"page", page:"login.html", cookieDomains:[…], title:"…"}`，
 * 宿主就用这个页面替代通用的配置驱动表单。
 *
 * 供货方式与插件解析页完全一致（复用 [PluginRuntime.servePluginFile]）：页面地址是
 * `https://mustard.local/<插件id>/<login.page>?plugin=<插件id>`，文件取自 `files/plugins/<插件id>/`。
 *
 * 页面能用的桥（见 [PluginLoginPageFacade]）：`request` / `cookies` / `kv.*` / `session` / `session.save` /
 * `log`，以及本页专用的 **`mustard.loginDone({ok, cookie?, extra?, message?})`**。
 * **不注入**插件解析用的 `finish`。
 *
 * 落库：Cookie 由宿主抓（`cookieDomains` 的整域 Cookie），`extra` 来自 `loginDone`；
 * 两者合并后交给 [PluginLoginPage.save]（内部复用 [PluginGenericLogin] 的 `saveWeb` / `saveCookie`）。
 *
 * ★ 安全限制：[PluginLoginPage.access] 只放行**Mustard 官方库来源**的插件，第三方来源由
 *   [PluginLoginHostActivity] 拒绝并回落默认登录页；本页再校验一次（防被直接启动）。
 */
class PluginLoginWebActivity : ComponentActivity() {

    companion object {
        const val EXTRA_PLUGIN_ID = "plugin_id"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var plugin: PluginManifest
    private lateinit var spec: PluginManifest.LoginSpec

    private var webRef: WebView? = null
    private var bridge: PluginLoginPageBridge? = null

    /** 页面用 loginDone 显式给的 Cookie（优先于宿主抓取） */
    private var pendingCookie = ""
    /** 最近一次抓到的 Cookie（自动检测/手动保存共用） */
    private var lastCookie = ""
    /** 页面用 loginDone 交回的 extra（多次调用会累积合并） */
    private var pendingExtra = JSONObject()
    /** 已成功落库并关闭：防止 onPageFinished 之类的回调再触发一次保存 */
    private var finished = false

    private var statusText by mutableStateOf("")
    private var saving by mutableStateOf(false)
    private var bannerVisible by mutableStateOf(true)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleController.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val pluginId = intent.getStringExtra(EXTRA_PLUGIN_ID).orEmpty()
        val loaded = PluginStore.get(pluginId)
        val manifest = if (loaded?.login != null) loaded else null
        if (manifest == null) {
            toast(AppStrings.get(R.string.lg_no_login_state))
            finish()
            return
        }
        // 二次校验：来源不是官方库 / 页面路径不合法时本页不渲染任何插件内容
        when (PluginLoginPage.access(this, manifest)) {
            PluginLoginPage.Access.OK -> Unit

            PluginLoginPage.Access.SOURCE_DENIED -> {
                toast(AppStrings.get(R.string.lg_page_source_denied))
                finish()
                return
            }

            PluginLoginPage.Access.PAGE_MISSING -> {
                toast(AppStrings.get(R.string.lg_page_missing))
                finish()
                return
            }

            PluginLoginPage.Access.NOT_PAGE -> {
                finish()
                return
            }
        }

        plugin = manifest
        spec = manifest.login!!
        statusText = AppStrings.get(R.string.lg_page_saved_hint)

        setContent {
            ComposeEmptyActivityTheme {
                LoginPageScreen(
                    title = spec.title.ifBlank { AppStrings.get(R.string.lg_page_title_for, plugin.name) },
                    status = statusText,
                    saving = saving,
                    bannerVisible = bannerVisible,
                    onDismissBanner = { bannerVisible = false },
                    onSave = { saveAndFinish() },
                    onBack = { finish() },
                    onCreateWeb = { context -> createWebView(context) }
                )
            }
        }
    }

    // ---------------- WebView ----------------

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context): WebView {
        val web = WebView(context)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.databaseEnabled = true
        CookieManager.getInstance().setAcceptCookie(true)
        // 登录页常把「业务站 + 单点登录域」组合起来用，不放开第三方 Cookie 会卡在跳转
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        // 页面里的 window.open / alert 没有 WebChromeClient 会卡住流程（与插件授权页一致）
        web.webChromeClient = WebChromeClient()

        val pageBridge = PluginLoginPageBridge(applicationContext, plugin) { payload -> onLoginDone(payload) }
        bridge = pageBridge

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                // 只有本插件的伪 URL 走包内文件；其余（页面引用的外链资源）交给真实网络
                val path = PluginRuntime.pagePath(plugin.id, request.url.toString()) ?: return null
                return PluginRuntime.servePluginFile(
                    context = this@PluginLoginWebActivity,
                    plugin = plugin,
                    path = path,
                    facade = PluginLoginPageFacade.SCRIPT
                )
            }

            override fun onPageFinished(view: WebView, url: String) {
                harvest(finishWhenReady = true)
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                if (!request.isForMainFrame) return
                statusText = AppStrings.get(R.string.lg_page_load_failed)
                DiagnosticLog.warn(
                    "plugin_login",
                    "page_load_failed",
                    "plugin=${plugin.id} code=${error.errorCode}"
                )
            }
        }

        // ★ 桥必须在 loadUrl 之前挂上：页面脚本是首个 <script> 就跑 window.mustard
        pageBridge.attach(web)
        web.loadUrl(
            PluginRuntime.pageUrl(plugin.id, PluginLoginPage.pageFile(spec)) +
                "?plugin=" + Uri.encode(plugin.id)
        )
        webRef = web
        return web
    }

    /**
     * 抓一次登录态。
     *
     * @param finishWhenReady `true` = 页面加载完成后调用：清单声明了 `web.requiredCookies` 且全部出现时
     *   视为已登录，直接保存关闭；没声明必需 Cookie 时**不自动关闭**（页面可能只是刚加载、还没登录），
     *   把结果留给用户点「保存」或页面调 `loginDone`。
     *
     * ★ CookieManager 只能在主线程用，本方法的所有调用点都在主线程。
     */
    private fun harvest(finishWhenReady: Boolean) {
        runCatching { CookieManager.getInstance().flush() }
        val cookie = runCatching { PluginGenericLogin.probeCookies(plugin, spec) }.getOrDefault("")
        if (cookie.isNotBlank()) lastCookie = cookie
        if (!finishWhenReady) return
        if (cookie.isBlank()) return
        if (!meetsRequiredCookies(cookie)) {
            statusText = AppStrings.get(R.string.lg_page_detected)
            return
        }
        saveAndFinish()
    }

    /** 清单里的 `login.web.requiredCookies` 是否全部出现在 Cookie 串里 */
    private fun meetsRequiredCookies(cookie: String): Boolean {
        val required = spec.webRequiredCookies
        if (required.isEmpty()) return false
        val names = cookie.split(';')
            .mapNotNull { part -> part.substringBefore('=', "").trim().takeIf { it.isNotBlank() } }
            .toSet()
        return required.all { names.contains(it) }
    }

    // ---------------- 交回结果 ----------------

    /**
     * 页面调用 `mustard.loginDone(...)`。
     *
     * - `ok=false`：只提示 `message`（页面保留，用户可以重试）；
     * - `ok=true`：`extra` / `cookie` 合并进待保存状态后立刻落库并关闭。
     */
    private fun onLoginDone(payload: JSONObject) {
        runOnUiThread {
            payload.optJSONObject("extra")?.let { mergeExtra(it) }
            val cookie = payload.optString("cookie")
            if (cookie.isNotBlank()) pendingCookie = cookie

            if (!payload.optBoolean("ok", true)) {
                val message = payload.optString("message").ifBlank { AppStrings.get(R.string.lg_no_login_state) }
                toast(message)
                statusText = message
                return@runOnUiThread
            }
            saveAndFinish()
        }
    }

    private fun mergeExtra(extra: JSONObject) {
        extra.keys().forEach { key ->
            val value = extra.optString(key)
            if (key.isNotBlank() && value.isNotBlank()) pendingExtra.put(key, value)
        }
    }

    /** 抓 Cookie（页面没显式给时）→ 合并 extra → 落库 → 关闭并返回成功 */
    private fun saveAndFinish() {
        if (saving || finished) return
        saving = true
        statusText = AppStrings.get(R.string.lg_page_saving)

        val cookie = pendingCookie.ifBlank {
            harvest(finishWhenReady = false)
            lastCookie
        }
        val extraMap = LinkedHashMap<String, String>()
        pendingExtra.keys().forEach { key -> extraMap[key] = pendingExtra.optString(key) }

        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { PluginLoginPage.save(applicationContext, plugin, spec, cookie, extraMap) }
            }.getOrElse {
                PluginGenericLogin.Outcome(false, it.message ?: AppStrings.get(R.string.lg_no_login_state))
            }
            saving = false
            if (result.ok) {
                finished = true
                toast(AppStrings.get(R.string.lg_login_success))
                setResult(RESULT_OK)
                finish()
            } else {
                val message = result.message.ifBlank { AppStrings.get(R.string.lg_no_login_state) }
                toast(message)
                statusText = message
            }
        }
    }

    private fun toast(text: String) {
        if (text.isBlank()) return
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        webRef?.let { web ->
            runCatching {
                web.stopLoading()
                web.destroy()
            }
        }
        webRef = null
        bridge?.destroy()
        bridge = null
        scope.cancel()
        super.onDestroy()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LoginPageScreen(
    title: String,
    status: String,
    saving: Boolean,
    bannerVisible: Boolean,
    onDismissBanner: () -> Unit,
    onSave: () -> Unit,
    onBack: () -> Unit,
    onCreateWeb: (Context) -> WebView
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = AppStrings.get(R.string.lg_back))
                    }
                },
                actions = {
                    TextButton(onClick = onSave, enabled = !saving) {
                        Text(AppStrings.get(R.string.lg_save))
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            // ★ 提示条套在一个**常驻** Box 里：直接写 `if (bannerVisible) Surface{}` 会让 Column 的子项
            //   数量随关闭提示而变化，下面的 AndroidView 槽位跟着动（WebView 可能被重新挂载）。
            Box(Modifier.fillMaxWidth()) {
                if (bannerVisible) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .padding(start = 16.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            // ★ 只说明「谁提供了这一页」，不带任何平台/账号信息
                            Text(
                                text = AppStrings.get(R.string.lg_page_provided),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = onDismissBanner) {
                                Icon(
                                    Icons.Filled.Close,
                                    contentDescription = AppStrings.get(R.string.lg_got_it)
                                )
                            }
                        }
                    }
                }
            }

            AndroidView(
                modifier = Modifier.fillMaxWidth().weight(1f),
                factory = { context -> onCreateWeb(context) }
            )

            if (status.isNotBlank()) {
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        }
    }
}
