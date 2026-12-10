package com.mustard.app.plugin

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.webkit.CookieManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mustard.app.R
import com.mustard.app.data.db.AppDatabase
import com.mustard.app.data.network.QuarkApi
import com.mustard.app.data.network.XunleiApi
import com.mustard.app.data.network.video.VideoPlatform
import com.mustard.app.data.repository.QuarkAccountRepository
import com.mustard.app.data.repository.VideoAccountRepository
import com.mustard.app.data.repository.XunleiAccountRepository
import com.mustard.app.ui.SnackbarController
import com.mustard.app.ui.login.QuarkLoginScreen
import com.mustard.app.ui.login.VideoLoginScreen
import com.mustard.app.ui.login.XunleiLoginScreen
import com.mustard.app.ui.login.XunleiVerifyWebViewScreen
import com.mustard.app.ui.login.XunleiWebLoginScreen
import com.mustard.app.ui.theme.ComposeEmptyActivityTheme
import com.mustard.app.ui.theme.LocaleController
import com.mustard.app.ui.viewmodel.QuarkAccountViewModel
import com.mustard.app.ui.viewmodel.VideoAccountViewModel
import com.mustard.app.ui.viewmodel.XunleiAccountViewModel
import com.mustard.app.util.AppStrings
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

/**
 * 插件登录宿主：**能复用原版登录页的一律复用原版**，不另写一套通用 WebView。
 *
 * 分发规则（按插件 id）：
 * - `quark` → [QuarkLoginScreen]（YunX 夸克网盘登录页）
 * - `xunlei` → [XunleiLoginScreen]（含「应用内验证」与「网页登录」两个子页，与原版账号页同一套组合）
 * - `bilibili` → [VideoLoginScreen]（`VideoPlatform.BILIBILI`）
 * - `xiaohongshu` → [VideoLoginScreen]（`VideoPlatform.XHS`）
 * - 其它插件 → 转发给 [PluginLoginActivity]（通用 WebView 兜底，保持旧行为）
 *
 * ★ **双写**：原版登录页的 `onSaved` 只表示「已写进 YunX 自己的账号表」（quark_account /
 *   xunlei_account / video_account），插件侧读的是 [PluginAccounts]。所以每次登录成功后
 *   这里再从原版 DAO 读一次凭据，同步成一条插件账号，并把这条设为生效账号。
 *   少了这一步，插件卡片会一直显示未登录、插件发请求也拿不到 Cookie。
 *
 * ★ 只依赖项目已有 API：登录页、ViewModel、仓库、DAO 全部是原版现成的，没有新依赖、没有新界面。
 */
class PluginLoginHostActivity : ComponentActivity() {

    companion object {
        const val EXTRA_PLUGIN_ID = "plugin_id"

        /** 与原版账号页一一对应的插件 id（这四个必须走原版登录页） */
        const val PLUGIN_QUARK = "quark"
        const val PLUGIN_XUNLEI = "xunlei"
        const val PLUGIN_BILIBILI = "bilibili"
        const val PLUGIN_XIAOHONGSHU = "xiaohongshu"

        private val ORIGINAL_LOGIN_IDS = setOf(
            PLUGIN_QUARK,
            PLUGIN_XUNLEI,
            PLUGIN_BILIBILI,
            PLUGIN_XIAOHONGSHU
        )

        /** 该插件是否有原版登录页可复用 */
        fun hasOriginalLogin(pluginId: String): Boolean = pluginId in ORIGINAL_LOGIN_IDS

        /**
         * 插件卡片是否该显示「登录」入口。
         *
         * 有原版登录页的四个平台必然显示；其余插件只有在 `plugin.json` 里声明了 `login`
         * 才显示（否则点开只会落到一个没有地址的通用 WebView，等于假入口）。
         * 微信 / 微博原版就没有登录，插件清单也已删掉 `login`，因此不出现登录按钮。
         */
        fun hasLogin(plugin: PluginManifest): Boolean =
            hasOriginalLogin(plugin.id) || plugin.login != null
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleController.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val pluginId = intent.getStringExtra(EXTRA_PLUGIN_ID).orEmpty()

        // 没有原版登录页的插件：原样转发给通用 WebView 登录页兜底（旧行为不变）
        if (!hasOriginalLogin(pluginId)) {
            startActivity(
                Intent(this, PluginLoginActivity::class.java)
                    .putExtra(PluginLoginActivity.EXTRA_PLUGIN_ID, pluginId)
            )
            finish()
            return
        }

        val db = AppDatabase.get(this)
        val onFinish: () -> Unit = { finish() }

        setContent {
            ComposeEmptyActivityTheme {
                when (pluginId) {
                    PLUGIN_QUARK -> QuarkPluginLogin(db, onFinish)
                    PLUGIN_XUNLEI -> XunleiPluginLogin(db, onFinish)
                    PLUGIN_BILIBILI -> VideoPluginLogin(
                        db = db,
                        platform = VideoPlatform.BILIBILI,
                        pluginId = PLUGIN_BILIBILI,
                        label = "B站账号",
                        onFinish = onFinish
                    )
                    else -> VideoPluginLogin(
                        db = db,
                        platform = VideoPlatform.XHS,
                        pluginId = PLUGIN_XIAOHONGSHU,
                        label = "小红书账号",
                        onFinish = onFinish
                    )
                }
            }
        }
    }
}

/**
 * 夸克插件登录：原版 [QuarkLoginScreen] + 双写。
 *
 * 双写读取 [QuarkAccountRepository.getAccount]（内部走 `QuarkAccountDao.getAccount()`，
 * 主账号优先、否则最近更新的一条），取它落库后的 `cookie`。
 */
@Composable
private fun QuarkPluginLogin(db: AppDatabase, onFinish: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val repository = remember { QuarkAccountRepository(db.quarkAccountDao(), QuarkApi()) }
    val accountViewModel: QuarkAccountViewModel = viewModel(
        factory = QuarkAccountViewModel.Factory(repository)
    )
    // 自动检测与手动「保存」只应写一次插件账号
    var synced by remember { mutableStateOf(false) }

    QuarkLoginScreen(
        viewModel = accountViewModel,
        onBack = onFinish,
        onSaved = {
            if (!synced) {
                synced = true
                scope.launch {
                    val cookie = repository.getAccount()?.cookie.orEmpty()
                    if (cookie.isNotBlank()) {
                        syncPluginAccount(
                            context = context,
                            pluginId = PluginLoginHostActivity.PLUGIN_QUARK,
                            label = "夸克账号",
                            cookie = cookie
                        )
                    }
                    onFinish()
                }
            }
        }
    )
}

/**
 * 迅雷插件登录：原版 [XunleiLoginScreen] + 双写。
 *
 * 原版登录页里「应用内验证」和「网页登录」是两个独立页面（原版由 MainScreen 做全屏覆盖切换），
 * 这里用同一套组合在本 Activity 内切换即可，界面仍然是原版那三屏。
 *
 * 双写读取 [XunleiAccountRepository.getAccount]（内部走 `XunleiAccountDao.getAccount()`），
 * 取 `accessToken` 与 `deviceId` 一起塞进插件账号的 `extra`（迅雷接口需要设备指纹）。
 */
@Composable
private fun XunleiPluginLogin(db: AppDatabase, onFinish: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val repository = remember { XunleiAccountRepository(db.xunleiAccountDao(), XunleiApi()) }
    val accountViewModel: XunleiAccountViewModel = viewModel(
        factory = XunleiAccountViewModel.Factory(repository)
    )
    var synced by remember { mutableStateOf(false) }

    // 子页状态：登录 / 应用内验证 / 网页登录（与原版账号页的切换方式一致）
    var showVerify by remember { mutableStateOf(false) }
    var verifyUrl by remember { mutableStateOf("") }
    var verifyDeviceId by remember { mutableStateOf("") }
    var showWebLogin by remember { mutableStateOf(false) }

    /** 登录成功（密码 / 短信 / 网页任一方式）：先同步到插件账号，再关页 */
    val onSaved: () -> Unit = {
        if (!synced) {
            synced = true
            scope.launch {
                val account = repository.getAccount()
                if (account != null && account.accessToken.isNotBlank()) {
                    // extra 字段与原版备份导入（AuthBackupManager.importYunxAccountsToPlugins）
                    // 写进插件账号的格式保持一致：token + 设备指纹 + captcha
                    val extra = JSONObject()
                        .put("token", account.accessToken)
                        .put("deviceId", account.deviceId)
                        .put("captchaToken", account.captchaToken)
                        .toString()
                    syncPluginAccount(
                        context = context,
                        pluginId = PluginLoginHostActivity.PLUGIN_XUNLEI,
                        label = "迅雷账号",
                        cookie = "",
                        extra = extra
                    )
                }
                onFinish()
            }
        }
    }

    when {
        showWebLogin -> XunleiWebLoginScreen(
            viewModel = accountViewModel,
            onBack = { showWebLogin = false },
            onSaved = onSaved
        )

        showVerify -> XunleiVerifyWebViewScreen(
            verifyUrl = verifyUrl,
            deviceId = verifyDeviceId,
            onResult = { success, _ ->
                showVerify = false
                if (success) {
                    // 设备已验证受信任：自动重试密码登录（与原版账号页同样的后续动作）
                    SnackbarController.show(AppStrings.get(R.string.vm_main_verify_done_logging_in))
                    accountViewModel.retryLoginAfterVerify()
                } else {
                    SnackbarController.show(AppStrings.get(R.string.vm_main_verify_incomplete))
                }
            },
            onBack = { showVerify = false }
        )

        else -> XunleiLoginScreen(
            viewModel = accountViewModel,
            onBack = onFinish,
            onSaved = onSaved,
            onVerify = { url, deviceId ->
                verifyUrl = url
                verifyDeviceId = deviceId
                showVerify = true
            },
            onWebLogin = { showWebLogin = true }
        )
    }
}

/**
 * B站 / 小红书插件登录：原版 [VideoLoginScreen] + 双写。
 *
 * 双写读取 [VideoAccountRepository.activeCookie]（内部走 `VideoAccountDao.getActive(platform.name)`），
 * 平台用 [VideoPlatform] 本身标识，插件 id 与平台名的对应关系单独传（`bilibili` / `xiaohongshu`）。
 *
 * ★ 读出来之后还要经 [pluginCookieFor] 补一次「登录页主机上的整域 Cookie」：原版落库那份是按
 *   **裸域**（`https://xiaohongshu.com`）读的，会漏掉 `www.` 上的 host-only Cookie（见该函数注释）。
 *
 * `newAccount = false`：插件登录就是「登录 / 重新登录」，覆盖该平台当前账号那一行，
 * 与账号页日常重登一致（插件侧的多账号由 [PluginAccounts] 自己维护）。
 */
@Composable
private fun VideoPluginLogin(
    db: AppDatabase,
    platform: VideoPlatform,
    pluginId: String,
    label: String,
    onFinish: () -> Unit
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    // 与原版账号页一致：视频账号 ViewModel 由 context 自建仓库
    val accountViewModel: VideoAccountViewModel = viewModel(
        factory = VideoAccountViewModel.Factory(context)
    )
    val repository = remember { VideoAccountRepository(db.videoAccountDao()) }
    var synced by remember { mutableStateOf(false) }

    VideoLoginScreen(
        platform = platform,
        viewModel = accountViewModel,
        newAccount = false,
        onBack = onFinish,
        onSaved = {
            if (!synced) {
                synced = true
                scope.launch {
                    val cookie = pluginCookieFor(platform, repository.activeCookie(platform))
                    if (cookie.isNotBlank()) {
                        syncPluginAccount(
                            context = context,
                            pluginId = pluginId,
                            label = label,
                            cookie = cookie
                        )
                    }
                    onFinish()
                }
            }
        }
    )
}

/**
 * 把原版登录结果双写一份到插件账号表（[PluginAccounts]）。
 *
 * @param cookie 网盘 / 视频平台用整域 Cookie
 * @param extra  迅雷这类没有 Cookie、只认 token 的平台放这里（`{"token":...,"deviceId":...}`）
 *
 * ★ 写完立刻设为**生效账号**：`upsert` 只在列表为空时才自动设 active，
 *   否则用户重新登录后插件仍会拿上一份（可能已过期）的 Cookie 发请求。
 */
private fun syncPluginAccount(
    context: Context,
    pluginId: String,
    label: String,
    cookie: String,
    extra: String = ""
) {
    val id = PluginAccounts.upsert(
        context,
        pluginId,
        PluginAccounts.Account(
            id = UUID.randomUUID().toString(),
            label = label,
            cookie = cookie,
            extra = extra
        )
    )
    PluginAccounts.setActive(context, pluginId, id)
}

/**
 * 插件账号要用的 Cookie = 原版落库的那份 + **按登录页主机再读一次的整域 Cookie**。
 *
 * ★ 为什么必须补读（2026-12 探针实测，见 `PluginRuntime.session()` 与插件 `sessionCookie` 的联动）：
 *   原版登录页存进 `video_account` 的 Cookie 是 `CookieManager.getCookie("https://<cookieDomain>")`
 *   —— 传的是**裸域**（小红书 `https://xiaohongshu.com`）。Android 的 CookieManager 按 URL 做域匹配，
 *   落在登录页主机 `www.xiaohongshu.com` 上的 **host-only（响应里没有 Domain 属性）Cookie 用裸域读不到**。
 *   实测小红书在 `www.xiaohongshu.com` 上下发的 `acw_tc` 就是 host-only（只有 `abRequestId` 带
 *   `Domain=.xiaohongshu.com`）。这类风控字段丢了，插件就带着「看着有 web_session、其实残缺」的
 *   Cookie 去要笔记页，只会拿到登录墙 —— 用户看到的就是「登录明明成功了，解析还说需要登录」，
 *   也就是他说的「假登录」。
 *
 * ★ 只做**加法**：以落库那份为准（与原版账号页完全一致），再补上主机上独有的字段，同名一律不覆盖。
 *   一个字段都不删，所以对 B站 等同样复用本 Activity 的平台不会改变任何现有行为。
 *
 * @param saved 原版账号表里的 Cookie（[VideoAccountRepository.activeCookie]）
 */
private fun pluginCookieFor(platform: VideoPlatform, saved: String): String {
    val hosts = LinkedHashSet<String>()
    // ① 登录真正发生的那个主机（小红书 = www.xiaohongshu.com；B站 = passport.bilibili.com）
    runCatching { java.net.URI(platform.loginUrl).host }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
        ?.let { hosts.add(it) }
    // ② 平台声明的 Cookie 域（含 www. 变体）
    val domain = platform.cookieDomain
        .removePrefix("https://")
        .removePrefix("http://")
        .trimEnd('/')
    if (domain.isNotBlank()) {
        hosts.add(domain)
        if (!domain.startsWith("www.")) hosts.add("www.$domain")
    }

    val merged = LinkedHashMap<String, String>()
    fun absorb(raw: String?) {
        raw.orEmpty().split(';').forEach { part ->
            val pair = part.trim()
            val sep = pair.indexOf('=')
            if (sep <= 0) return@forEach
            val name = pair.substring(0, sep).trim()
            val value = pair.substring(sep + 1).trim()
            if (name.isEmpty() || value.isEmpty()) return@forEach
            if (!merged.containsKey(name)) merged[name] = value
        }
    }
    absorb(saved)
    val cookies = CookieManager.getInstance()
    hosts.forEach { host -> absorb(runCatching { cookies.getCookie("https://$host") }.getOrNull()) }
    return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
}
