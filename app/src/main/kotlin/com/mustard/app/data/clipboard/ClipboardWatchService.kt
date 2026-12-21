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

package com.mustard.app.data.clipboard

import android.app.AppOpsManager
import android.app.Service
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.mustard.app.data.prefs.SettingsRepository
import com.mustard.app.util.DiagnosticLog
import java.util.concurrent.ConcurrentHashMap

/**
 * 后台监听剪贴板（默认关闭，设置 → 通用 →「后台监听剪贴板」开启；开关存
 * [SettingsRepository.clipboardWatch]）。
 *
 * 生命周期：
 *  - 开启：设置页把开关写 true → [start]（`startForegroundService`）。
 *    进程冷启动 / Activity 重建时 [com.mustard.app.MainActivity.onCreate] 调 [ensureRunning] 恢复。
 *  - [onCreate]：开关关着直接 `stopSelf`；开着则先 `startForeground`（类型 specialUse，
 *    低重要性常驻通知「剪贴板监听中」）再登记 [ClipboardManager.OnPrimaryClipChangedListener]。
 *  - [onStartCommand]：返回 `START_STICKY`（进程被杀后由系统重建时走同一套 onCreate）；
 *    每次进来都复核开关，关掉就 [shutdown]。
 *  - 关闭：设置页把开关写 false → [stop]（`stopService` + 撤通知）；[onDestroy] 注销监听。
 *
 * 监听逻辑：每次剪贴板变化只读**纯文本**（item.text / htmlText；URI/Intent 等非文本忽略，
 * 标记 EXTRA_IS_SENSITIVE 的敏感内容忽略）。读失败（SecurityException / 返回 null）时静默降级，
 * 只记一行 [DiagnosticLog.event] 并更新常驻通知正文提示「系统限制」。本服务**从不写剪贴板**。
 *
 * 命中：交给 [ClipboardLinkDetector.detect] 识别分享链接 + 过滤插件开关 → 同一文本 30 秒内去重 →
 * [ClipboardWatchNotifier.postDiscovery] 发「发现分享链接」通知（Android 16+ 且可提升时请求
 * promoted ongoing 实时活动）。点击通知由 MainActivity 消费 [MainActivity.EXTRA_DIRECT_LINK]
 * 并自动解析。
 */
class ClipboardWatchService : Service() {

    private var clipboard: ClipboardManager? = null
    private var listening = false
    private var foregroundStarted = false
    private var restricted = false
    private var blockedLogged = false

    /** 去重表：命中文本 → 上次提醒的 elapsedRealtime；只保留 30 秒窗口内的条目 */
    private val recentHits = HashMap<String, Long>()

    private val listener = ClipboardManager.OnPrimaryClipChangedListener { onClipChanged() }

    override fun onCreate() {
        super.onCreate()
        if (!SettingsRepository(this).clipboardWatch) {
            stopSelf()
            return
        }
        restricted = !clipboardOpAllowed()
        foregroundStarted = runCatching {
            ClipboardWatchNotifier.ensureChannels(this)
            val notification = ClipboardWatchNotifier.buildOngoing(this, restricted)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    ClipboardWatchNotifier.ID_WATCH,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(ClipboardWatchNotifier.ID_WATCH, notification)
            }
            true
        }.onFailure {
            Log.w(TAG, "startForeground 失败：${it.message}")
            DiagnosticLog.event(
                DiagnosticLog.OPERATION,
                "clipboard_watch_start_foreground_failed",
                "detail=${it.javaClass.simpleName}(${it.message})"
            )
        }.getOrDefault(false)
        if (!foregroundStarted) {
            stopSelf()
            return
        }
        registerListener()
        DiagnosticLog.event(
            DiagnosticLog.OPERATION,
            "clipboard_watch_started",
            "detail=sdk=${Build.VERSION.SDK_INT} restricted=$restricted"
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!SettingsRepository(this).clipboardWatch) {
            shutdown()
            return START_NOT_STICKY
        }
        if (!foregroundStarted) {
            stopSelf()
            return START_NOT_STICKY
        }
        registerListener()
        return START_STICKY
    }

    override fun onDestroy() {
        unregisterListener()
        foregroundStarted = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------------------------------------------------------------- 监听

    private fun registerListener() {
        if (listening) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard = cm
        runCatching { cm.addPrimaryClipChangedListener(listener) }
            .onSuccess { listening = true }
            .onFailure { Log.w(TAG, "登记剪贴板监听失败：${it.message}") }
    }

    private fun unregisterListener() {
        if (!listening) return
        listening = false
        runCatching { clipboard?.removePrimaryClipChangedListener(listener) }
    }

    /** 剪贴板变化回调（登记在主线程，解析只是几次正则，开销可忽略） */
    private fun onClipChanged() {
        if (!foregroundStarted) return
        if (!SettingsRepository(this).clipboardWatch) {
            shutdown()
            return
        }
        DiagnosticLog.event(DiagnosticLog.OPERATION, "clipboard_watch_changed", "detail=callback")
        val text = readClipText()
        if (text == null) {
            DiagnosticLog.event(DiagnosticLog.OPERATION, "clipboard_watch_read_null", "detail=null_or_empty")
            return
        }
        if (isSelfCopied(text)) return
        val hit = runCatching { ClipboardLinkDetector.detect(this, text) }.getOrNull()
        if (hit == null) {
            DiagnosticLog.event(DiagnosticLog.OPERATION, "clipboard_watch_no_match", "detail=not_recognized_or_filtered len=${text.length}")
            return
        }
        val now = SystemClock.elapsedRealtime()
        val last = recentHits[hit.text]
        if (last != null && now - last < DEDUPE_WINDOW_MS) return
        recentHits[hit.text] = now
        if (recentHits.size > 32) recentHits.entries.removeAll { now - it.value >= DEDUPE_WINDOW_MS }
        val posted = ClipboardWatchNotifier.postDiscovery(this, hit)
        DiagnosticLog.event(
            DiagnosticLog.OPERATION,
            "clipboard_watch_hit",
            "detail=platform=${hit.platform} plugin=${hit.pluginId ?: "-"} posted=$posted"
        )
    }

    /**
     * 读剪贴板第一项的纯文本。任何失败（安全异常 / 无权限 / 空 / 非文本）都返回 null，
     * 调用方直接忽略本次变化，不崩溃。Android 10+ 若 appop 不是 allow，后台读会抛
     * SecurityException 或静默返回空，这里都按「本次读不到」处理。
     */
    private fun readClipText(): String? {
        val clip: ClipData = try {
            clipboard?.primaryClip ?: return null
        } catch (e: SecurityException) {
            onReadBlocked("SecurityException")
            return null
        } catch (t: Throwable) {
            onReadBlocked(t.javaClass.simpleName)
            return null
        }
        return try {
            if (clip.itemCount <= 0) return null
            if (clip.description?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true) return null
            val item = clip.getItemAt(0)
            val text = item.text?.toString() ?: item.htmlText?.toString()
            text?.trim()?.takeIf { it.isNotEmpty() }
        } catch (e: SecurityException) {
            onReadBlocked("SecurityException")
            null
        } catch (t: Throwable) {
            onReadBlocked(t.javaClass.simpleName)
            null
        }
    }

    /** 读取被拒：只记一行诊断 + 把常驻通知换成受限提示（同一进程只做一次） */
    private fun onReadBlocked(reason: String) {
        if (blockedLogged) return
        blockedLogged = true
        DiagnosticLog.event(
            DiagnosticLog.OPERATION,
            "clipboard_watch_read_failed",
            "detail=reason=$reason sdk=${Build.VERSION.SDK_INT}"
        )
        if (!restricted) {
            restricted = true
            ClipboardWatchNotifier.updateOngoing(this, true)
        }
    }

    /** 启动时用 AppOps 预判后台读剪贴板是否被系统放行（读不到时只影响提示文案，不影响服务运行） */
    private fun clipboardOpAllowed(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return true
        return runCatching {
            @Suppress("DEPRECATION")
            val mode = appOps.unsafeCheckOpNoThrow(OPSTR_READ_CLIPBOARD, Process.myUid(), packageName)
            mode == AppOpsManager.MODE_ALLOWED
        }.getOrDefault(true)
    }

    private fun shutdown() {
        unregisterListener()
        foregroundStarted = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        ClipboardWatchNotifier.cancelAll(this)
        stopSelf()
    }

    companion object {
        private const val TAG = "YunX-Clipboard"

        /** 同一链接 30 秒内不重复提醒 */
        private const val DEDUPE_WINDOW_MS = 30_000L

        /** App 自己复制的文本在这段时间内被剪贴板回调读到就跳过 */
        private const val SELF_COPY_TTL_MS = 10_000L

        /** 部分 ROM 的 AppOps 字符串常量；用字面量避免低版本 SDK 缺字段 */
        private const val OPSTR_READ_CLIPBOARD = "android:read_clipboard"

        /** 本 App 自己写入剪贴板的文本 → 写入时刻（elapsedRealtime） */
        private val selfCopies = ConcurrentHashMap<String, Long>()

        /** App 内复制文本（如设置页复制链接）时调用：后台监听读到同一文本会跳过，避免自己提醒自己 */
        fun markSelfCopy(text: String?) {
            val value = text?.trim().orEmpty()
            if (value.isEmpty()) return
            val now = SystemClock.elapsedRealtime()
            selfCopies[value] = now
            if (selfCopies.size > 16) selfCopies.entries.removeAll { now - it.value >= SELF_COPY_TTL_MS }
        }

        private fun isSelfCopied(text: String): Boolean {
            val at = selfCopies[text.trim()] ?: return false
            val fresh = SystemClock.elapsedRealtime() - at < SELF_COPY_TTL_MS
            if (!fresh) selfCopies.remove(text.trim())
            return fresh
        }

        /**
         * 按开关启动：开关关着什么都不做。只在 App 处于前台时调用（设置页开关 / MainActivity.onCreate），
         * 满足 Android 12+ 的后台启动前台服务限制；系统拒绝时只记日志，不影响调用方。
         */
        fun start(context: Context) {
            val app = context.applicationContext
            if (!SettingsRepository(app).clipboardWatch) return
            runCatching {
                ContextCompat.startForegroundService(app, Intent(app, ClipboardWatchService::class.java))
            }.onFailure {
                Log.w(TAG, "启动剪贴板监听服务失败：${it.message}")
                DiagnosticLog.event(
                    DiagnosticLog.OPERATION,
                    "clipboard_watch_start_failed",
                    "detail=${it.javaClass.simpleName}(${it.message})"
                )
            }
        }

        /** 停止服务并撤掉常驻通知与未处理的「发现分享链接」提醒 */
        fun stop(context: Context) {
            val app = context.applicationContext
            runCatching { app.stopService(Intent(app, ClipboardWatchService::class.java)) }
            ClipboardWatchNotifier.cancelAll(app)
        }

        /** 应用回到前台时调用：开关开着就确保服务已启动（已启动时重复 start 只是再走一次 onStartCommand） */
        fun ensureRunning(context: Context) {
            if (SettingsRepository(context.applicationContext).clipboardWatch) start(context)
        }
    }
}
