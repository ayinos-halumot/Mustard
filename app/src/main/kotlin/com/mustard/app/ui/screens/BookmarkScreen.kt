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

package com.mustard.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AddToHomeScreen
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudQueue
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.RemoveCircleOutline
import androidx.compose.material.icons.outlined.TextFields
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mustard.app.R
import com.mustard.app.data.db.BookmarkEntity
import com.mustard.app.data.db.ParseHistoryEntity
import com.mustard.app.data.network.LinkKind
import com.mustard.app.data.network.LinkRouter
import com.mustard.app.ui.rememberGlobalSnackbarHostState
import com.mustard.app.ui.viewmodel.BookmarkViewModel
import com.mustard.app.ui.theme.effectsDefault
import com.mustard.app.ui.theme.effectsFast
import com.mustard.app.ui.theme.spatialDefault
import com.mustard.app.ui.theme.spatialFast
import com.mustard.app.util.AppStrings
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** 「自定义分类」虚拟选项标识（不参与持久化，仅用于弹窗交互） */
private const val CUSTOM_CATEGORY = "__custom__"

/** 「收藏与历史」页的两个分页（用 String 存 rememberSaveable，避免 enum 的序列化包装） */
private const val TAB_BOOKMARKS = "bookmarks"
private const val TAB_HISTORY = "history"

/**
 * 「收藏与历史」页：两个分页 ——
 * **收藏**（分类筛选 + 收藏列表，支持新增 / 解析 / 复制 / 修改分类 / 删除）与
 * **历史**（每次解析自动留的记录：可点回去再解析一次、单条删除、清空）。
 *
 * ★ 为什么合成一页：收藏与历史是同一个使用场景的两半（「我存下的」和「我解析过的」），
 *   而解析页右上角只有一个入口 —— 拆成两页要么多一层跳转，要么多一个图标。
 *
 * ★ 点条目走哪条解析流程**不在本页判断**：链接交给 [onResolve]，由宿主用 [LinkRouter] 分流
 *   （媒体 / GitHub / 网盘）。本页只管展示与删除。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookmarkScreen(
    viewModel: BookmarkViewModel,
    onBack: () -> Unit,
    /** 点击收藏 / 历史条目 → 关闭本页，并按链接类型分流解析 */
    onResolve: (link: String, pwd: String) -> Unit,
    modifier: Modifier = Modifier
) {
    val bookmarks by viewModel.bookmarks.collectAsState()
    val history by viewModel.history.collectAsState()
    val categories by viewModel.categories.collectAsState()
    val context = LocalContext.current

    // 独立全屏覆盖页：自带 Snackbar 宿主（覆盖层会遮挡主页 Scaffold 的 SnackbarHost）
    val snackbarHostState = rememberGlobalSnackbarHostState()

    var selectedTab by rememberSaveable { mutableStateOf(TAB_BOOKMARKS) }
    val isHistoryTab = selectedTab == TAB_HISTORY

    // null 表示「全部」
    var selectedCategory by rememberSaveable { mutableStateOf<String?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }
    // 清空历史前的二次确认
    var showClearHistory by remember { mutableStateOf(false) }
    var editingBookmark by remember { mutableStateOf<BookmarkEntity?>(null) }
    var menuBookmark by remember { mutableStateOf<BookmarkEntity?>(null) }
    // 自定义主页快捷方式色块文字（仅主页快捷方式用得到）
    var labelBookmark by remember { mutableStateOf<BookmarkEntity?>(null) }

    val filtered = remember(bookmarks, selectedCategory) {
        val cat = selectedCategory
        if (cat == null) bookmarks else bookmarks.filter { it.category == cat }
    }

    BackHandler { onBack() }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.rs_bookmarks_title), style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.rs_back))
                    }
                },
                actions = {
                    if (isHistoryTab) {
                        // 清空：只在有记录时给入口，点了先弹二次确认
                        if (history.isNotEmpty()) {
                            IconButton(onClick = { showClearHistory = true }) {
                                Icon(
                                    imageVector = Icons.Outlined.DeleteSweep,
                                    contentDescription = stringResource(R.string.rs_history_clear)
                                )
                            }
                        }
                    } else {
                        IconButton(onClick = { showAddDialog = true }) {
                            Icon(Icons.Outlined.Add, contentDescription = stringResource(R.string.rs_add_bookmark))
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            // 收藏 / 历史：两段式分段控件（与登录页「账号密码 | 短信登录」同一个控件、同一套样式）
            SingleChoiceSegmentedButtonRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                SegmentedButton(
                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                    onClick = { selectedTab = TAB_BOOKMARKS },
                    selected = !isHistoryTab
                ) { Text(stringResource(R.string.rs_tab_bookmarks)) }
                SegmentedButton(
                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                    onClick = { selectedTab = TAB_HISTORY },
                    selected = isHistoryTab
                ) { Text(stringResource(R.string.rs_tab_history)) }
            }

            if (isHistoryTab) {
                HistoryList(
                    history = history,
                    onOpen = { entry -> onResolve(entry.link, "") },
                    onDelete = { entry -> viewModel.deleteHistory(entry.id) },
                    modifier = Modifier.weight(1f)
                )
            } else {
                BookmarkList(
                    bookmarks = filtered,
                    categories = categories,
                    selectedCategory = selectedCategory,
                    onSelectCategory = { selectedCategory = it },
                    onOpen = { bookmark -> onResolve(bookmark.link, bookmark.pwd) },
                    onLongClick = { menuBookmark = it },
                    onAdd = { showAddDialog = true },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }

    // 清空历史：二次确认（不可撤销，所以不用 snackbar 撤销条那一套）
    if (showClearHistory) {
        AlertDialog(
            onDismissRequest = { showClearHistory = false },
            title = { Text(stringResource(R.string.rs_history_clear)) },
            text = { Text(stringResource(R.string.rs_history_clear_confirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearHistory = false
                        viewModel.clearHistory()
                    }
                ) {
                    Text(stringResource(R.string.rs_confirm), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearHistory = false }) {
                    Text(stringResource(R.string.rs_cancel))
                }
            }
        )
    }

    // 添加收藏弹窗
    if (showAddDialog) {
        AddBookmarkDialog(
            categories = categories,
            onConfirm = { link, title, category, pwd ->
                showAddDialog = false
                // ★ 平台列按「媒体 → GitHub → 网盘」的既有识别顺序取值：
                //   媒体链接（B站 / 微博 / 小红书 / 抖音 …）也能收藏，平台列存视频平台枚举名，
                //   列表据此显示平台名并打「媒体」图标 —— 以前这里只认网盘和 GitHub，媒体链接存成空串，
                //   于是列表里既没有平台标签、点开还会被当成网盘链接去解析。
                val route = LinkRouter.classify(link)
                val platform = when (route.kind) {
                    LinkKind.MEDIA -> route.media?.platform?.name.orEmpty()
                    LinkKind.GITHUB -> "GITHUB"
                    else -> route.share?.platform?.name.orEmpty()
                }
                val parsed = route.share
                viewModel.addBookmark(
                    link = link,
                    title = title,
                    platform = platform,
                    pwd = pwd.ifBlank { parsed?.pwd.orEmpty() },
                    category = category
                )
            },
            onDismiss = { showAddDialog = false }
        )
    }

    // 修改分类弹窗
    editingBookmark?.let { bookmark ->
        EditCategoryDialog(
            currentCategory = bookmark.category,
            categories = categories,
            onConfirm = { category ->
                viewModel.updateCategory(bookmark.id, category)
                editingBookmark = null
            },
            onDismiss = { editingBookmark = null }
        )
    }

    // 长按操作菜单
    menuBookmark?.let { bookmark ->
        BookmarkMenuDialog(
            bookmark = bookmark,
            onResolve = {
                menuBookmark = null
                onResolve(bookmark.link, bookmark.pwd)
            },
            onCopy = {
                menuBookmark = null
                copyToClipboard(context, bookmark.link)
                com.mustard.app.ui.SnackbarController.show(AppStrings.get(R.string.rs_link_copied))
            },
            onEditCategory = {
                menuBookmark = null
                editingBookmark = bookmark
            },
            onToggleHome = {
                // 先关弹窗再切状态，避免菜单停留在旧状态上
                val pinned = bookmark.homePinned
                menuBookmark = null
                viewModel.setHomePinned(bookmark.id, !pinned)
            },
            onEditLabel = {
                menuBookmark = null
                labelBookmark = bookmark
            },
            onDelete = {
                menuBookmark = null
                viewModel.delete(bookmark.id)
            },
            onDismiss = { menuBookmark = null }
        )
    }

    // 自定义主页快捷方式色块文字
    labelBookmark?.let { bookmark ->
        HomeLabelDialog(
            bookmark = bookmark,
            onConfirm = { label ->
                viewModel.setHomeLabel(bookmark.id, label)
                labelBookmark = null
            },
            onDismiss = { labelBookmark = null }
        )
    }
}

/** 预设分类按当前语言展示；自定义分类原样展示 */
@Composable
private fun categoryLabel(category: String): String =
    BookmarkEntity.presetLabelRes(category)?.let { stringResource(it) } ?: category

/** 分类筛选胶囊：全部 + 各分类 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun CategoryFilterBar(
    categories: List<String>,
    selected: String?,
    onSelect: (String?) -> Unit
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FilterChip(
            selected = selected == null,
            onClick = { onSelect(null) },
            label = { Text(stringResource(R.string.rs_all)) }
        )
        categories.forEach { cat ->
            FilterChip(
                selected = selected == cat,
                onClick = { onSelect(cat) },
                label = { Text(categoryLabel(cat)) }
            )
        }
    }
}

/** 收藏分页：分类筛选作为列表头部（随列表一起滚动）+ 收藏条目 */
@Composable
private fun BookmarkList(
    bookmarks: List<BookmarkEntity>,
    categories: List<String>,
    selectedCategory: String?,
    onSelectCategory: (String?) -> Unit,
    onOpen: (BookmarkEntity) -> Unit,
    onLongClick: (BookmarkEntity) -> Unit,
    onAdd: () -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item(key = "categories") {
            CategoryFilterBar(
                categories = categories,
                selected = selectedCategory,
                onSelect = onSelectCategory
            )
        }
        if (bookmarks.isEmpty()) {
            item(key = "empty") {
                EmptyBookmark(onAdd = onAdd)
            }
        } else {
            items(bookmarks, key = { it.id }) { bookmark ->
                BookmarkRow(
                    bookmark = bookmark,
                    onClick = { onOpen(bookmark) },
                    onLongClick = { onLongClick(bookmark) }
                )
            }
        }
    }
}

/** 类型图标：媒体（播放）/ GitHub（代码）/ 网盘（云）—— 只看图标就能分清这条是什么 */
private fun kindIcon(kind: LinkKind) = when (kind) {
    LinkKind.MEDIA -> Icons.Outlined.PlayCircle
    LinkKind.GITHUB -> Icons.Outlined.Code
    LinkKind.DRIVE, LinkKind.UNKNOWN -> Icons.Outlined.CloudQueue
}

/** 收藏列表项：平台 / 分类标签 + 标题 + 链接，点击解析、长按打开菜单 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BookmarkRow(
    bookmark: BookmarkEntity,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            // 平台 + 类型：类型由「存下来的平台名 → 链接重新识别」判定（见 LinkRouter.kindOf），
            // 所以老数据（媒体链接当年平台列为空）也能正确标成媒体。
            val kind = remember(bookmark.platform, bookmark.link) {
                LinkRouter.kindOf(bookmark.platform, bookmark.link)
            }
            val platformLabel = remember(bookmark.platform, bookmark.link) {
                LinkRouter.platformLabel(bookmark.platform, bookmark.link)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (platformLabel.isNotBlank()) {
                    val isMedia = kind == LinkKind.MEDIA
                    val container = if (isMedia) {
                        MaterialTheme.colorScheme.tertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    }
                    val onContainer = if (isMedia) {
                        MaterialTheme.colorScheme.onTertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    }
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = container
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Icon(
                                imageVector = kindIcon(kind),
                                contentDescription = null,
                                modifier = Modifier.size(12.dp),
                                tint = onContainer
                            )
                            Spacer(modifier = Modifier.width(3.dp))
                            Text(
                                text = platformLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = onContainer
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                }
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer
                ) {
                    Text(
                        text = categoryLabel(bookmark.category),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
                if (bookmark.homePinned) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Home,
                                contentDescription = null,
                                modifier = Modifier.size(12.dp),
                                tint = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                            Spacer(modifier = Modifier.width(3.dp))
                            Text(
                                text = stringResource(R.string.rs_home),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = bookmark.title.ifBlank { bookmark.link },
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (bookmark.title.isNotBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = bookmark.link,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** 历史分页：最近 N 条解析记录（时间倒序），点击再解析一次，右侧单条删除 */
@Composable
private fun HistoryList(
    history: List<ParseHistoryEntity>,
    onOpen: (ParseHistoryEntity) -> Unit,
    onDelete: (ParseHistoryEntity) -> Unit,
    modifier: Modifier = Modifier
) {
    if (history.isEmpty()) {
        HistoryEmpty(modifier = modifier)
        return
    }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(history, key = { it.id }) { entry ->
            HistoryRow(
                entry = entry,
                onClick = { onOpen(entry) },
                onDelete = { onDelete(entry) }
            )
        }
    }
}

/**
 * 历史条目：结果图标 + 平台 + 时间 + 标题 + 第二行（成功给链接，失败给「错误码 · 可读原因」）。
 *
 * 第二行也是「这条到底是什么」的兜底：失败的记录没有标题，用户只能靠链接 / 错误码认出来。
 */
@Composable
private fun HistoryRow(
    entry: ParseHistoryEntity,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    val platformLabel = remember(entry.platform, entry.link) {
        LinkRouter.platformLabel(entry.platform, entry.link)
    }
    val time = remember(entry.parseTime) { formatHistoryTime(entry.parseTime) }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clickable(onClick = onClick)
                    .padding(14.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = if (entry.success) {
                            Icons.Outlined.CheckCircle
                        } else {
                            Icons.Outlined.ErrorOutline
                        },
                        contentDescription = stringResource(
                            if (entry.success) R.string.rs_history_success else R.string.rs_history_failed
                        ),
                        modifier = Modifier.size(14.dp),
                        tint = if (entry.success) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        }
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    if (platformLabel.isNotBlank()) {
                        Text(
                            text = platformLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    Text(
                        text = time,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = entry.title.ifBlank { entry.link },
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    // 成功给链接；失败给「错误码 · 原因」—— 错误码短且稳定，方便对着日志排查
                    text = if (entry.success) {
                        entry.link
                    } else {
                        listOf(entry.errorCode, entry.errorText)
                            .filter { it.isNotBlank() }
                            .joinToString(" · ")
                            .ifBlank { entry.link }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (entry.success) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = Icons.Outlined.Delete,
                    contentDescription = stringResource(R.string.rs_delete),
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

/** 历史空状态 */
@Composable
private fun HistoryEmpty(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = Icons.Outlined.History,
            contentDescription = null,
            modifier = Modifier.size(48.dp),
            tint = MaterialTheme.colorScheme.outline
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.rs_no_history),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.rs_no_history_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
            textAlign = TextAlign.Center
        )
    }
}

/** 历史时间：当天只显示时分，跨天带日期（与下载页的紧凑写法一致） */
private fun formatHistoryTime(time: Long): String {
    val target = Calendar.getInstance().apply { timeInMillis = time }
    val now = Calendar.getInstance()
    val sameDay = target.get(Calendar.YEAR) == now.get(Calendar.YEAR) &&
        target.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)
    val pattern = if (sameDay) "HH:mm" else "MM-dd HH:mm"
    return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(time))
}

/** 空状态 */
@Composable
private fun EmptyBookmark(onAdd: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = Icons.Outlined.BookmarkBorder,
            contentDescription = null,
            modifier = Modifier.size(48.dp),
            tint = MaterialTheme.colorScheme.outline
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.rs_no_bookmarks),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.rs_no_bookmarks_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(16.dp))
        Button(onClick = onAdd) {
            Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text(stringResource(R.string.rs_add_bookmark))
        }
    }
}

/** 新增收藏弹窗：链接 + 标题 + 提取码 + 分类 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun AddBookmarkDialog(
    categories: List<String>,
    onConfirm: (link: String, title: String, category: String, pwd: String) -> Unit,
    onDismiss: () -> Unit
) {
    var link by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var pwd by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf(BookmarkEntity.DEFAULT_CATEGORY) }
    var customCategory by remember { mutableStateOf("") }
    val isCustom = selectedCategory == CUSTOM_CATEGORY
    val scrollState = rememberScrollState()
    // 选中「自定义」后自动滚到底部，确保输入框可见（收藏弹窗内容较长，输入框默认在视口外）
    LaunchedEffect(isCustom) {
        if (isCustom) {
            kotlinx.coroutines.delay(300)
            // 展开动画结束后滚动到底部（maxValue 稳定后）
            kotlinx.coroutines.delay(120)
            scrollState.animateScrollTo(scrollState.maxValue)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.rs_add_bookmark)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(scrollState),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = link,
                    onValueChange = { link = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.rs_share_link_label)) },
                    placeholder = { Text(stringResource(R.string.rs_paste_share_link)) },
                    leadingIcon = { Icon(Icons.Outlined.Link, contentDescription = null) },
                    minLines = 2,
                    maxLines = 4,
                    shape = MaterialTheme.shapes.large
                )
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.rs_title_optional)) },
                    singleLine = true,
                    shape = MaterialTheme.shapes.large
                )
                OutlinedTextField(
                    value = pwd,
                    onValueChange = { pwd = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.rs_extract_code_optional)) },
                    singleLine = true,
                    shape = MaterialTheme.shapes.large
                )
                Text(
                    text = stringResource(R.string.rs_category),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // 「自定义」置顶显示，方便直接新建分类（过滤分类里同名字项，避免出现两个"自定义"chip）
                    FilterChip(
                        selected = isCustom,
                        onClick = { selectedCategory = CUSTOM_CATEGORY },
                        label = { Text(stringResource(R.string.rs_custom)) }
                    )
                    categories.filter { it != CUSTOM_CATEGORY }.forEach { cat ->
                        FilterChip(
                            selected = selectedCategory == cat,
                            onClick = { selectedCategory = cat },
                            label = { Text(categoryLabel(cat)) }
                        )
                    }
                }
                // 选择「自定义」时才展开输入框（与解析页「添加至收藏」交互一致，带动画）
                AnimatedVisibility(
                    visible = isCustom,
                    enter = expandVertically(spatialDefault()) + fadeIn(effectsDefault()),
                    exit = shrinkVertically(spatialFast()) + fadeOut(effectsFast())
                ) {
                    OutlinedTextField(
                        value = customCategory,
                        onValueChange = { customCategory = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.rs_custom_category)) },
                        singleLine = true,
                        shape = MaterialTheme.shapes.large
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = link.isNotBlank() && !(isCustom && customCategory.isBlank()),
                onClick = {
                    onConfirm(
                        link.trim(),
                        title.trim(),
                        if (isCustom) customCategory.trim() else selectedCategory,
                        pwd.trim()
                    )
                }
            ) { Text(stringResource(R.string.rs_bookmark)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.rs_cancel)) }
        }
    )
}

/** 解析详情页「添加至收藏」弹窗：可自定义标题；分类选择含「自定义」选项，点击后展开输入框 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun AddToBookmarkDialog(
    title: String,
    initialCategory: String,
    categories: List<String>,
    onConfirm: (title: String, category: String) -> Unit,
    onDismiss: () -> Unit
) {
    var titleInput by remember { mutableStateOf(title) }
    var selectedCategory by remember { mutableStateOf(initialCategory) }
    var customCategory by remember { mutableStateOf("") }
    val isCustom = selectedCategory == CUSTOM_CATEGORY

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.rs_add_to_bookmark)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = titleInput,
                    onValueChange = { titleInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.rs_title_optional)) },
                    singleLine = true,
                    shape = MaterialTheme.shapes.large
                )
                Text(
                    text = stringResource(R.string.rs_category),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // 「自定义」置顶显示，方便直接新建分类（过滤分类里同名字项，避免出现两个"自定义"chip）
                    FilterChip(
                        selected = isCustom,
                        onClick = { selectedCategory = CUSTOM_CATEGORY },
                        label = { Text(stringResource(R.string.rs_custom)) }
                    )
                    categories.filter { it != CUSTOM_CATEGORY }.forEach { cat ->
                        FilterChip(
                            selected = selectedCategory == cat,
                            onClick = { selectedCategory = cat },
                            label = { Text(categoryLabel(cat)) }
                        )
                    }
                }
                AnimatedVisibility(
                    visible = isCustom,
                    enter = expandVertically(spatialDefault()) + fadeIn(effectsDefault()),
                    exit = shrinkVertically(spatialFast()) + fadeOut(effectsFast())
                ) {
                    OutlinedTextField(
                        value = customCategory,
                        onValueChange = { customCategory = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.rs_custom_category)) },
                        singleLine = true,
                        shape = MaterialTheme.shapes.large
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !(isCustom && customCategory.isBlank()),
                onClick = {
                    onConfirm(
                        titleInput.trim(),
                        if (isCustom) customCategory.trim() else selectedCategory
                    )
                }
            ) { Text(stringResource(R.string.rs_bookmark)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.rs_cancel)) }
        }
    )
}

/** 修改分类弹窗 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun EditCategoryDialog(
    currentCategory: String,
    categories: List<String>,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var selectedCategory by remember { mutableStateOf(currentCategory) }
    var customCategory by remember { mutableStateOf("") }
    val isCustom = selectedCategory == CUSTOM_CATEGORY
    val scrollState = rememberScrollState()
    // 选中「自定义」后自动滚到底部，确保输入框可见
    LaunchedEffect(isCustom) {
        if (isCustom) {
            kotlinx.coroutines.delay(250)
            scrollState.animateScrollTo(scrollState.maxValue)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.rs_edit_category)) },
        text = {
            // 横屏/小屏时内容超高可滚动，避免按钮被挤出屏幕
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(scrollState),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // 「自定义」置顶显示，方便直接新建分类
                    FilterChip(
                        selected = isCustom,
                        onClick = { selectedCategory = CUSTOM_CATEGORY },
                        label = { Text(stringResource(R.string.rs_custom)) }
                    )
                    categories.forEach { cat ->
                        FilterChip(
                            selected = selectedCategory == cat,
                            onClick = { selectedCategory = cat },
                            label = { Text(categoryLabel(cat)) }
                        )
                    }
                }
                // 选择「自定义」时才展开输入框（与添加收藏弹窗交互一致，带动画）
                AnimatedVisibility(
                    visible = isCustom,
                    enter = expandVertically(spatialDefault()) + fadeIn(effectsDefault()),
                    exit = shrinkVertically(spatialFast()) + fadeOut(effectsFast())
                ) {
                    OutlinedTextField(
                        value = customCategory,
                        onValueChange = { customCategory = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.rs_custom_category)) },
                        singleLine = true,
                        shape = MaterialTheme.shapes.large
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !(isCustom && customCategory.isBlank()),
                onClick = {
                    onConfirm(if (isCustom) customCategory.trim() else selectedCategory)
                }
            ) { Text(stringResource(R.string.rs_confirm)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.rs_cancel)) }
        }
    )
}

/** 长按操作菜单 */
@Composable
private fun BookmarkMenuDialog(
    bookmark: BookmarkEntity,
    onResolve: () -> Unit,
    onCopy: () -> Unit,
    onEditCategory: () -> Unit,
    onToggleHome: () -> Unit,
    onEditLabel: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = bookmark.title.ifBlank { bookmark.link },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        text = {
            Column {
                TextButton(onClick = onResolve, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Outlined.Link, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.rs_resolve))
                }
                TextButton(onClick = onCopy, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.rs_copy_link))
                }
                TextButton(onClick = onEditCategory, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Outlined.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.rs_edit_category))
                }
                TextButton(onClick = onToggleHome, modifier = Modifier.fillMaxWidth()) {
                    Icon(
                        imageVector = if (bookmark.homePinned) {
                            Icons.Outlined.RemoveCircleOutline
                        } else {
                            Icons.Outlined.AddToHomeScreen
                        },
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(if (bookmark.homePinned) stringResource(R.string.rs_remove_from_home) else stringResource(R.string.rs_add_to_home))
                }
                // 色块文字只有主页快捷方式用得到，所以只在已添加时给入口
                if (bookmark.homePinned) {
                    TextButton(onClick = onEditLabel, modifier = Modifier.fillMaxWidth()) {
                        Icon(
                            Icons.Outlined.TextFields,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.rs_custom_icon_text))
                    }
                }
                TextButton(onClick = onDelete, modifier = Modifier.fillMaxWidth()) {
                    Icon(
                        Icons.Outlined.Delete,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.error
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.rs_delete), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.rs_cancel)) }
        }
    )
}

/** 自定义主页快捷方式色块文字（留空 = 恢复自动取标题前几个字） */
@Composable
private fun HomeLabelDialog(
    bookmark: BookmarkEntity,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var text by remember(bookmark.id) { mutableStateOf(bookmark.homeLabel) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.rs_custom_icon_text)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.rs_custom_icon_hint, HOME_LABEL_MAX_LENGTH),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = text,
                    // 直接截断而不是报错：粘贴长文本时给出最短路径
                    onValueChange = { if (it.length <= HOME_LABEL_MAX_LENGTH) text = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.rs_color_block_text)) },
                    placeholder = { Text(homeTileLabel(bookmark)) },
                    supportingText = { Text(stringResource(R.string.rs_color_block_auto, HOME_LABEL_MAX_LENGTH)) },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(text) }) { Text(stringResource(R.string.rs_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.rs_cancel)) }
        }
    )
}

/**
 * 平台枚举名 → 展示名（收藏 / 历史共用）。
 *
 * 现在直接复用 [LinkRouter.platformLabel]：**网盘平台与视频平台（媒体链接）都由各自枚举提供
 * 展示名**，不再在 UI 层维护一份 `when`。以前这里只列了 7 个网盘平台，视频平台名（BILIBILI 等）
 * 全掉进 else 分支显示成「网盘」，媒体链接因此看不出是什么平台。
 *
 * [link] 可缺省：老数据平台列为空时，传链接可让识别器现认一次（见 [LinkRouter.kindOf]）。
 */
internal fun bookmarkPlatformLabel(platform: String, link: String = ""): String =
    LinkRouter.platformLabel(platform, link).ifBlank { AppStrings.get(R.string.rs_platform_generic) }

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("yunx_bookmark", text))
}
