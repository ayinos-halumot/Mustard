/*
 * YunX (云析) - A network drive share-link parser and high-speed downloader for Android.
 * Copyright (C) 2026 CYQawa
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.mustard.app.ui.login

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Phone
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import coil3.compose.AsyncImage
import com.mustard.app.R
import com.mustard.app.plugin.PluginManifest
import com.mustard.app.ui.SnackbarController
import com.mustard.app.ui.components.YunXWavyLoading
import com.mustard.app.ui.rememberGlobalSnackbarHostState
import com.mustard.app.util.AppStrings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONTokener
import kotlin.coroutines.resume

/** 验证码重发冷却（秒）：只在「真的发出去了」之后开始计时，避免连点造成多条短信 */
private const val SMS_RESEND_COOLDOWN_SEC = 60

/** 网页登录自动检测的轮询间隔（毫秒）：与 `WebLoginAutoDetect` 同一口径 */
private const val WEB_AUTO_DETECT_POLL_MS = 2_000L

/** 表单里可切换的两种登录方式（网页登录与手动填 Cookie 已改成按钮 / 底部小字入口，不再是 tab） */
private enum class LoginTab { ACCOUNT, SMS, WEB }

/**
 * **插件通用登录页**：所有插件共用的默认登录页，仿 [XunleiLoginScreen] 的骨架，但不认识任何具体平台。
 *
 * 版式（全部由 `plugin.json` 的 `login` 配置驱动，见 [PluginManifest.LoginSpec]，与参考登录页对齐）：
 * - 顶部标题：配置的 `login.title`，留空则「插件名 + 登录」；平台名只出现在这里
 * - 分段控件：账号密码 / 短信登录两段，**按配置显隐**
 *   （账号段需 `login.api`、短信段需 `login.sms.api`；两段都不存在时整条隐藏）
 * - 表单：标题 + 灰色说明 + 输入框 + 整宽按钮，副标题 / 按钮 / 错误提示里**不出现任何平台名**
 * - 分隔线下面：整宽 outlined「网页登录」按钮（进入应用内 WebView，保留「保存」与自动检测）
 * - 底部小字入口：「手动填 Cookie」（弹对话框，所有平台最后的兜底）；
 *   只有插件声明了 `login.helpUrl` 才多一个「前往设置」
 * - 横屏 / 平板：表单居中限宽 480dp，不拉成超宽表单
 *
 * 沿用迅雷页的实现方式：短信倒计时、密码显示切换、错误统一走全局 Snackbar、
 * 验证码（这里按配置是图形验证码字段 + 刷新）失败不清空已填内容。
 *
 * 所有网络与落库都在 [com.mustard.app.plugin.PluginGenericLogin] 里，本页面只负责交互与展示：
 * 各 `onXxx` 回调返回 `null` 表示成功，返回字符串表示要展示给用户的错误文案。
 *
 * @param pluginName 插件名（只用于拼顶部标题，不进入任何副标题/按钮/错误文案）
 * @param userAgent  网页登录 WebView 用的 UA（取插件清单的 `ua`，空则用系统默认）
 * @param spec       插件清单的 `login` 配置
 * @param onPasswordLogin 账号密码登录（带验证码时一并提交）
 * @param onSmsSend  发送短信验证码
 * @param onSmsLogin 短信验证码登录（提交到账号接口）
 * @param onSaveCookie 落库「手动填」的 Cookie
 * @param onWebProbe  抓当前网页登录态的 Cookie（宿主实现，主线程调用）
 * @param onWebSave   落库网页登录的凭证：Cookie + 页面 JS 取到的额外令牌
 * @param onCaptchaRefresh 取一张图形验证码（返回图片地址 / data URI / 文本验证码）
 * @param webEntryAllowed 网页登录地址的主机是否在插件的 `request:` 白名单里；false 时不显示「网页登录」按钮
 *   （防止插件把 `login.web.url` 指向任意站点、再用 `web.extract` 把页面内容当凭证取走）
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GenericLoginScreen(
    pluginName: String,
    userAgent: String,
    spec: PluginManifest.LoginSpec,
    webEntryAllowed: Boolean = true,
    onBack: () -> Unit,
    onSaved: () -> Unit,
    onPasswordLogin: suspend (account: String, password: String, captcha: String) -> String?,
    onSmsSend: suspend (account: String) -> String?,
    onSmsLogin: suspend (account: String, code: String) -> String?,
    onSaveCookie: suspend (cookie: String) -> String?,
    onWebProbe: () -> String,
    onWebSave: suspend (cookie: String, extra: Map<String, String>) -> String?,
    onCaptchaRefresh: (suspend () -> String?)? = null
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val snackbarHostState = rememberGlobalSnackbarHostState()

    // 分段控件里出现的段（顺序固定：账号密码 → 短信登录）：能力不存在就不出现，两段都没有时整条隐藏
    val modes = remember(spec) {
        buildList {
            if (spec.supportsAccount) add(LoginTab.ACCOUNT)
            if (spec.supportsSms) add(LoginTab.SMS)
        }
    }
    // 网页登录入口还要通过域名白名单：地址不是插件自己声明的域时，整块不出现这个入口
    val webAvailable = spec.supportsWeb && webEntryAllowed

    var mode by rememberSaveable { mutableStateOf(modes.firstOrNull() ?: LoginTab.ACCOUNT) }
    // 网页登录是页面内的另一屏（整块 WebView）：点按钮进去，返回键 / 左上角箭头回到表单
    var webMode by rememberSaveable { mutableStateOf(false) }
    // ★ 从 saved state 恢复出来的 mode 可能已不在 modes 里（例如插件更新后短信能力被移除）：
    //   按第一个可用段渲染，不要渲染一段插件根本没声明能力的表单。
    val activeTab = when {
        webMode && webAvailable -> LoginTab.WEB
        mode in modes -> mode
        else -> modes.firstOrNull() ?: LoginTab.ACCOUNT
    }
    LaunchedEffect(activeTab, modes) {
        if (activeTab != LoginTab.WEB && mode != activeTab) mode = activeTab
    }

    var account by rememberSaveable { mutableStateOf("") }
    // ★ 密码**不**进 saved instance state：rememberSaveable 会把明文写进 Activity 的 Bundle
    //   （onSaveInstanceState → 系统进程回收后还能恢复，也可能随错误报告带出去）。账号名不敏感，保留 saveable。
    var password by remember { mutableStateOf("") }
    var passwordVisible by rememberSaveable { mutableStateOf(false) }
    var captchaCode by rememberSaveable { mutableStateOf("") }
    var captchaImage by remember { mutableStateOf<String?>(null) }
    var captchaLoading by remember { mutableStateOf(false) }

    var phone by rememberSaveable { mutableStateOf("") }
    var smsCode by rememberSaveable { mutableStateOf("") }
    var smsSent by rememberSaveable { mutableStateOf(false) }
    var smsSending by remember { mutableStateOf(false) }
    var cooldownUntil by remember { mutableLongStateOf(0L) }
    var cooldown by remember { mutableIntStateOf(0) }

    // 同上：Cookie 明文同样不进 Bundle，只用内存态
    var cookieInput by remember { mutableStateOf("") }
    // 「手动填 Cookie」对话框（原来是顶部 tab，现在由底部小字入口打开）
    var cookieDialog by rememberSaveable { mutableStateOf(false) }
    // 登录/保存统一在途标记：在途时禁用所有提交按钮，避免重复发请求、重复写库
    var busy by remember { mutableStateOf(false) }
    var webSaving by remember { mutableStateOf(false) }

    // 网页登录页的 WebView（由 WebLoginContent 创建后交回来，供「保存」与自动检测取页面凭证）
    var webView by remember { mutableStateOf<WebView?>(null) }
    var webReady by remember { mutableStateOf(false) }
    var webAutoSaved by remember { mutableStateOf(false) }
    var webLastTried by remember { mutableStateOf("") }
    // 登录页首次加载完成时的快照：没有配置判定条件时，用它判断「Cookie 真的新增了、且页面已经离开登录页」
    var webInitialCookie by remember { mutableStateOf("") }
    var webInitialUrl by remember { mutableStateOf("") }
    // 网页登录的自动检测常开：配了判定条件（web.successUrl / web.requiredCookies）就按配置判，
    // 没配则退回「离开登录页 + Cookie 有变化」的保守启发式（见 webLoginLooksDone）

    // 倒计时：ViewModel 口径改成了本地「冷却截止时刻」，这里只负责每秒刷新显示
    LaunchedEffect(cooldownUntil) {
        while (true) {
            val left = ((cooldownUntil - System.currentTimeMillis()) / 1000).toInt()
            cooldown = left.coerceAtLeast(0)
            if (left <= 0) break
            delay(1_000)
        }
    }

    /** 统一的「跑一次登录动作」：错误走全局 Snackbar（与迅雷页一致），成功则关页 */
    fun submit(onSuccess: (() -> Unit)? = null, action: suspend () -> String?) {
        if (busy) return
        busy = true
        scope.launch {
            // ★ 约定是「null = 成功、非空 = 错误文案」，所以异常**不能**折成 null：
            //   落库/网络抛异常时会被当成登录成功，弹「登录成功」并关页。统一折成网络错误文案。
            val message = runCatching { action() }
                .fold(onSuccess = { it }, onFailure = { AppStrings.get(R.string.lg_generic_network_error) })
            busy = false
            if (message == null) {
                SnackbarController.show(AppStrings.get(R.string.lg_login_success))
                onSaved()
                onSuccess?.invoke()
            } else if (message.isNotBlank()) {
                SnackbarController.show(message)
            }
        }
    }

    /** 刷新图形验证码（进页面自动取一张） */
    fun refreshCaptcha() {
        val fetcher = onCaptchaRefresh ?: return
        if (captchaLoading) return
        captchaLoading = true
        scope.launch {
            captchaImage = runCatching { fetcher() }.getOrNull()
            captchaLoading = false
        }
    }

    LaunchedEffect(spec) {
        if (spec.supportsCaptcha) refreshCaptcha()
    }

    /** 取网页里 `login.web.extract` 声明的额外凭证（表达式在页面上下文里求值） */
    suspend fun extractWebExtras(): Map<String, String> {
        val view = webView ?: return emptyMap()
        if (spec.webExtract.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        spec.webExtract.forEach { (name, expression) ->
            if (name.isBlank() || expression.isBlank()) return@forEach
            val value = evalJs(view, expression)
            if (value.isNotBlank()) out[name] = value
        }
        return out
    }

    /** 抓一次网页登录态并落库：Cookie + 页面令牌一起交出去；两者都空说明还没登录 */
    suspend fun captureWeb(): String? {
        val cookie = runCatching { onWebProbe() }.getOrDefault("").trim()
        val extra = extractWebExtras()
        if (cookie.isEmpty() && extra.isEmpty()) return AppStrings.get(R.string.lg_no_login_state_web)
        return onWebSave(cookie, extra)
    }

    /**
     * 网页登录自动检测（原专用登录页的能力，现在由通用页承担）：
     * 页面加载完成后轮询 Cookie，配置的判定条件（`web.successUrl` / `web.requiredCookies`）全部满足
     * 就把 Cookie + 页面令牌落库并关页；没满足或落库失败**不关页面**，用户可继续操作或点右上角「保存」重试。
     */
    LaunchedEffect(activeTab, webReady) {
        if (activeTab != LoginTab.WEB || !webReady) return@LaunchedEffect
        while (!webAutoSaved) {
            delay(WEB_AUTO_DETECT_POLL_MS)
            if (webSaving) continue
            val cookie = runCatching { onWebProbe() }.getOrDefault("")
            if (cookie.isBlank()) continue
            // 当前页面地址：WebView 可能已经被销毁，读不到就当空串（只影响 successUrl 判定，不影响 Cookie 判定）
            val currentUrl = runCatching { webView?.url }.getOrNull().orEmpty()
            if (!webLoginLooksDone(spec, cookie, currentUrl, webInitialCookie, webInitialUrl)) continue
            // 同一份凭证刚试过就不重复落库（登录中间态会多次写入）
            if (cookie == webLastTried) continue
            webLastTried = cookie
            // 异常按「失败」处理（null 专指成功，见 submit 同名注释）
            val message = runCatching { captureWeb() }
                .fold(onSuccess = { it }, onFailure = { AppStrings.get(R.string.lg_generic_network_error) })
            if (message == null) {
                webAutoSaved = true
                SnackbarController.show(AppStrings.get(R.string.lg_login_success))
                onSaved()
            }
        }
    }

    /**
     * 离开网页登录返回表单就把自动检测的基准清掉：
     * 回到表单时 WebView 会被销毁，再进去是新页面，旧的「登录前快照」已经失效。
     */
    LaunchedEffect(activeTab) {
        if (activeTab != LoginTab.WEB) {
            webReady = false
            webInitialCookie = ""
            webInitialUrl = ""
            webLastTried = ""
        }
    }

    // 网页登录屏里的返回先回表单（原来靠切 tab 回去）；表单里的返回语义不变，直接关页
    BackHandler { if (webMode && webAvailable) webMode = false else onBack() }

    val title = spec.title.ifBlank { stringResource(R.string.lg_generic_title, pluginName) }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(title, style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    // 网页登录屏里左上角箭头回表单（原来靠切 tab 回去），表单里仍是关页
                    IconButton(onClick = { if (webMode && webAvailable) webMode = false else onBack() }) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.lg_back)
                        )
                    }
                },
                actions = {
                    if (activeTab == LoginTab.WEB) {
                        TextButton(
                            enabled = !webSaving,
                            onClick = {
                                if (webSaving) return@TextButton
                                webSaving = true
                                scope.launch {
                                    // 异常按「失败」处理（null 专指成功，见 submit 同名注释）
                                    val message = runCatching { captureWeb() }
                                        .fold(
                                            onSuccess = { it },
                                            onFailure = { AppStrings.get(R.string.lg_generic_network_error) }
                                        )
                                    webSaving = false
                                    if (message == null) {
                                        webAutoSaved = true
                                        SnackbarController.show(AppStrings.get(R.string.lg_login_success))
                                        onSaved()
                                    } else if (message.isNotBlank()) {
                                        SnackbarController.show(message)
                                    }
                                }
                            }
                        ) {
                            if (webSaving) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp
                                )
                            } else {
                                Text(stringResource(R.string.lg_save))
                            }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
            )
        }
    ) { innerPadding ->
        Column(Modifier.fillMaxSize().padding(innerPadding)) {
            if (activeTab == LoginTab.WEB) {
                // 网页登录：整块给 WebView（页面按设备宽度铺开，不吃表单的限宽）
                Box(Modifier.weight(1f)) {
                    WebLoginContent(
                        url = spec.webEntry,
                        userAgent = userAgent,
                        onReady = { webView = it },
                        onPageFinished = { loadedUrl ->
                            if (!webReady) {
                                // 第一张页面加载完就记下「登录前」的 Cookie 与地址，作为后续新增判定的基准
                                webInitialCookie = runCatching { onWebProbe() }.getOrDefault("")
                                webInitialUrl = loadedUrl.orEmpty()
                                webReady = true
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            } else {
                // 表单区：横屏 / 平板（如 1920×1080）居中限宽 480dp，竖屏自然铺满
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    contentAlignment = Alignment.TopCenter
                ) {
                    Column(
                        modifier = Modifier
                            .widthIn(max = 480.dp)
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        // 分段控件：账号密码 / 短信登录（参考图的两段式）；两段都没有时整条隐藏
                        if (modes.isNotEmpty()) {
                            LoginModeSelector(
                                modes = modes,
                                selected = activeTab,
                                onSelect = { mode = it }
                            )

                            if (activeTab == LoginTab.SMS) {
                                SectionHeader(
                                    title = stringResource(R.string.lg_generic_sms_title),
                                    subtitle = if (smsSent) {
                                        stringResource(R.string.lg_generic_sms_sent_to, phone)
                                    } else {
                                        stringResource(R.string.lg_generic_sms_hint)
                                    }
                                )
                                OutlinedTextField(
                                    value = phone,
                                    onValueChange = { phone = it },
                                    modifier = Modifier.fillMaxWidth(),
                                    label = { Text(stringResource(R.string.lg_phone)) },
                                    leadingIcon = { Icon(Icons.Outlined.Phone, contentDescription = null) },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                                    singleLine = true,
                                    shape = MaterialTheme.shapes.large
                                )
                                // 发送按钮紧跟手机号（参考图顺序）：未输入手机号时禁用
                                SmsSendButton(
                                    sent = smsSent,
                                    sending = smsSending,
                                    cooldown = cooldown,
                                    enabled = phone.isNotBlank(),
                                    onSend = {
                                        if (!smsSending) {
                                            smsSending = true
                                            scope.launch {
                                                // 异常按「失败」处理（null 专指成功，见 submit 同名注释）
                                                val message = runCatching { onSmsSend(phone.trim()) }
                                                    .fold(
                                                        onSuccess = { it },
                                                        onFailure = {
                                                            AppStrings.get(R.string.lg_generic_network_error)
                                                        }
                                                    )
                                                smsSending = false
                                                if (message == null) {
                                                    smsSent = true
                                                    cooldownUntil = System.currentTimeMillis() +
                                                        SMS_RESEND_COOLDOWN_SEC * 1000L
                                                    SnackbarController.show(
                                                        AppStrings.get(R.string.lg_generic_sms_sent_to, phone)
                                                    )
                                                } else if (message.isNotBlank()) {
                                                    SnackbarController.show(message)
                                                }
                                            }
                                        }
                                    }
                                )
                                Text(
                                    text = stringResource(R.string.lg_generic_sms_note),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.align(Alignment.CenterHorizontally)
                                )
                                // 验证码框只在发送成功后出现：没发短信就填不了，少一个「点了没反应」的困惑
                                if (smsSent) {
                                    OutlinedTextField(
                                        value = smsCode,
                                        onValueChange = { smsCode = it },
                                        modifier = Modifier.fillMaxWidth(),
                                        label = { Text(stringResource(R.string.lg_sms_code)) },
                                        leadingIcon = {
                                            Icon(Icons.Outlined.Shield, contentDescription = null)
                                        },
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        singleLine = true,
                                        shape = MaterialTheme.shapes.large
                                    )
                                    Button(
                                        onClick = { submit { onSmsLogin(phone.trim(), smsCode.trim()) } },
                                        modifier = Modifier.fillMaxWidth().height(48.dp),
                                        enabled = !busy && smsCode.isNotBlank()
                                    ) {
                                        if (busy) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(18.dp),
                                                strokeWidth = 2.dp
                                            )
                                        } else {
                                            Text(stringResource(R.string.lg_verify_and_login))
                                        }
                                    }
                                }
                            } else {
                                SectionHeader(
                                    title = stringResource(R.string.lg_generic_account_title),
                                    subtitle = stringResource(R.string.lg_generic_account_hint)
                                )
                                OutlinedTextField(
                                    value = account,
                                    onValueChange = { account = it },
                                    modifier = Modifier.fillMaxWidth(),
                                    label = {
                                        Text(
                                            spec.accountLabel.ifBlank {
                                                stringResource(R.string.lg_phone_or_email)
                                            }
                                        )
                                    },
                                    leadingIcon = { Icon(Icons.Outlined.Phone, contentDescription = null) },
                                    singleLine = true,
                                    shape = MaterialTheme.shapes.large
                                )
                                OutlinedTextField(
                                    value = password,
                                    onValueChange = { password = it },
                                    modifier = Modifier.fillMaxWidth(),
                                    label = { Text(stringResource(R.string.lg_password)) },
                                    leadingIcon = { Icon(Icons.Outlined.Lock, contentDescription = null) },
                                    trailingIcon = {
                                        IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                            Icon(
                                                imageVector = if (passwordVisible) Icons.Outlined.VisibilityOff
                                                else Icons.Outlined.Visibility,
                                                contentDescription = if (passwordVisible) {
                                                    stringResource(R.string.lg_hide_password)
                                                } else {
                                                    stringResource(R.string.lg_show_password)
                                                }
                                            )
                                        }
                                    },
                                    visualTransformation = if (passwordVisible) VisualTransformation.None
                                    else PasswordVisualTransformation(),
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = if (passwordVisible) KeyboardType.Text
                                        else KeyboardType.Password
                                    ),
                                    singleLine = true,
                                    shape = MaterialTheme.shapes.large
                                )
                                if (spec.supportsCaptcha) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        OutlinedTextField(
                                            value = captchaCode,
                                            onValueChange = { captchaCode = it },
                                            modifier = Modifier.weight(1f),
                                            label = { Text(stringResource(R.string.lg_generic_captcha)) },
                                            leadingIcon = {
                                                Icon(Icons.Outlined.Shield, contentDescription = null)
                                            },
                                            singleLine = true,
                                            shape = MaterialTheme.shapes.large
                                        )
                                        CaptchaPreview(value = captchaImage, loading = captchaLoading) {
                                            refreshCaptcha()
                                        }
                                    }
                                }
                                Button(
                                    onClick = {
                                        submit {
                                            onPasswordLogin(account.trim(), password, captchaCode.trim())
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth().height(48.dp),
                                    enabled = !busy && account.isNotBlank() && password.isNotBlank()
                                ) {
                                    if (busy) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(18.dp),
                                            strokeWidth = 2.dp
                                        )
                                    } else {
                                        Text(stringResource(R.string.lg_login))
                                    }
                                }
                            }
                        }

                        // 分隔线下面：整宽 outlined「网页登录」按钮（参考图位置），点了进入应用内 WebView
                        if (webAvailable) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            OutlinedButton(
                                onClick = { webMode = true },
                                modifier = Modifier.fillMaxWidth().height(48.dp)
                            ) {
                                Icon(
                                    Icons.Outlined.Language,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.lg_generic_web_entry))
                            }
                            Text(
                                text = stringResource(R.string.lg_generic_web_note),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.align(Alignment.CenterHorizontally)
                            )
                        }

                        // 底部小字入口：手动填 Cookie 恒定显示（所有平台最后的兜底）；
                        // 「前往设置」只有插件声明了 helpUrl 才出现，避免点了没反应的空入口
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(onClick = { cookieDialog = true }) {
                                Text(
                                    text = stringResource(R.string.lg_generic_tab_cookie),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (spec.helpUrl.isNotBlank()) {
                                TextButton(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Intent.ACTION_VIEW, Uri.parse(spec.helpUrl))
                                            )
                                        }
                                    }
                                ) {
                                    Text(
                                        text = stringResource(R.string.lg_generic_help),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // 手动填 Cookie：底部小字入口打开的对话框（原来是顶部 tab，表单内容一致）
    if (cookieDialog) {
        AlertDialog(
            onDismissRequest = { if (!busy) cookieDialog = false },
            title = { Text(stringResource(R.string.lg_generic_cookie_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = stringResource(R.string.lg_generic_cookie_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = cookieInput,
                        onValueChange = { cookieInput = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text(stringResource(R.string.lg_paste_cookie_hint)) },
                        leadingIcon = { Icon(Icons.Outlined.ContentPaste, contentDescription = null) },
                        minLines = 4,
                        maxLines = 8,
                        shape = MaterialTheme.shapes.large
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        // 落库成功才关框；失败留在框里可以直接改 Cookie 重试
                        submit(onSuccess = { cookieDialog = false }) {
                            onSaveCookie(cookieInput.trim())
                        }
                    },
                    enabled = !busy && cookieInput.isNotBlank()
                ) {
                    if (busy) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Text(stringResource(R.string.lg_save))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { cookieDialog = false }, enabled = !busy) {
                    Text(stringResource(R.string.lg_cancel))
                }
            }
        )
    }
}

// ======================= 子组件 =======================

/**
 * 分段控件的段文案（账号密码 / 短信登录）。
 * 只有插件声明的能力才出现对应段，两段都不存在时整条不画（调用方判断）。
 */
@Composable
private fun segmentLabel(tab: LoginTab): String = stringResource(
    when (tab) {
        LoginTab.ACCOUNT -> R.string.lg_generic_seg_account
        LoginTab.SMS -> R.string.lg_generic_seg_sms
        LoginTab.WEB -> R.string.lg_generic_tab_web
    }
)

/**
 * 两段式分段控件（参考登录页的「账号密码 | ✓ 短信登录」形态）：
 * 选中段由 SegmentedButton 自带勾；传几段就画几段，只有一段时就是整宽圆角按钮。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LoginModeSelector(
    modes: List<LoginTab>,
    selected: LoginTab,
    onSelect: (LoginTab) -> Unit
) {
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        modes.forEachIndexed { index, item ->
            SegmentedButton(
                shape = SegmentedButtonDefaults.itemShape(index = index, count = modes.size),
                onClick = { onSelect(item) },
                selected = item == selected
            ) { Text(segmentLabel(item)) }
        }
    }
}

/** 表单标题 + 副标题（副标题里不出现平台名，平台名只在顶部标题） */
@Composable
private fun SectionHeader(title: String, subtitle: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.SemiBold
    )
    Text(
        text = subtitle,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

/**
 * 发送 / 重新发送验证码按钮（沿用迅雷页的形态）：
 * 冷却期内显示剩余秒数并禁用；首次发送是主色按钮，已发送后降级为文字按钮。
 * 必须是 ColumnScope 的扩展——内部要用 `Modifier.align` 居中。
 */
@Composable
private fun ColumnScope.SmsSendButton(
    sent: Boolean,
    sending: Boolean,
    cooldown: Int,
    enabled: Boolean,
    onSend: () -> Unit
) {
    val label = when {
        cooldown > 0 -> stringResource(R.string.lg_resend_in_seconds, cooldown)
        sent -> stringResource(R.string.lg_resend_code)
        else -> stringResource(R.string.lg_send_code)
    }
    val canClick = enabled && !sending && cooldown == 0
    if (!sent) {
        FilledTonalButton(
            onClick = onSend,
            modifier = Modifier.fillMaxWidth().height(48.dp),
            enabled = canClick
        ) {
            if (sending) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            } else {
                Text(label)
            }
        }
    } else {
        TextButton(
            onClick = onSend,
            modifier = Modifier.align(Alignment.CenterHorizontally),
            enabled = canClick
        ) { Text(label) }
    }
}

/**
 * 图形验证码预览：`http(s)` 地址走 Coil 加载，`data:image/...` 本地解码，
 * 其它内容（有的平台直接返回文本验证码）按文字显示。
 */
@Composable
private fun CaptchaPreview(value: String?, loading: Boolean, onRefresh: () -> Unit) {
    val modifier = Modifier
        .width(104.dp)
        .height(56.dp)
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        when {
            loading -> CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            value.isNullOrBlank() -> Text(
                text = "…",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            value.startsWith("http", ignoreCase = true) -> AsyncImage(
                model = value,
                contentDescription = stringResource(R.string.lg_generic_captcha),
                modifier = modifier
            )

            value.startsWith("data:image", ignoreCase = true) -> {
                val bitmap = remember(value) { decodeDataUri(value) }
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = stringResource(R.string.lg_generic_captcha),
                        modifier = modifier
                    )
                } else {
                    Text(text = "…", style = MaterialTheme.typography.labelMedium)
                }
            }

            else -> Text(text = value, style = MaterialTheme.typography.labelMedium)
        }
        // 整块可点：换一张（加载中也允许点，内部会忽略重复请求）
        IconButton(onClick = onRefresh, modifier = Modifier.align(Alignment.BottomEnd)) {
            Icon(
                Icons.Outlined.Refresh,
                contentDescription = stringResource(R.string.lg_generic_captcha_refresh),
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.primary
            )
        }
    }
}

/** `data:image/png;base64,...` → Bitmap（解码失败返回 null，界面退回文字显示） */
private fun decodeDataUri(value: String) = runCatching {
    val payload = value.substringAfter(',', "")
    if (payload.isBlank()) return@runCatching null
    val bytes = Base64.decode(payload, Base64.DEFAULT)
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
}.getOrNull()

/**
 * 网页登录：应用内 WebView 打开配置里的地址（`login.web.url`，留空回落到老的 `login.url`）。
 *
 * 登录过程（扫码 / 短信 / 人机校验）全部由官网页面自己完成，本应用只负责：
 * - 保留登录态（Cookie / localStorage / database 都开启；扫码登录常用 window.open/alert，所以必须有 WebChromeClient）
 * - 页面加载完成后回调 [onPageFinished]，交给调用方的自动检测去判定「是否登录完成」
 * - 右上角「保存」时抓一次 Cookie + 页面令牌落库（由调用方的 `onWebSave` 完成）
 *
 * @param onReady 创建好 WebView 后交回调用方（「保存」与自动检测要用它取页面里的令牌）
 */
@Composable
private fun WebLoginContent(
    url: String,
    userAgent: String,
    onReady: (WebView) -> Unit,
    onPageFinished: (String?) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var loading by remember(url) { mutableStateOf(true) }
    val webView = remember(url, userAgent) {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true   // 登录态常放在 localStorage，必须开启
            settings.databaseEnabled = true
            settings.setSupportZoom(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            if (userAgent.isNotBlank()) {
                settings.userAgentString = userAgent
                // ★ 光改 UA 不够：客户端提示（Sec-CH-UA 系）必须与 UA 同步，否则服务端仍按移动端判定，
                //   桌面版登录页会退化成「打开 App」落地页（与 VideoLoginScreen / 迅雷网页登录同一口径）
                settings.alignClientHintsWith(userAgent)
            }
            // 与项目其它登录 WebView 同一口径：不主动带 X-Requested-With，避免站点走 App 分支
            settings.suppressRequestedWithHeader()
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                    super.onPageFinished(view, loadedUrl)
                    loading = false
                    onPageFinished(loadedUrl)
                }
            }
            if (url.isNotBlank()) loadUrl(url)
        }
    }
    LaunchedEffect(webView) { onReady(webView) }
    DisposableEffect(webView) { onDispose { runCatching { webView.destroy() } } }

    Box(modifier) {
        AndroidView(factory = { webView }, modifier = Modifier.fillMaxSize())
        if (loading) YunXWavyLoading(modifier = Modifier.fillMaxWidth())
    }
}

/**
 * 网页登录是否「已经完成」。
 *
 * **配了判定条件就按配置判**（精确、推荐）：
 * - `web.requiredCookies`：这些 Cookie 名都要出现（登录后才会下发的会话字段）
 * - `web.successUrl`：当前页面地址命中该正则（登录成功后从登录页跳走）
 *
 * **没配判定条件时退回保守启发式**（「Cookie 出现即判定」的通用做法，与原专用页的自动检测同一思路）：
 * 页面已经离开登录页（host + path 变了）**且** Cookie 相比登录页刚打开时确实有变化。
 * 两个条件一起用，是为了挡掉「还停在登录页、只是被塞了统计 Cookie」这类中间态。
 *
 * @param initialCookie 登录页首次加载完成时的 Cookie 快照
 * @param initialUrl    登录页首次加载完成时的地址
 */
private fun webLoginLooksDone(
    spec: PluginManifest.LoginSpec,
    cookie: String,
    currentUrl: String,
    initialCookie: String,
    initialUrl: String
): Boolean {
    if (spec.webSuccessUrl.isNotBlank() || spec.webRequiredCookies.isNotEmpty()) {
        val cookieNames = cookie.split(';')
            .mapNotNull { pair -> pair.substringBefore('=').trim().takeIf { it.isNotEmpty() } }
            .toSet()
        val cookiesOk = spec.webRequiredCookies.isEmpty() ||
            spec.webRequiredCookies.all { required -> cookieNames.any { it == required } }
        val urlOk = spec.webSuccessUrl.isBlank() ||
            runCatching { Regex(spec.webSuccessUrl).containsMatchIn(currentUrl) }.getOrDefault(false)
        return cookiesOk && urlOk
    }

    if (cookie.isBlank() || initialUrl.isBlank() || currentUrl.isBlank()) return false
    if (samePage(initialUrl, currentUrl)) return false
    return cookie != initialCookie
}

/** 两个地址是否是「同一个页面」（只比 scheme + host + path，忽略 query / fragment） */
private fun samePage(a: String, b: String): Boolean {
    fun key(raw: String): String = runCatching {
        val uri = java.net.URI(raw)
        "${uri.scheme}://${uri.host}${uri.path.orEmpty()}".trimEnd('/')
    }.getOrDefault(raw.trimEnd('/'))
    return key(a) == key(b)
}

/**
 * 在网页里求值一条 JS 表达式并取回字符串（`login.web.extract` 用）。
 *
 * 表达式按「取值」语义使用（如 `localStorage.getItem('token')`），外面包了 try/catch，
 * 页面里没有该字段时返回空串而不是抛错。必须在主线程求值，[WebView.evaluateJavascript] 的回调也在主线程。
 */
private suspend fun evalJs(view: WebView, expression: String): String =
    withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine { continuation ->
            val script = "(function(){try{var v=(function(){return ($expression);})();" +
                "return v==null?'':String(v);}catch(e){return '';}})()"
            val submitted = runCatching {
                view.evaluateJavascript(script) { raw ->
                    if (continuation.isActive) {
                        val decoded = runCatching { JSONTokener(raw ?: "").nextValue() }.getOrNull()
                        continuation.resume(decoded?.toString().orEmpty().trim())
                    }
                }
            }.isSuccess
            // WebView 已销毁 / 求值失败：给个空串让调用方继续，别让协程永久挂起
            if (!submitted && continuation.isActive) continuation.resume("")
        }
    }
