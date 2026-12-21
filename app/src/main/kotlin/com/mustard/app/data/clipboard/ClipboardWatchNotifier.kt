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

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.StringRes
import com.mustard.app.MainActivity
import com.mustard.app.R
import com.mustard.app.data.notify.LiveUpdateNotifier
import com.mustard.app.util.AppStrings

/**
 * 剪贴板监听用到的两条通知：常驻的前台服务通知 + 「发现分享链接」提醒。
 *
 * 自己建渠道（不改 [LiveUpdateNotifier] 的 `yunx_download` 渠道）：
 *  - [CHANNEL_WATCH]：低重要性、不响不震，只作为前台服务的常驻低调通知；
 *  - [CHANNEL_LINKS]：高重要性，「发现分享链接」要能弹横幅 / 出现在实时活动里。
 *
 * 实时活动（Android 16+ 且系统允许，判断复用 [LiveUpdateNotifier.canPromote]）：
 * 提醒通知设成 ongoing 并附加提升请求与胶囊短文案，保持到用户点击；点击后 MainActivity
 * 消费掉 extra 时调 [cancelDiscovery] 撤掉。旧系统 / 不允许提升时退化成普通通知：
 * 可划掉、点击自动消失（autoCancel）。
 */
object ClipboardWatchNotifier {

    const val CHANNEL_WATCH = "clipboard_watch"
    const val CHANNEL_LINKS = "clipboard_links"

    /** 前台服务常驻通知 ID（避开下载 1001 / 2000+taskId、解析 3001 / 3002） */
    const val ID_WATCH = 4001

    /** 「发现分享链接」通知 ID 起点（同一时间只保留最新一条；每次派发用新 ID + 撤旧，避免 setOnlyAlertOnce 吞掉后续提醒） */
    const val ID_DISCOVERY = 4002

    /** 下一次「发现分享链接」的通知 ID（每次递增） */
    private val nextDiscoveryId = java.util.concurrent.atomic.AtomicInteger(ID_DISCOVERY + 1)

    /** 当前仍在通知栏里的上一条「发现分享链接」通知 ID */
    @Volatile
    private var activeDiscoveryId: Int = 0

    private const val REQUEST_OPEN_APP = 4001
    private const val REQUEST_DISCOVERY = 4002

    /** compileSdk 36 没有 setRequestPromotedOngoing（API 36.1 新增），与 LiveUpdateNotifier 同一套 extras 写法 */
    private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
    private const val EXTRA_SHORT_CRITICAL_TEXT = "android.shortCriticalText"

    private val channelLock = Any()

    /** 建渠道（已存在则不动，保留用户对重要性/声音的修改） */
    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        synchronized(channelLock) {
            if (nm.getNotificationChannel(CHANNEL_WATCH) == null) {
                val ch = NotificationChannel(
                    CHANNEL_WATCH,
                    s(context, R.string.clipboard_watch_channel_name, "剪贴板监听"),
                    NotificationManager.IMPORTANCE_LOW
                )
                ch.setShowBadge(false)
                ch.enableVibration(false)
                ch.setSound(null, null)
                nm.createNotificationChannel(ch)
            }
            if (nm.getNotificationChannel(CHANNEL_LINKS) == null) {
                val ch = NotificationChannel(
                    CHANNEL_LINKS,
                    s(context, R.string.clipboard_watch_links_channel_name, "发现分享链接"),
                    NotificationManager.IMPORTANCE_HIGH
                )
                nm.createNotificationChannel(ch)
            }
        }
    }

    /** 前台服务通知内容。点击回到 App（不指定 Tab，落在默认页）。 */
    fun buildOngoing(context: Context, restricted: Boolean): Notification {
        ensureChannels(context)
        val builder = baseBuilder(context, CHANNEL_WATCH)
            .setContentTitle(s(context, R.string.clipboard_watch_notif_title, "剪贴板监听中"))
            .setContentText(
                if (restricted) s(context, R.string.clipboard_watch_notif_text_restricted, "系统限制后台读取剪贴板，可能收不到提醒")
                else s(context, R.string.clipboard_watch_notif_text, "复制分享链接后会在这里提醒")
            )
            .setContentIntent(openAppIntent(context))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
        return builder.build()
    }

    /** 更新前台服务通知的正文（读剪贴板受限时换成提示文案） */
    fun updateOngoing(context: Context, restricted: Boolean) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.notify(ID_WATCH, buildOngoing(context, restricted)) }
    }

    /**
     * 发一条「发现分享链接」。返回是否成功交给 NotificationManager。
     * 点击 → MainActivity + [MainActivity.EXTRA_DIRECT_LINK]（原文）+ [MainActivity.EXTRA_OPEN_TAB]=resolve。
     */
    fun postDiscovery(context: Context, link: DetectedShareLink): Boolean {
        ensureChannels(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
        val title = s(context, R.string.clipboard_watch_found_title, "发现分享链接")
        val summary = ClipboardLinkDetector.summarize(link.text)
        val body = s(context, R.string.clipboard_watch_found_line, link.platform, summary)
        val builder = baseBuilder(context, CHANNEL_LINKS)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(discoveryIntent(context, link))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setOnlyAlertOnce(false)
            .setAutoCancel(true)
        // 每次都用新的通知 ID：同一个 ID + setOnlyAlertOnce(true) 时，系统只会在第一次提醒时响铃/弹横幅，
        // 后续更新全部静默 —— 这就是「第一次能弹、之后没反应」的原因。先撤掉上一条再发新 ID。
        runCatching { cancelActiveDiscovery(nm) }
        val promoted = runCatching { LiveUpdateNotifier.canPromote(context) }.getOrDefault(false)
        if (promoted) {
            // 实时活动：常驻胶囊，保持到用户点击（点击后 MainActivity 调 cancelDiscovery 撤掉）
            builder.setOngoing(true)
        }
        val notification = builder.build()
        if (promoted) {
            runCatching {
                notification.extras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                notification.extras.putCharSequence(
                    EXTRA_SHORT_CRITICAL_TEXT,
                    s(context, R.string.clipboard_watch_found_short, "分享链接")
                )
            }
        }
        val newId = nextDiscoveryId.getAndIncrement()
        // 极高频率下防止 ID 无限增长（回绕到 > ID_DISCOVERY 的范围）
        val id = if (newId <= ID_DISCOVERY || newId > 9000) nextDiscoveryId.updateAndGet { ID_DISCOVERY + 2 } else newId
        return runCatching { nm.notify(id, notification) }.also {
            if (it.isSuccess) activeDiscoveryId = id else activeDiscoveryId = 0
        }.isSuccess
    }

    fun cancelDiscovery(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        cancelActiveDiscovery(nm)
    }

    /** 撤掉当前活跃的发现通知（按记录的实际 ID） */
    private fun cancelActiveDiscovery(nm: NotificationManager) {
        val id = activeDiscoveryId
        if (id > 0) {
            runCatching { nm.cancel(id) }
            activeDiscoveryId = 0
        }
        runCatching { nm.cancel(ID_DISCOVERY) }
    }

    /** 关闭开关 / 服务销毁：撤掉常驻通知与未处理的提醒 */
    fun cancelAll(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.cancel(ID_WATCH) }
        cancelActiveDiscovery(nm)
    }

    private fun baseBuilder(context: Context, channelId: String): Notification.Builder {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        builder.setSmallIcon(R.drawable.icon)
        return builder
    }

    private fun openAppIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            context,
            REQUEST_OPEN_APP,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun discoveryIntent(context: Context, link: DetectedShareLink): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_DIRECT_LINK, link.text)
            .putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_RESOLVE)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            context,
            REQUEST_DISCOVERY,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    /**
     * 取本地化文案：AppStrings 未装配 / 取不到时退回 [Context.getString]。
     * 带 formatArgs 时按 [R.string.clipboard_watch_found_line] 的 `%1$s · %2$s` 格式化。
     */
    private fun s(context: Context, @StringRes res: Int, vararg args: Any): String {
        val value = runCatching { AppStrings.get(res, *args) }.getOrDefault("")
        if (value.isNotBlank()) return value
        return runCatching {
            if (args.isEmpty()) context.getString(res) else context.getString(res, *args)
        }.getOrDefault("")
    }
}
