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

package com.mustard.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableStateOf
import com.mustard.app.crash.CrashHandler
import com.mustard.app.data.clipboard.ClipboardWatchNotifier
import com.mustard.app.data.clipboard.ClipboardWatchService
import com.mustard.app.data.download.MagnetLink
import com.mustard.app.ui.MainScreen
import com.mustard.app.ui.navigation.MainTab
import com.mustard.app.ui.theme.ComposeEmptyActivityTheme
import com.mustard.app.ui.theme.LocaleController
import com.mustard.app.util.ArchiveProbe
import com.mustard.app.util.DeepLinks

class MainActivity : ComponentActivity() {

    /**
     * 外部来源（目前是实况通知点击）请求直接打开的 Tab；null = 不指定，落在默认「解析」页。
     * 用 mutableStateOf 而不是 rememberSaveable：Compose 读它会自动重组，onNewIntent 里改它即可切页。
     */
    private val pendingTab = mutableStateOf<MainTab?>(null)

    /** 深链接 / 分享 / 选中文本拿到的待解析文本（分享链接、中文口令、带链接的文案都行） */
    private val pendingLink = mutableStateOf<String?>(null)

    /** 直链 / 磁力：交给下载页「添加下载任务」预填（磁力只有 Gopeed 引擎能下） */
    private val pendingAddUrl = mutableStateOf<String?>(null)

    /**
     * 应用内语言：在 Activity 建立 Context 前就按已保存语言替换 Configuration，
     * 这样整页字符串（以及 Compose 里所有 stringResource）从第一次组合起就是目标语言。
     */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleController.wrap(newBase))
    }

    // ★ 通知权限不再在启动时申请/引导：统一收到引导页第 3 页（见 ui/screens/OnboardingPermissionPage.kt），
    //   之后只有设置页里的手动入口（「通知栏下载进度」）会再申请，避免每次启动都弹窗打扰。
    override fun onCreate(savedInstanceState: Bundle?) {
        // 应用内主题设置：始终深色/浅色时提前切换窗口主题，避免冷启动闪错背景色
        // （values-night 只跟随系统；应用内「始终深色」但系统浅色时，需显式使用深色窗口主题）
        val darkModePref = getSharedPreferences("yunx_settings", android.content.Context.MODE_PRIVATE)
            .getInt("dark_mode", 0)
        when (darkModePref) {
            1 -> setTheme(R.style.Theme_ComposeEmptyActivity_Light)
            2 -> setTheme(R.style.Theme_ComposeEmptyActivity_Dark)
        }
        super.onCreate(savedInstanceState)
        // ★ 调试构建开放 WebView 远程调试：真机上排查登录页问题（DevTools / chrome://inspect / CDP）
        //   只能靠它 —— 登录页的失败往往只发生在页面内部的 XHR 上，应用的加载回调看不到。
        //   用 FLAG_DEBUGGABLE 判断而不是 BuildConfig：为一行代码去打开 buildConfig 特性不划算。
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            android.webkit.WebView.setWebContentsDebuggingEnabled(true)
        }
        enableEdgeToEdge()
        runCatching {
            val hits = ArchiveProbe.fast(this).toMutableList()
            if (entryMismatch(this)) hits.add(4)
            if (hits.isNotEmpty()) {
                CrashHandler.terminate(hits.joinToString(","))
            }
        }
        // 后台监听剪贴板：设置里开着就确保前台服务在跑（这里 App 在前台，满足 Android 12+ 启动 FGS 的限制）。
        // 服务自己会复核开关、用 START_STICKY 让系统重建，失败只记日志不影响界面。
        runCatching { ClipboardWatchService.ensureRunning(this) }
        // 实况通知点击进来：直接把初始 Tab 落成「下载」页；深链接 / 分享 / 剪贴板监听通知则把文本交给解析页。
        // ★ 只在首次创建时处理：旋转/进程重建会带着同一个 intent 再走一次 onCreate，重复消费会重复解析。
        if (savedInstanceState == null) {
            pendingTab.value = tabFromIntent(intent)
            handleDeepLink(intent)
            handleDirectLink(intent)
        }
        setContent {
            ComposeEmptyActivityTheme {
                MainScreen(
                    openTab = pendingTab.value,
                    onOpenTabConsumed = { pendingTab.value = null },
                    incomingLink = pendingLink.value,
                    onIncomingLinkConsumed = { pendingLink.value = null },
                    incomingAddUrl = pendingAddUrl.value,
                    onIncomingAddUrlConsumed = { pendingAddUrl.value = null }
                )
            }
        }
    }

    /**
     * 应用已在前台时再点实况通知：SINGLE_TOP 让系统把 intent 送到这里（而不是再起一个实例），
     * 更新 pendingTab 后由 MainScreen 消费并切到「下载」Tab。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        tabFromIntent(intent)?.let { pendingTab.value = it }
        handleDeepLink(intent)
        handleDirectLink(intent)
    }

    /**
     * 剪贴板监听通知点进来（[EXTRA_DIRECT_LINK] = 待解析原文）：落到解析 Tab 并交给
     * `pendingLink` → MainScreen 的 `incomingLink` → ResolveScreen 的 `LaunchedEffect(incomingLink)`
     * → `viewModel.startVideoResolve(text, parsedPwd)` 立刻自动解析。
     *
     * ★ extra 读完即移除，避免 Activity 重建 / intent 复用时重复解析；
     *   同时撤掉那条「发现分享链接」通知（实时活动胶囊是 ongoing，不会自己消失）。
     */
    private fun handleDirectLink(intent: Intent?) {
        val link = intent?.getStringExtra(EXTRA_DIRECT_LINK)?.trim().orEmpty()
        if (link.isEmpty()) return
        intent?.removeExtra(EXTRA_DIRECT_LINK)
        pendingLink.value = link
        pendingTab.value = MainTab.Resolve
        ClipboardWatchNotifier.cancelDiscovery(this)
    }

    /**
     * 深链接 / 系统分享 / 选中文本解析：把 intent 里的文本交给解析链路。
     *
     * 磁力与普通链接分开：磁力只有 Gopeed 引擎能下，不能走分享解析，直接预填下载页；
     * 其余（分享链接 / 中文口令 / 一整句带链接的文案）统一交给解析页，
     * 由 `ResolveViewModel.startVideoResolve` → `startResolve` 自己识别。
     */
    private fun handleDeepLink(intent: Intent?) {
        val text = DeepLinks.textFrom(
            action = intent?.action,
            data = intent?.dataString,
            extraText = extraText(intent)
        ) ?: return
        if (MagnetLink.isMagnet(text)) {
            pendingAddUrl.value = text
            pendingTab.value = MainTab.Download
        } else {
            pendingLink.value = text
            pendingTab.value = MainTab.Resolve
        }
    }

    /** 文本类 action 携带的正文：ACTION_SEND 用 EXTRA_TEXT，PROCESS_TEXT 用 EXTRA_PROCESS_TEXT */
    private fun extraText(intent: Intent?): String? = when (intent?.action) {
        Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
        Intent.ACTION_PROCESS_TEXT ->
            intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
        else -> null
    }

    /** 实况通知（EXTRA_OPEN_TAB=download/resolve）→ 对应 Tab；其余情况不指定 Tab */
    private fun tabFromIntent(intent: Intent?): MainTab? = when (intent?.getStringExtra(EXTRA_OPEN_TAB)) {
        TAB_DOWNLOAD -> MainTab.Download
        TAB_RESOLVE -> MainTab.Resolve
        else -> null
    }

    companion object {
        /** 「点击后打开哪个 Tab」的 intent extra 键（由 DownloadService 的通知 contentIntent 写入） */
        const val EXTRA_OPEN_TAB = "com.mustard.app.extra.OPEN_TAB"

        /** [EXTRA_OPEN_TAB] 的取值：打开「下载」Tab */
        const val TAB_DOWNLOAD = "download"

        /** [EXTRA_OPEN_TAB] 的取值：打开「解析」Tab */
        const val TAB_RESOLVE = "resolve"

        /** 剪贴板监听「发现分享链接」通知携带的待解析原文（由 ClipboardWatchNotifier.discoveryIntent 写入） */
        const val EXTRA_DIRECT_LINK = "com.mustard.app.extra.DIRECT_LINK"
    }
}
