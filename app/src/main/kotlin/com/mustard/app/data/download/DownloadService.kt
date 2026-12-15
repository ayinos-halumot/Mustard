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

package com.mustard.app.data.download

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.mustard.app.MainActivity
import com.mustard.app.R
import com.mustard.app.data.notify.LiveUpdateNotifier
import com.mustard.app.util.AppStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * 下载前台服务：下载进行中保持前台运行。
 * 前台服务让系统将应用视为「前台」，避免 Doze/后台省电限速、防止进程被杀，
 * 从而保证切后台后下载速度不受影响。
 * 生命周期由 DownloadManager 驱动：任务开始 → start()，全部结束 → stop()。
 *
 * ★ 同一时间只有**一条**前台通知，但保活的来源不止 DownloadManager 一家
 * （内核包下载 `KernelProvisioner` 也借它，见 Agent.md §3.34）。所以服务的起停必须走
 * [acquire]/[release] 这对**引用计数**接口：谁先来谁拉起，最后一个走的才关掉。
 * 直接调 [start]/[stop] 会出现「内核下完把用户正在跑的下载的保活一起关掉」这种事。
 */
class DownloadService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            else -> {
                val title = intent?.getStringExtra(EXTRA_TITLE)
                    ?: AppStrings.get(R.string.ed_notif_downloading_default)
                val progress = intent?.getIntExtra(EXTRA_PROGRESS, -1) ?: -1
                val downloaded = intent?.getLongExtra(EXTRA_DOWNLOADED, -1L) ?: -1L
                val total = intent?.getLongExtra(EXTRA_TOTAL, -1L) ?: -1L
                val speed = intent?.getStringExtra(EXTRA_SPEED) ?: ""
                val showSpeed = intent?.getBooleanExtra(EXTRA_SHOW_SPEED, true) ?: true
                val detailOverride = intent?.getStringExtra(EXTRA_DETAIL)
                val shortTextOverride = intent?.getStringExtra(EXTRA_SHORT_TEXT)
                startAsForeground(
                    title, progress, downloaded, total, speed, showSpeed,
                    detailOverride, shortTextOverride
                )
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        super.onDestroy()
    }

    private fun startAsForeground(
        title: String,
        progress: Int,
        downloaded: Long,
        total: Long,
        speed: String,
        showSpeed: Boolean,
        detailOverride: String? = null,
        shortTextOverride: String? = null
    ) {
        val notification = buildDownloadNotification(
            this, title, progress, downloaded, total, speed, showSpeed, detailOverride
        )
        val shortText = shortTextOverride?.takeIf { it.isNotBlank() }
            ?: if (progress in 0..100) "$progress%"
            else AppStrings.get(R.string.ed_notif_status_downloading)
        val promoted = showSpeed && LiveUpdateNotifier.requestPromotion(this, notification, shortText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        LiveUpdateNotifier.logNotification(
            "download",
            "ongoing",
            promotedRequested = promoted,
            posted = true,
            detail = "id=$NOTIFICATION_ID"
        )
    }

    companion object {
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP = "com.mustard.app.action.STOP_DOWNLOAD"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_PROGRESS = "progress"
        private const val EXTRA_DOWNLOADED = "downloaded"
        private const val EXTRA_TOTAL = "total"
        private const val EXTRA_SPEED = "speed"
        private const val EXTRA_SHOW_SPEED = "show_speed"
        private const val EXTRA_DETAIL = "detail"
        private const val EXTRA_SHORT_TEXT = "short_text"

        /** 进度条总刻度（千分比）：段长不用文件字节数，避免大文件字节数超出 Int 上限而溢出 */
        private const val PROGRESS_SCALE = 1000

        /**
         * 合并阶段速度栏占位文案：DownloadManager 合并分片时把它当作 speed 传进来，
         * 通知正文因此显示「正在合并分片」，而不是「下载速度 合并中」。
         */
        const val MERGE_TEXT = "合并中"

        /**
         * 抽音轨阶段速度栏占位文案：DownloadManager 把视频下完、用 AudioExtractor 抽音轨时把它
         * 当作 speed 传进来，通知正文因此显示「正在提取音频」，而不是「下载速度 提取中」。
         */
        const val AUDIO_TEXT = "提取中"

        /** 下载结果（完成/失败）通知 ID 基数：每个任务一条，避免并发任务互相覆盖 */
        private const val RESULT_ID_BASE = 2000

        /**
         * 批次通知 ID：由 batchId 的哈希稳定派生，进程重启后同一批次仍落在同一 ID。
         * 与 1001（前台）、2000+taskId（单文件结果）、3001/3002（解析）保持在不同的号段。
         */
        private const val BATCH_ONGOING_ID_BASE = 100_000
        private const val BATCH_RESULT_ID_BASE = 1_000_000_000
        private const val BATCH_ID_MASK = 0x1fffffff

        /** 结果胶囊停留时长（毫秒）：让流体云有终态曝光，随后转为可划掉的普通通知 */
        private const val RESULT_LINGER_MS = 3000L

        /** 结果胶囊兜底自动取消时长（毫秒）：进程若在停留期内被杀，也不会留下无法划掉的 ongoing 通知 */
        private const val RESULT_LINGER_TIMEOUT_MS = 10_000L

        /** 结果通知派发用作用域：与服务生命周期无关（服务在任务结束时已停止） */
        private val resultScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        fun batchOngoingNotificationId(batchId: String): Int =
            BATCH_ONGOING_ID_BASE + ("ongoing:$batchId".hashCode() and BATCH_ID_MASK)

        fun batchResultNotificationId(batchId: String): Int =
            BATCH_RESULT_ID_BASE + ("result:$batchId".hashCode() and BATCH_ID_MASK)

        /** 当前是否仍有前台服务保活（供批次通知决定用 1001 还是独立通知 ID） */
        fun isKeepAliveActive(): Boolean = keepAliveUsers.get() > 0

        /** 点通知直接打开「下载」Tab 的 PendingIntent（单文件结果与批次通知共用） */
        private fun openDownloadTabIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_DOWNLOAD)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            return PendingIntent.getActivity(
                context,
                0,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        /** 构建下载中的通知：单文件与批次聚合共用同一套样式、进度条与实时活动协议。 */
        private fun buildDownloadNotification(
            context: Context,
            title: String,
            progress: Int,
            downloaded: Long,
            total: Long,
            speed: String,
            showSpeed: Boolean,
            detailOverride: String? = null
        ): Notification {
            val contentIntent = openDownloadTabIntent(context)
            val hasSpeed = showSpeed && speed.isNotBlank()
            val detailText = if (showSpeed && !detailOverride.isNullOrBlank()) {
                detailOverride
            } else {
                when {
                    speed == MERGE_TEXT -> AppStrings.get(R.string.ed_notif_merging)
                    speed == AUDIO_TEXT -> AppStrings.get(R.string.ed_notif_extracting)
                    showSpeed -> buildDownloadDetail(progress, downloaded, total, if (hasSpeed) speed else "")
                    else -> AppStrings.get(R.string.ed_notif_background)
                }
            }
            val builder = LiveUpdateNotifier.baseBuilder(context)
                .setContentTitle(title)
                // 完整通知显示百分比、已下载/总量、速度；合并/抽音轨阶段单独提示；简化模式仅提示后台下载
                .setContentText(detailText)
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
            // 仅「完整通知」模式显示进度条；简化模式隐藏进度条
            if (showSpeed && progress in 0..100) {
                builder.setProgress(100, progress, false)
            }
            // Android 16 实时更新（Live Updates）：OPPO ColorOS 16 流体云采用该规范，
            // 应用无需接入 OPPO 私有 SDK，按此实现即可在状态栏胶囊 / 卡片 / 锁屏 / 息屏展示下载进度。
            if (showSpeed && Build.VERSION.SDK_INT >= 36) {
                // ① 样式必须为 ProgressStyle / BigTextStyle 等标准样式之一（ProgressStyle 可呈现进度条）
                val style = Notification.ProgressStyle().setStyledByProgress(true)
                if (progress in 0..100) {
                    // 单段进度条：段长用千分比（1000）而非文件字节数，避免大文件字节数超出 Int 上限
                    style.setProgressSegments(listOf(Notification.ProgressStyle.Segment(PROGRESS_SCALE)))
                    style.setProgress((progress * PROGRESS_SCALE / 100).coerceIn(0, PROGRESS_SCALE))
                } else {
                    // 总大小未知（流式 / HLS 下载）：不确定态进度条
                    style.setProgressIndeterminate(true)
                }
                builder.setStyle(style)
            }
            return builder.build()
        }

        /** 下载中的正文：百分比 / 已下载 / 总量 / 速度；总量未知（流式）时只显示已下载量。 */
        private fun buildDownloadDetail(progress: Int, downloaded: Long, total: Long, speed: String): String {
            val parts = ArrayList<String>(2)
            if (downloaded >= 0L && total > 0L && progress in 0..100) {
                parts.add(
                    AppStrings.get(
                        R.string.ed_notif_progress_bytes,
                        progress,
                        formatBytes(downloaded),
                        formatBytes(total)
                    )
                )
            } else {
                if (progress in 0..100) parts.add("$progress%")
                if (downloaded >= 0L && total <= 0L) {
                    parts.add(AppStrings.get(R.string.ed_notif_downloaded, formatBytes(downloaded)))
                }
            }
            if (speed.isNotBlank()) parts.add(AppStrings.get(R.string.ed_notif_speed, speed))
            return parts.filter { it.isNotBlank() }.joinToString(" · ")
                .ifBlank { AppStrings.get(R.string.ed_notif_background) }
        }

        internal fun formatBytes(bytes: Long): String {
            if (bytes <= 0L) return "0 B"
            val units = arrayOf("B", "KB", "MB", "GB", "TB")
            var value = bytes.toDouble()
            var index = 0
            while (value >= 1024 && index < units.size - 1) {
                value /= 1024
                index++
            }
            return String.format("%.1f %s", value, units[index])
        }

        /**
         * 下载结束（完成/失败）：先在流体云保留一段终态胶囊，随后转为可划掉的普通通知。
         * 由 DownloadManager 在任务终态时调用；不依赖服务存活（此时服务可能已随最后一个任务停止）。
         *
         * @param promote 是否参与流体云（跟随「完整通知」模式，与下载中的提升保持一致）
         */
        fun notifyResult(
            context: Context,
            taskId: Long,
            fileName: String,
            success: Boolean,
            error: String = "",
            promote: Boolean = true
        ) {
            runCatching {
                val appContext = context.applicationContext
                val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                val id = (RESULT_ID_BASE + taskId).toInt()
                val phase = if (success) "result_success" else "result_failure"
                if (!promote || !LiveUpdateNotifier.canPromote(appContext)) {
                    // 简化通知模式或系统不支持实时更新：直接给可划掉的普通结果通知
                    nm.notify(id, buildResultNotification(appContext, fileName, success, error, linger = false))
                    LiveUpdateNotifier.logNotification(
                        "download", phase, promotedRequested = false, posted = true, detail = "id=$id"
                    )
                    return
                }
                // 终态胶囊：实时更新要求 ongoing，故停留期内保持 ongoing（另有超时兜底）
                val lingerNotification = buildResultNotification(appContext, fileName, success, error, linger = true)
                val shortText = AppStrings.get(
                    if (success) R.string.ed_notif_short_done else R.string.ed_notif_short_failed
                )
                val requested = LiveUpdateNotifier.requestPromotion(appContext, lingerNotification, shortText)
                nm.notify(id, lingerNotification)
                LiveUpdateNotifier.logNotification(
                    "download", phase, promotedRequested = requested, posted = true, detail = "id=$id"
                )
                resultScope.launch {
                    delay(RESULT_LINGER_MS)
                    // 转为普通通知：可划掉、点击打开应用；流体云胶囊随之收起
                    runCatching {
                        nm.notify(id, buildResultNotification(appContext, fileName, success, error, linger = false))
                    }
                }
            }
        }

        /** 构建下载结果通知：linger=true 为流体云终态胶囊（ongoing + 请求提升），false 为可划掉的普通通知 */
        private fun buildResultNotification(
            context: Context,
            fileName: String,
            success: Boolean,
            error: String,
            linger: Boolean
        ): Notification {
            val contentIntent = openDownloadTabIntent(context)
            val title = if (success) AppStrings.get(R.string.ed_notif_completed)
            else AppStrings.get(R.string.ed_notif_failed)
            val text = if (success) fileName
            else if (error.isBlank()) fileName
            else AppStrings.get(R.string.ed_notif_text_error, fileName, error)
            val builder = LiveUpdateNotifier.baseBuilder(context)
                .setContentTitle(title)
                .setContentText(text)
                // 实时更新必须是标准样式之一：结果通知用 BigTextStyle
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(contentIntent)
                .setOnlyAlertOnce(true)
            if (linger) {
                builder.setOngoing(true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    builder.setTimeoutAfter(RESULT_LINGER_TIMEOUT_MS)
                }
            } else {
                builder.setOngoing(false).setAutoCancel(true)
            }
            return builder.build()
        }

        /**
         * 更新前台服务通知（1001）为批次聚合内容。必须由已持有前台保活的任务触发；
         * 服务内部仍走 startForeground，保留 Android 前台服务约束。
         */
        fun updateBatchForeground(
            context: Context,
            title: String,
            progress: Int,
            downloaded: Long,
            total: Long,
            detailText: String,
            shortText: String,
            showSpeed: Boolean
        ) {
            start(context, title, progress, downloaded, total, "", showSpeed, detailText, shortText)
        }

        /**
         * 非首个批次的独立聚合通知（不使用 1001、不调用 startForeground）：同一渠道、图标与
         * promoted ongoing 请求方式，保证多批次并行时各自一条实时活动。
         */
        fun notifyBatchOngoing(
            context: Context,
            notificationId: Int,
            title: String,
            progress: Int,
            downloaded: Long,
            total: Long,
            detailText: String,
            shortText: String,
            showSpeed: Boolean
        ) {
            runCatching {
                val appContext = context.applicationContext
                val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                val notification = buildDownloadNotification(
                    appContext, title, progress, downloaded, total, "", showSpeed, detailText
                )
                val promoted = showSpeed && LiveUpdateNotifier.requestPromotion(appContext, notification, shortText)
                nm.notify(notificationId, notification)
                LiveUpdateNotifier.logNotification(
                    "download", "batch_ongoing", promotedRequested = promoted, posted = true,
                    detail = "id=$notificationId"
                )
            }
        }

        fun cancelBatchOngoing(context: Context, notificationId: Int) {
            runCatching {
                val appContext = context.applicationContext
                val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                nm.cancel(notificationId)
            }
        }

        /**
         * 批次全部到终态后唯一的一条汇总结果：promoted 3 秒胶囊后转普通通知，点击打开下载 Tab。
         * 失败时由 [title] 传入「N 成功 · M 失败」，胶囊短文案相应使用失败提示。
         */
        fun notifyBatchResult(
            context: Context,
            notificationId: Int,
            title: String,
            text: String,
            success: Boolean,
            promote: Boolean = true
        ) {
            runCatching {
                val appContext = context.applicationContext
                val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                val phase = if (success) "batch_result_success" else "batch_result_partial"
                if (!promote || !LiveUpdateNotifier.canPromote(appContext)) {
                    nm.notify(notificationId, buildBatchResultNotification(appContext, title, text, linger = false))
                    LiveUpdateNotifier.logNotification(
                        "download", phase, promotedRequested = false, posted = true,
                        detail = "id=$notificationId"
                    )
                    return
                }
                val lingerNotification = buildBatchResultNotification(appContext, title, text, linger = true)
                val shortText = AppStrings.get(
                    if (success) R.string.ed_notif_short_done else R.string.ed_notif_short_failed
                )
                val requested = LiveUpdateNotifier.requestPromotion(appContext, lingerNotification, shortText)
                nm.notify(notificationId, lingerNotification)
                LiveUpdateNotifier.logNotification(
                    "download", phase, promotedRequested = requested, posted = true,
                    detail = "id=$notificationId"
                )
                resultScope.launch {
                    delay(RESULT_LINGER_MS)
                    runCatching {
                        nm.notify(
                            notificationId,
                            buildBatchResultNotification(appContext, title, text, linger = false)
                        )
                    }
                }
            }
        }

        private fun buildBatchResultNotification(
            context: Context,
            title: String,
            text: String,
            linger: Boolean
        ): Notification {
            val builder = LiveUpdateNotifier.baseBuilder(context)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(openDownloadTabIntent(context))
                .setOnlyAlertOnce(true)
            if (linger) {
                builder.setOngoing(true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    builder.setTimeoutAfter(RESULT_LINGER_TIMEOUT_MS)
                }
            } else {
                builder.setOngoing(false).setAutoCancel(true)
            }
            return builder.build()
        }

        /** 下载任务开始时调用（服务不存在则创建前台服务） */
        fun start(context: Context, title: String, progress: Int = 0) {
            start(context, title, progress, -1L, -1L, "", true)
        }

        /** 更新/启动前台通知（标题/进度/已下载/总量/速度变化；调用方节流） */
        fun update(
            context: Context,
            title: String,
            progress: Int,
            speed: String,
            showSpeed: Boolean,
            downloaded: Long = -1L,
            total: Long = -1L
        ) {
            start(context, title, progress, downloaded, total, speed, showSpeed)
        }

        private fun start(
            context: Context,
            title: String,
            progress: Int,
            downloaded: Long,
            total: Long,
            speed: String,
            showSpeed: Boolean,
            detailText: String? = null,
            shortText: String? = null
        ) {
            val intent = Intent(context, DownloadService::class.java)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_PROGRESS, progress)
                .putExtra(EXTRA_DOWNLOADED, downloaded)
                .putExtra(EXTRA_TOTAL, total)
                .putExtra(EXTRA_SPEED, speed)
                .putExtra(EXTRA_SHOW_SPEED, showSpeed)
                .putExtra(EXTRA_DETAIL, detailText)
                .putExtra(EXTRA_SHORT_TEXT, shortText)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** 全部任务结束：停止前台服务（stopService 无后台启动限制，安全） */
        fun stop(context: Context) {
            context.stopService(Intent(context, DownloadService::class.java))
        }

        /** 引用计数（跨来源共享：内置下载器的任务 + 内核包下载） */
        private val keepAliveUsers = AtomicInteger(0)

        /**
         * 申请保活：**第一个**申请者才真正拉起前台服务（后续的只加计数，不动通知）。
         * 与 [release] 必须配对，调用方自己保证（DownloadManager 用它的任务计数配对，
         * KernelProvisioner 用自己的 try/finally 配对）。
         */
        fun acquire(context: Context, title: String, showSpeed: Boolean = true) {
            if (keepAliveUsers.incrementAndGet() == 1) {
                start(context, title, 0, -1L, -1L, "", showSpeed)
            }
        }

        /** 释放保活：最后一个走的才关掉服务，避免把别人的保活一起关掉 */
        fun release(context: Context) {
            if (keepAliveUsers.decrementAndGet() <= 0) {
                keepAliveUsers.set(0)
                stop(context)
            }
        }
    }
}
