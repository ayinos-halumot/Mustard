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

package com.mustard.app.data.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import com.mustard.app.MainActivity
import com.mustard.app.R
import com.mustard.app.util.AppStrings
import com.mustard.app.util.DiagnosticLog
import com.mustard.app.util.PermissionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Android 16+ 实时活动（Live Updates / 流体云）共用的通知基础与解析通知。
 *
 * 下载进度/结果仍由 DownloadService 持有（1001 / 2000+taskId）；这里复用同一条
 * [CHANNEL_ID] 渠道 `yunx_download`、同一套圆形图标与 promoted ongoing 请求方式，
 * 只新增解析专用的通知 ID 与构建逻辑，不另建渠道或通知体系。
 */
object LiveUpdateNotifier {

    /** 与 DownloadService 共用：渠道是用户通知权限/类别控制的唯一入口，不新增专门设置项。 */
    private const val CHANNEL_ID = "yunx_download"

    /** 解析进行中（一次性、不确定进度）。避开下载 1001 与结果 2000+taskId。 */
    private const val PARSE_ONGOING_ID = 3001

    /** 解析终态结果。与下载结果通知相同：先短暂提升为流体云胶囊，再转为普通可划掉通知。 */
    private const val PARSE_RESULT_ID = 3002

    private const val PARSE_RESULT_LINGER_MS = 3000L
    private const val PARSE_RESULT_LINGER_TIMEOUT_MS = 10_000L
    private const val LARGE_ICON_DP = 64
    private const val DETAIL_MAX_CHARS = 180

    /** compileSdk 36 没有 setRequestPromotedOngoing（API 36.1 新增），按官方 Live Updates 文档用 extras。 */
    private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
    private const val EXTRA_SHORT_CRITICAL_TEXT = "android.shortCriticalText"

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val resultScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val parseLock = Any()
    private val lastLogStates = ConcurrentHashMap<String, String>()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cachedLargeIcon: Bitmap? = null

    private var parseGeneration = 0L
    private var parseResultJob: Job? = null

    /** 与 AppStrings/DiagnosticLog 相同，由 YunXApp.onCreate 装配；未装配时全部空操作。 */
    fun install(context: Context) {
        appContext = context.applicationContext
        cachedLargeIcon = null
    }

    /**
     * 当前系统/用户是否允许 promoted ongoing 通知（实时更新）。
     * API < 36 或通知总开关/运行时权限关闭、系统不支持 promoted 通知时返回 false。
     */
    fun canPromote(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 36) return false
        if (!runCatching { PermissionState.notificationsEnabled(context) }.getOrDefault(false)) return false
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
        return runCatching { nm.canPostPromotedNotifications() }.getOrDefault(false)
    }

    /** 解析开始：发不确定进度的实时活动「解析中」。 */
    fun startParse() {
        runCatching {
            val context = appContext ?: return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            synchronized(parseLock) {
                parseGeneration += 1
                parseResultJob?.cancel()
                parseResultJob = null
                runCatching { nm.cancel(PARSE_ONGOING_ID) }
                runCatching { nm.cancel(PARSE_RESULT_ID) }
                if (!canPromote(context)) {
                    logNotification("parse", "ongoing", promotedRequested = false, posted = false, detail = "reason=unsupported_or_disabled")
                    return@synchronized
                }
                val notification = buildParseOngoing(context)
                val shortText = AppStrings.get(R.string.parse_notif_parsing)
                val requested = requestPromotion(context, notification, shortText)
                nm.notify(PARSE_ONGOING_ID, notification)
                logNotification("parse", "ongoing", promotedRequested = requested, posted = true)
            }
        }
    }

    /** 解析终态：取消「解析中」，发成功/失败结果；先保留 3 秒终态胶囊，随后转为可划掉的普通通知。 */
    fun finishParse(success: Boolean, detail: String?) {
        runCatching {
            val context = appContext ?: return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val phase = if (success) "result_success" else "result_failure"
            synchronized(parseLock) {
                parseGeneration += 1
                val generation = parseGeneration
                parseResultJob?.cancel()
                parseResultJob = null
                runCatching { nm.cancel(PARSE_ONGOING_ID) }
                if (!canPromote(context)) {
                    runCatching { nm.cancel(PARSE_RESULT_ID) }
                    logNotification("parse", phase, promotedRequested = false, posted = false, detail = "reason=unsupported_or_disabled")
                    return@synchronized
                }
                val fallback = AppStrings.get(
                    if (success) R.string.parse_notif_completed_detail
                    else R.string.parse_notif_failed_detail
                )
                val text = sanitize(detail).ifBlank { fallback }
                val result = buildParseResult(context, success, text, linger = true)
                val shortText = AppStrings.get(
                    if (success) R.string.ed_notif_short_done else R.string.ed_notif_short_failed
                )
                val requested = requestPromotion(context, result, shortText)
                nm.notify(PARSE_RESULT_ID, result)
                logNotification("parse", phase, promotedRequested = requested, posted = true, detail = "success=$success")
                parseResultJob = resultScope.launch {
                    delay(PARSE_RESULT_LINGER_MS)
                    synchronized(parseLock) {
                        if (generation == parseGeneration) {
                            runCatching {
                                nm.notify(PARSE_RESULT_ID, buildParseResult(context, success, text, linger = false))
                            }
                        }
                    }
                }
            }
        }
    }

    /** 解析被取消/ViewModel 销毁：收起与解析相关的通知。 */
    fun cancelParse() {
        runCatching {
            val context = appContext ?: return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            synchronized(parseLock) {
                parseGeneration += 1
                parseResultJob?.cancel()
                parseResultJob = null
                runCatching { nm.cancel(PARSE_ONGOING_ID) }
                runCatching { nm.cancel(PARSE_RESULT_ID) }
            }
        }
    }

    /**
     * 复用现有下载渠道与图标，创建通知 Builder。
     * API 36+ 额外设置圆形应用大图标（与 DownloadService 原实现一致）。
     */
    internal fun baseBuilder(context: Context): Notification.Builder {
        ensureChannel(context)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        builder.setSmallIcon(R.drawable.icon)
        if (Build.VERSION.SDK_INT >= 36) {
            circularAppIcon(context)?.let { builder.setLargeIcon(it) }
        }
        return builder
    }

    internal fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        AppStrings.get(R.string.ed_notif_channel_name),
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }
    }

    /**
     * 仅当 API 36+ 且系统允许 promoted 通知时，给构建完成的通知附加提升请求与状态胶囊短文案。
     * 返回是否附加成功；失败或旧系统直接返回 false，由调用方按普通通知处理。
     */
    internal fun requestPromotion(context: Context, notification: Notification, shortText: CharSequence? = null): Boolean {
        if (!canPromote(context)) return false
        return runCatching {
            notification.extras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
            if (!shortText.isNullOrBlank()) {
                notification.extras.putCharSequence(EXTRA_SHORT_CRITICAL_TEXT, shortText)
            }
            true
        }.getOrDefault(false)
    }

    /** 诊断：每个「场景+阶段」只在状态变化时记一行，避免下载进度刷新刷爆日志。 */
    internal fun logNotification(
        area: String,
        phase: String,
        promotedRequested: Boolean,
        posted: Boolean,
        detail: String = ""
    ) {
        if (!DiagnosticLog.isEnabled()) return
        val key = "$area:$phase"
        val state = "promotedRequested=$promotedRequested,posted=$posted"
        if (lastLogStates.put(key, state) == state) return
        val suffix = if (detail.isBlank()) "" else " $detail"
        DiagnosticLog.event(
            DiagnosticLog.OPERATION,
            "live_update_${area}",
            "phase=$phase sdk=${Build.VERSION.SDK_INT} promotedRequested=$promotedRequested posted=$posted$suffix"
        )
    }

    private fun buildParseOngoing(context: Context): Notification {
        val builder = baseBuilder(context)
            .setContentTitle(AppStrings.get(R.string.parse_notif_parsing))
            .setContentText(AppStrings.get(R.string.parse_notif_parsing_detail))
            .setContentIntent(openResolveTabIntent(context))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
        if (Build.VERSION.SDK_INT >= 36) {
            builder.setStyle(Notification.ProgressStyle().setProgressIndeterminate(true))
        }
        return builder.build()
    }

    private fun buildParseResult(context: Context, success: Boolean, text: String, linger: Boolean): Notification {
        val title = AppStrings.get(
            if (success) R.string.parse_notif_completed else R.string.parse_notif_failed
        )
        val builder = baseBuilder(context)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(openResolveTabIntent(context))
            .setOnlyAlertOnce(true)
        if (linger) {
            builder.setOngoing(true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setTimeoutAfter(PARSE_RESULT_LINGER_TIMEOUT_MS)
            }
        } else {
            builder.setOngoing(false).setAutoCancel(true)
        }
        return builder.build()
    }

    private fun openResolveTabIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_RESOLVE)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            context,
            1,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun sanitize(value: String?): String =
        value.orEmpty().replace(WHITESPACE_REGEX, " ").trim().take(DETAIL_MAX_CHARS)

    private fun circularAppIcon(context: Context): Bitmap? {
        cachedLargeIcon?.let { return it }
        return runCatching {
            val opts = BitmapFactory.Options().apply { inScaled = false }
            val src = BitmapFactory.decodeResource(context.resources, R.drawable.icon, opts)
                ?: return@runCatching null
            val size = (LARGE_ICON_DP * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
            val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(output)
            val dst = RectF(0f, 0f, size.toFloat(), size.toFloat())
            canvas.drawOval(dst, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF000000.toInt() })
            val edge = minOf(src.width, src.height)
            val srcRect = Rect(
                (src.width - edge) / 2, (src.height - edge) / 2,
                (src.width + edge) / 2, (src.height + edge) / 2
            )
            canvas.drawBitmap(
                src, srcRect, dst,
                Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN) }
            )
            output.also { cachedLargeIcon = it }
        }.getOrNull()
    }
}
