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

package com.mustard.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import com.mustard.app.R
import com.mustard.app.data.download.DownloadCandidate
import com.mustard.app.data.download.DownloadManager
import com.mustard.app.data.download.DuplicateHit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 批量下载过闸后用户的选择 */
enum class DuplicateBatchChoice {
    /** 全部入队（含已下载过的） */
    ALL,

    /** 只入队未命中的那些 */
    SKIP_DUPLICATES,

    /** 整批取消，一个都不入队 */
    CANCEL
}

/**
 * 一次批量过闸的结果。
 *
 * @param hitIndexes 命中重复的项在传入列表里的下标（0 起）；设置关掉时为空集
 * @param choice 用户的选择（没有弹框时是 [DuplicateBatchChoice.ALL]）
 */
data class DuplicateBatchPlan(
    val hitIndexes: Set<Int>,
    val choice: DuplicateBatchChoice
) {
    /** 这一项要不要跳过（只有「跳过已下载」且命中时才跳过） */
    fun shouldSkip(index: Int): Boolean =
        choice == DuplicateBatchChoice.SKIP_DUPLICATES && index in hitIndexes
}

/**
 * 下载前的「重复文件」提醒：全应用唯一实现，弹框宿主挂在 [MainScreen] 上。
 *
 * 为什么做成全局宿主 + 挂起等待，而不是每个下载入口各自画一个弹框：
 * 下载入口有十几处（解析页单文件 / 批量、十个网盘页、下载页手动添加…），每处都写一遍弹框
 * 既容易漂移，也要求每屏都能弹窗（网盘文件操作弹窗、底部弹层之上等）。这里改成
 * **调用方挂起等一个答案**，宿主在根界面画一次，所以任意入口都能拿到同样的交互。
 *
 * ★ 三条安全边界：
 *   ① **没有宿主就不阻塞**：后台/插件发起的下载（主界面还没组合出来）直接按「继续」放行，
 *      绝不会把下载卡在一个永远弹不出来的框上；
 *   ② 宿主在等待期间被销毁（页面退出）按「取消」收尾，调用方的协程不会永远挂着；
 *   ③ 同一时刻只弹一个框，后来的排队（[gate]），避免批量与单文件同时弹两个。
 */
object DuplicateDownloadPrompt {

    /** 答案编码：取消 */
    internal const val ANSWER_CANCEL = 0

    /** 答案编码：仍要下载 / 全部下载 */
    internal const val ANSWER_PROCEED = 1

    /** 答案编码：跳过已下载（仅批量出现） */
    internal const val ANSWER_SKIP = 2

    /** 待展示的提醒内容（文案在 Composable 里按当前语言取，这里只带原始数值） */
    sealed interface Request {
        /** 单文件命中：[count] 已下载次数，[lastCreateTime] 最近一次时间（0 = 取不到） */
        data class Single(
            val count: Int,
            val lastCreateTime: Long,
            val fileName: String,
            val size: Long
        ) : Request

        /** 批量命中：[total] 整批数量，[duplicates] 其中已下载过的数量 */
        data class Batch(
            val total: Int,
            val duplicates: Int
        ) : Request
    }

    private data class Pending(val request: Request, val answer: CompletableDeferred<Int>)

    private val lock = Any()

    /** 串行闸门：同一时刻只弹一个确认框 */
    private val gate = Mutex()

    /** 当前在组合中的宿主数量（>0 才会有弹框） */
    private var hostCount = 0

    private var pending: Pending? = null

    private val _request = MutableStateFlow<Request?>(null)

    /** 待展示的请求；null = 没有弹框 */
    val request: StateFlow<Request?> = _request.asStateFlow()

    /** 是否有宿主在组合中（没有宿主时不弹框，也不阻塞调用方） */
    val hasHost: Boolean
        get() = synchronized(lock) { hostCount > 0 }

    internal fun registerHost() {
        synchronized(lock) { hostCount++ }
    }

    internal fun unregisterHost() {
        synchronized(lock) {
            hostCount = (hostCount - 1).coerceAtLeast(0)
            // 宿主被销毁（页面退出 / 进程收尾）：别让调用方永远等，按「取消」收尾
            val p = pending
            pending = null
            _request.value = null
            if (p != null && !p.answer.isCompleted) p.answer.complete(ANSWER_CANCEL)
        }
    }

    /** 用户点了某个按钮（只由 [DuplicateDownloadDialogHost] 调用） */
    internal fun answer(code: Int) {
        synchronized(lock) {
            val p = pending ?: return
            pending = null
            _request.value = null
            if (!p.answer.isCompleted) p.answer.complete(code)
        }
    }

    /** 弹一次「单文件已下载过」确认框，返回答案编码 */
    internal suspend fun askSingle(hit: DuplicateHit): Int =
        ask(Request.Single(hit.count, hit.lastCreateTime, hit.fileName, hit.totalSize))

    /** 弹一次「整批里有 M 个已下载过」确认框，返回答案编码 */
    internal suspend fun askBatch(total: Int, duplicates: Int): Int =
        ask(Request.Batch(total, duplicates))

    private suspend fun ask(request: Request): Int {
        if (!hasHost) return ANSWER_PROCEED
        gate.lock()
        try {
            // 排队期间宿主可能已经退出，进来后再确认一次
            if (!hasHost) return ANSWER_PROCEED
            val deferred = CompletableDeferred<Int>()
            synchronized(lock) { pending = Pending(request, deferred) }
            _request.value = request
            try {
                return deferred.await()
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 调用方协程被取消（页面 / ViewModel 退出）：撤掉框，避免留下一个没人回答的僵尸弹框
                synchronized(lock) {
                    if (pending?.answer === deferred) {
                        pending = null
                        _request.value = null
                    }
                }
                throw e
            }
        } finally {
            gate.unlock()
        }
    }
}

/**
 * 单文件下载前的重复提醒闸门。
 *
 * @return true = 继续入队；false = 用户取消
 *
 * 设置里关掉「下载前提醒重复文件」、或者当前没有界面宿主（后台/插件发起）时，直接返回 true。
 */
suspend fun confirmDuplicateDownload(
    manager: DownloadManager,
    url: String,
    fileName: String,
    size: Long
): Boolean {
    if (!manager.duplicateReminderEnabled()) return true
    if (!DuplicateDownloadPrompt.hasHost) return true
    val hit = manager.findDuplicate(url, fileName, size) ?: return true
    return DuplicateDownloadPrompt.askSingle(hit) != DuplicateDownloadPrompt.ANSWER_CANCEL
}

/**
 * 批量下载前的重复提醒闸门：先统计整批命中数，命中时弹**一次**框。
 *
 * @param items 整批待下载项（批量下载拿不到直链时，url 传空串，只用「文件名 + 大小」兜底判据）
 * @return 命中下标 + 用户选择；用户点「取消」时调用方直接返回、一个都不入队
 */
suspend fun planDuplicateBatch(
    manager: DownloadManager,
    items: List<DownloadCandidate>
): DuplicateBatchPlan {
    if (items.isEmpty()) return DuplicateBatchPlan(emptySet(), DuplicateBatchChoice.ALL)
    if (!manager.duplicateReminderEnabled() || !DuplicateDownloadPrompt.hasHost) {
        return DuplicateBatchPlan(emptySet(), DuplicateBatchChoice.ALL)
    }
    val hits = manager.findDuplicates(items)
    if (hits.isEmpty()) return DuplicateBatchPlan(emptySet(), DuplicateBatchChoice.ALL)
    return when (DuplicateDownloadPrompt.askBatch(items.size, hits.size)) {
        DuplicateDownloadPrompt.ANSWER_CANCEL ->
            DuplicateBatchPlan(hits, DuplicateBatchChoice.CANCEL)
        DuplicateDownloadPrompt.ANSWER_SKIP ->
            DuplicateBatchPlan(hits, DuplicateBatchChoice.SKIP_DUPLICATES)
        else -> DuplicateBatchPlan(hits, DuplicateBatchChoice.ALL)
    }
}

/**
 * 重复文件确认框的宿主（挂在 [MainScreen] 上，**必须无条件调用**）。
 *
 * 没有它时所有下载入口都会走「无宿主 ⇒ 继续入队」的分支，也就是完全静默地不提醒。
 */
@Composable
fun DuplicateDownloadDialogHost() {
    DisposableEffect(Unit) {
        DuplicateDownloadPrompt.registerHost()
        onDispose { DuplicateDownloadPrompt.unregisterHost() }
    }
    val request by DuplicateDownloadPrompt.request.collectAsState()
    when (val r = request) {
        null -> Unit

        is DuplicateDownloadPrompt.Request.Single -> {
            val sizeText = if (r.size > 0) formatByteSize(r.size)
            else stringResource(R.string.dl_dup_size_unknown)
            val lastTimeText = if (r.lastCreateTime > 0) formatMinute(r.lastCreateTime) else "-"
            AlertDialog(
                onDismissRequest = { DuplicateDownloadPrompt.answer(DuplicateDownloadPrompt.ANSWER_CANCEL) },
                title = { Text(stringResource(R.string.dl_dup_single_title, r.count)) },
                text = {
                    Column {
                        Text(
                            text = stringResource(R.string.dl_dup_last_time, lastTimeText),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = stringResource(R.string.dl_dup_file_line, r.fileName, sizeText),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            DuplicateDownloadPrompt.answer(DuplicateDownloadPrompt.ANSWER_PROCEED)
                        }
                    ) { Text(stringResource(R.string.dl_dup_still_download)) }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            DuplicateDownloadPrompt.answer(DuplicateDownloadPrompt.ANSWER_CANCEL)
                        }
                    ) { Text(stringResource(R.string.action_cancel)) }
                }
            )
        }

        is DuplicateDownloadPrompt.Request.Batch -> {
            AlertDialog(
                onDismissRequest = { DuplicateDownloadPrompt.answer(DuplicateDownloadPrompt.ANSWER_CANCEL) },
                title = { Text(stringResource(R.string.dl_dup_batch_title, r.total, r.duplicates)) },
                text = {
                    Column {
                        TextButton(
                            onClick = {
                                DuplicateDownloadPrompt.answer(DuplicateDownloadPrompt.ANSWER_SKIP)
                            }
                        ) { Text(stringResource(R.string.dl_dup_skip_duplicated)) }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            DuplicateDownloadPrompt.answer(DuplicateDownloadPrompt.ANSWER_PROCEED)
                        }
                    ) { Text(stringResource(R.string.dl_dup_download_all)) }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            DuplicateDownloadPrompt.answer(DuplicateDownloadPrompt.ANSWER_CANCEL)
                        }
                    ) { Text(stringResource(R.string.action_cancel)) }
                }
            )
        }
    }
}

/** 字节数转可读文本（弹框里只显示文件大小，不需要速度单位） */
private fun formatByteSize(bytes: Long): String {
    if (bytes <= 0) return "0B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var i = 0
    while (value >= 1024 && i < units.size - 1) {
        value /= 1024
        i++
    }
    return if (i == 0) "${bytes}B" else String.format("%.1f%s", value, units[i])
}

/** 时间戳 → 「yyyy-MM-dd HH:mm」（弹框里的「最近一次」） */
private fun formatMinute(timestamp: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(timestamp))
