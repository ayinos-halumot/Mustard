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

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** 顺序保存提示；只有最上层仍在组合中的宿主有权显示，显示完由该宿主出队（见 [consume]）。 */
internal class SnackbarEventQueue {
    internal data class Event(val seq: Long, val message: String)
    internal data class Snapshot(val events: List<Event> = emptyList(), val hosts: List<Any> = emptyList())
    private val lock = Any()
    private var sequence = 0L
    internal val state = MutableStateFlow(Snapshot())

    fun show(message: String) = synchronized(lock) {
        state.value = state.value.copy(events = state.value.events + Event(++sequence, message))
    }

    fun register(host: Any) = synchronized(lock) {
        state.value = state.value.copy(hosts = state.value.hosts.filterNot { it === host } + host)
    }

    fun unregister(host: Any) = synchronized(lock) {
        state.value = state.value.copy(hosts = state.value.hosts.filterNot { it === host })
    }

    /**
     * 出队。
     *
     * ★ 这里**不再**要求「自己仍是最上层宿主」：显示途中上层换人（弹窗 / 覆盖页退出）时，
     *   旧写法会让队首永远不被消费 —— 之后所有提示都排在它后面，等于整条通知链静默。
     *   只要队首还是自己刚显示的那一条就出队；同一条被两个宿主先后显示时，第二个的 take 是空操作。
     */
    fun consume(host: Any, sequence: Long) = synchronized(lock) {
        val current = state.value
        if (current.events.firstOrNull()?.seq == sequence) {
            state.value = current.copy(events = current.events.drop(1))
        }
    }

    fun eventsFor(host: Any) = state.map { snapshot ->
        snapshot.events.firstOrNull().takeIf { snapshot.hosts.lastOrNull() === host }
    }.distinctUntilChanged()
}

/** 全局入口保持不变；连续调用按顺序排队，弹窗和覆盖页接管提示宿主。 */
object SnackbarController {
    internal val queue = SnackbarEventQueue()
    /**
     * 弹一条提示。
     *
     * ★ **不按文本去重**：每条消息都是一个独立事件（自增 `seq`），同一句话连发两次就是两条提示。
     *   去重会让「同一链接连着解析两次」的第二次提示凭空消失，这正是要避免的行为。
     */
    fun show(message: String) { queue.show(message) }
}

@Composable
fun GlobalSnackbarHost(modifier: Modifier = Modifier) {
    val hostState = rememberGlobalSnackbarHostState()
    Box(modifier = modifier.fillMaxSize()) {
        TopSnackbarHost(hostState = hostState, modifier = Modifier.align(Alignment.TopCenter))
    }
}

/**
 * 顶部提示条的落点。
 *
 * 2026-12-14 用户定稿：**故意覆盖**顶栏右侧「公告 / 收藏 / 排序」那几个按钮所在的那一行 ——
 * 用户明确表示「可以覆盖这两个按钮所在区域」，因为那几个图标点错代价极低，
 * 而提示压到「解析」大标题上才是真难看。
 *
 * 所以这里不再是「标题行高度 + 间隙」（那样会落在 64dp，压住展开态大标题的中部），
 * 而是状态栏下面留一点点边就贴上去：8dp。
 */
internal val TopSnackbarTitleRowHeight = 8.dp

/** 提示条与顶栏标题行之间的间隙，避免字贴字 */
private val TopSnackbarGap = 0.dp

/**
 * 顶部提示宿主：样式（圆角 / 颜色 / 出入动画）完全沿用 M3 默认的 [SnackbarHost]，只把落点挪到顶部。
 *
 * ★ 为什么不用 `Scaffold(snackbarHost = ...)`：M3 的 Scaffold 固定把提示贴在底部（bottomBar 之上），
 *   槽位没有任何位置参数。解析结果页底部正好是「开始下载 / 全部下载」这类按钮，提示一弹就盖住，
 *   所以统一改为把这个宿主放进页面 Box 的 `Alignment.TopCenter`。
 *
 * ★ 调用点（`SnackbarController.show` 的调用方）一行都不用改：所有页面共用 [rememberGlobalSnackbarHostState]
 *   返回的同一个 [SnackbarHostState]，换的只是渲染它的宿主。
 *
 * @param topInset true = 让开状态栏（全屏页）；弹窗 / 底部弹层自身窗口不含状态栏，传 false
 * @param titleRowHeight 顶栏标题行高度；弹窗 / 弹层里传 `0.dp` 就贴在自己的内容顶部
 */
@Composable
fun TopSnackbarHost(
    hostState: SnackbarHostState,
    modifier: Modifier = Modifier,
    topInset: Boolean = true,
    titleRowHeight: Dp = TopSnackbarTitleRowHeight
) {
    SnackbarHost(
        hostState = hostState,
        modifier = modifier
            .fillMaxWidth()
            .then(if (topInset) Modifier.statusBarsPadding() else Modifier)
            .padding(top = titleRowHeight + TopSnackbarGap)
    )
}

/** 宿主切换取消旧显示，但保留队首消息，避免遮挡、重复显示和丢失。 */
@Composable
fun rememberGlobalSnackbarHostState(): SnackbarHostState {
    val hostState = remember { SnackbarHostState() }
    val host = remember { Any() }
    DisposableEffect(host) {
        SnackbarController.queue.register(host)
        onDispose { SnackbarController.queue.unregister(host) }
    }
    LaunchedEffect(hostState, host) {
        SnackbarController.queue.eventsFor(host).collectLatest { event ->
            if (event != null) {
                hostState.showSnackbar(event.message)
                SnackbarController.queue.consume(host, event.seq)
            }
        }
    }
    return hostState
}
