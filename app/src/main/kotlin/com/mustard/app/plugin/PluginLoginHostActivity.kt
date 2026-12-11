package com.mustard.app.plugin

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.mustard.app.R
import com.mustard.app.ui.login.GenericLoginScreen
import com.mustard.app.ui.theme.ComposeEmptyActivityTheme
import com.mustard.app.ui.theme.LocaleController
import com.mustard.app.util.AppStrings

/**
 * 插件登录宿主：**所有插件登录的唯一入口**，按清单决定打开哪个登录页。
 *
 * 分发规则：清单里声明了 `login` 就打开登录页 ——
 * `login.mode = "page"` 且来源是 Mustard 官方库时交给 [PluginLoginWebActivity]（插件自带 `login.html`），
 * 其余（含 mode 为 `page` 但来源不允许 / 页面没配好）一律走配置驱动的通用页 [GenericLoginScreen]；
 * 没有 `login` 则退回通用 WebView 兜底页
 * （[PluginLoginActivity]，保持旧行为，不会出现「点了登录什么都没发生」）。
 *
 * ★ 2026-12 起**取消了按插件 id 分发到原版专用登录页**：
 *   原版专用页（[com.mustard.app.ui.login.QuarkLoginScreen] / [com.mustard.app.ui.login.XunleiLoginScreen] /
 *   [com.mustard.app.ui.login.VideoLoginScreen]）只服务 YunX 自己的账号页，插件登录不再借用它们。
 *   四个原本借用的平台（quark / xunlei / bilibili / xiaohongshu）改用通用页的两个入口：
 *   - **网页登录**：打开清单里的 `login.web.url`（缺省回落到 `login.url`），登录完成后自动抓
 *     `cookieDomains` 的 Cookie + `web.extract` 的页面令牌；
 *   - **手动填 Cookie**：任何插件都保留的兜底入口。
 *   它们的 Kotlin 文件仍保留在原处（原版账号页还在用），只是不再作为插件登录的入口。
 *
 * ★ **双写**：登录成功后由 [PluginGenericLogin.persist] 一次写两处 ——
 *   插件账号表 [PluginAccounts]（插件侧 `session()` 读这里）+ 原版账号表（该平台在原版有对应仓库/表时才写，
 *   如 `quark_account` / `uc_account` / `video_account` 等），保证「插件登录」与「网盘认证页登录」看到同一个账号。
 */
class PluginLoginHostActivity : ComponentActivity() {

    companion object {
        const val EXTRA_PLUGIN_ID = "plugin_id"

        /**
         * 插件卡片是否该显示「登录」入口：清单里声明了 `login` 就显示。
         *
         * 以前这里还额外放行「有原版登录页的四个平台」，现在它们全部走通用页，判定条件因此只剩配置一项 ——
         * 新平台只要在 `plugin.json` 里写好 `login`，不用改宿主就会出现登录入口。
         */
        fun hasLogin(plugin: PluginManifest): Boolean = plugin.login != null
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleController.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val pluginId = intent.getStringExtra(EXTRA_PLUGIN_ID).orEmpty()
        val plugin = PluginStore.get(pluginId)
        val spec = plugin?.login

        // 插件没装 / 清单里没有 login：转发给通用 WebView 兜底页（旧行为，保证不出现空白页）
        if (plugin == null || spec == null) {
            startActivity(
                Intent(this, PluginLoginActivity::class.java)
                    .putExtra(PluginLoginActivity.EXTRA_PLUGIN_ID, pluginId)
            )
            finish()
            return
        }

        // 自带登录页（login.mode = "page"）：交给 [PluginLoginWebActivity]，但**只放行官方库来源**。
        // 第三方来源 / 页面没配好时只提示，不关闭本页 —— 继续往下渲染默认登录页，用户照样能登录。
        if (spec.mode == PluginLoginMode.PAGE) {
            when (PluginLoginPage.access(this, plugin)) {
                PluginLoginPage.Access.OK -> {
                    startActivity(
                        Intent(this, PluginLoginWebActivity::class.java)
                            .putExtra(PluginLoginWebActivity.EXTRA_PLUGIN_ID, pluginId)
                    )
                    finish()
                    return
                }

                PluginLoginPage.Access.SOURCE_DENIED ->
                    Toast.makeText(this, AppStrings.get(R.string.lg_page_source_denied), Toast.LENGTH_LONG).show()

                PluginLoginPage.Access.PAGE_MISSING ->
                    Toast.makeText(this, AppStrings.get(R.string.lg_page_missing), Toast.LENGTH_LONG).show()

                PluginLoginPage.Access.NOT_PAGE -> Unit
            }
        }

        setContent {
            ComposeEmptyActivityTheme {
                PluginGenericLoginPage(plugin = plugin, spec = spec, onFinish = { finish() })
            }
        }
    }
}

/**
 * 通用登录页与 [PluginGenericLogin] 的接线：页面只负责交互，网络与落库都在引擎里。
 *
 * 回调约定与 [GenericLoginScreen] 一致：返回 `null` = 成功（页面会提示并关页），
 * 返回字符串 = 要展示给用户的错误文案（页面保留，用户可以重试）。
 */
@Composable
private fun PluginGenericLoginPage(
    plugin: PluginManifest,
    spec: PluginManifest.LoginSpec,
    onFinish: () -> Unit
) {
    val context = LocalContext.current.applicationContext

    /** [PluginGenericLogin.Outcome] → 界面约定的「错误文案 / null」 */
    fun outcome(result: PluginGenericLogin.Outcome): String? =
        if (result.ok) null else result.message

    GenericLoginScreen(
        pluginName = plugin.name,
        userAgent = spec.ua.takeIf { it.isNotBlank() && it != "desktop" } ?: plugin.ua,
        spec = spec,
        // 网页登录地址不是插件自己声明的域时，整页不出现网页登录入口（详见引擎的 webEntryAllowed）
        webEntryAllowed = PluginGenericLogin.webEntryAllowed(plugin),
        onBack = onFinish,
        onSaved = onFinish,
        onPasswordLogin = { account, password, captcha ->
            outcome(PluginGenericLogin.loginWithPassword(context, plugin, account, password, captcha))
        },
        onSmsSend = { account ->
            outcome(PluginGenericLogin.sendSms(context, plugin, account))
        },
        onSmsLogin = { account, code ->
            outcome(PluginGenericLogin.loginWithSms(context, plugin, account, code))
        },
        onSaveCookie = { cookie ->
            outcome(PluginGenericLogin.saveCookie(context, plugin, cookie))
        },
        onWebProbe = { PluginGenericLogin.probeCookies(plugin, spec) },
        onWebSave = { cookie, extra ->
            outcome(PluginGenericLogin.saveWeb(context, plugin, cookie, extra))
        },
        onCaptchaRefresh = { PluginGenericLogin.fetchCaptcha(plugin) }
    )
}
