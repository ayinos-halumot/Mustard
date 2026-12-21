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

import androidx.compose.ui.res.stringResource
import com.mustard.app.R
import com.mustard.app.util.AppStrings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.BookmarkAdd
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import com.mustard.app.data.network.video.VideoMedia
import com.mustard.app.data.network.video.VideoMediaKind
import com.mustard.app.data.network.video.VideoParseResult
import com.mustard.app.data.network.video.platformLabel
import com.mustard.app.data.prefs.SettingsRepository
import com.mustard.app.ui.SnackbarController
import com.mustard.app.ui.items.MultiSelectAction
import com.mustard.app.ui.items.MultiSelectBar
import com.mustard.app.ui.items.logoRes
import com.mustard.app.ui.preview.MediaPlayerPane
import com.mustard.app.ui.preview.PreviewKind
import com.mustard.app.ui.preview.PreviewLauncher
import com.mustard.app.ui.preview.PreviewMedia
import com.mustard.app.ui.preview.previewNetworkHeaders
import com.mustard.app.ui.resolve.formatSize
import com.mustard.app.ui.theme.ListGroupGap
import com.mustard.app.ui.theme.listGroupShape
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 图集每页展示的张数（两列 → 每页 5 行） */
private const val IMAGE_PAGE_SIZE = 10

/**
 * 视频/图文解析结果区：平台信息 + 作品描述 + 媒体列表（或图集网格）+ 一键下载。
 *
 * 由解析页（[ResolveScreen]）在 `ResolveUiState.Video` 状态下直接内嵌，不是全屏覆盖层，
 * 因此用普通 Column 跟随解析页现有布局；但仍自带不透明 [Surface] 底色，
 * 避免深色模式下半透明背景透出后面内容发黑。
 *
 * ★ **图片笔记直接铺两列缩略图**（不再是「一条图片一行 + 眼睛图标」）：图集的价值就是「看」，
 *   逼用户挨个点小眼睛才看得到图是没道理的。缩略图带解析时算好的请求头（[VideoMedia.headers]），
 *   点任意一张进全屏预览 —— 那里能左右翻页、能双指放大，顶栏有「下载」。
 *   **图片过多按页展示**（每页 [IMAGE_PAGE_SIZE] 张），否则一屏几百张、滚动条直接拉爆。
 *
 * ★ 「全部下载」固定在底部：它以前跟在媒体列表最后，图集一长就得先滚到底才够得着。
 */
@Composable
fun VideoResultSection(
    result: VideoParseResult,
    onDownloadMedia: (VideoMedia) -> Unit,
    /** 「仅下载音频」：产物是 `.m4a`，对视频行才显示入口 */
    onDownloadAudio: (VideoMedia) -> Unit,
    onDownloadAll: () -> Unit,
    onDownloadSelected: (List<VideoMedia>) -> Unit,
    onBack: () -> Unit,
    /**
     * 顶栏「收藏」入口（收藏「收藏与历史」页的收藏分页）。
     *
     * null = 不显示入口（未接收藏的表 / 预览等场景）。媒体链接以前在结果页没有任何收藏入口，
     * 而收藏页又只认网盘链接 —— 两处一起补上，媒体链接才真正「存得下、点得开」。
     */
    onBookmark: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    // 空直链的图片既预览不了也下载不了：直接不算数，否则格子里是个灰块、还会把下标算歪
    val images = remember(result) {
        result.medias.filter { it.kind == VideoMediaKind.IMAGE && it.url.isNotBlank() }
    }
    // 全是图片 = 图片笔记，走网格；只要含视频/音频就仍按行展示（清晰度/大小得用文字说明）
    // 结果页按「图片 / 视频 / 音乐 / 文案」四组展示，空组不显示；动图仍归图片
    val videos = remember(result) {
        result.medias.filter { it.kind == VideoMediaKind.VIDEO && it.url.isNotBlank() }
    }
    val audios = remember(result) {
        result.medias.filter { it.kind == VideoMediaKind.AUDIO && it.url.isNotBlank() }
    }
    val allSelectable = remember(result) { result.medias.filter { it.url.isNotBlank() } }

    // 图集展示方式：主题与外观里的开关（默认连续滚动）。直接读本地设置，从设置页返回后重新组合即生效。
    val appContext = LocalContext.current
    val prefs = remember { SettingsRepository(appContext) }
    val infiniteScroll = prefs.videoImageInfiniteScroll

    // 图集多选（长按缩略图进入）。用 **url 当键**而不是下标：切页、以及同 url 的重复项都不会串选
    var selectionMode by remember(result) { mutableStateOf(false) }
    var selectedUrls by remember(result) { mutableStateOf(emptySet<String>()) }
    val exitSelection: () -> Unit = {
        selectionMode = false
        selectedUrls = emptySet()
    }
    // 系统返回键：多选时先退出多选，否则离开解析结果页回到输入页（输入框内容保留，与网盘详情页一致）
    // ★ 必须一直 enabled：此前只拦多选态，非多选时按返回键没人接 → Activity 被结束、直接退回桌面
    BackHandler {
        if (selectionMode) exitSelection() else onBack()
    }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface
    ) {
        // 外层 Box：多选的悬浮操作栏要叠在内容之上（见 MultiSelectBar）
        Box(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                if (selectionMode) {
                    ImageSelectionTopBar(
                        selectedCount = selectedUrls.size,
                        allSelected = selectedUrls.size == allSelectable.size,
                        onExit = exitSelection,
                        onToggleSelectAll = {
                            selectedUrls = if (selectedUrls.size == allSelectable.size) {
                                emptySet()
                            } else {
                                allSelectable.map { it.url }.toSet()
                            }
                        }
                    )
                } else {
                    VideoResultTopBar(result = result, onBack = onBack, onBookmark = onBookmark)
                }

                GroupedMediaContent(
                    result = result,
                    images = images,
                    videos = videos,
                    audios = audios,
                    selectionMode = selectionMode,
                    selectedUrls = selectedUrls,
                    onPreview = { media -> openMediaPreview(result, allSelectable, media, onDownloadMedia) },
                    onToggleSelect = { media ->
                        selectedUrls = if (media.url in selectedUrls) {
                            selectedUrls - media.url
                        } else {
                            selectedUrls + media.url
                        }
                    },
                    onEnterSelection = { media ->
                        selectionMode = true
                        selectedUrls = selectedUrls + media.url
                    },
                    onDownloadMedia = onDownloadMedia,
                    modifier = Modifier.weight(1f)
                )

                // 多选时不显示「全部下载」：底部让位给 MultiSelectBar 的「下载所选」
                if (!selectionMode) {
                    DownloadAllBar(result = result, onDownloadAll = onDownloadAll)
                }
            }

            if (selectionMode) {
                MultiSelectBar(
                    count = selectedUrls.size,
                    actions = listOf(
                        MultiSelectAction(
                            label = stringResource(R.string.sh_download_selected),
                            icon = Icons.Outlined.Download,
                            tint = MaterialTheme.colorScheme.primary
                        ) {
                            // 走批量入口：多张会在下载页收纳成一个可折叠的文件夹组（见 downloadVideoMedias）
                            onDownloadSelected(allSelectable.filter { it.url in selectedUrls })
                            exitSelection()
                        }
                    )
                )
            }
        }
    }
}

/** 顶栏：返回 + 平台徽标 + 平台名 + 标题 + 收藏（固定不滚动，返回入口始终可见） */
@Composable
private fun VideoResultTopBar(
    result: VideoParseResult,
    onBack: () -> Unit,
    onBookmark: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.sh_back))
        }
        // 平台 Logo：按图标自身形状原样画（不裁圆、不垫底色，理由见 PlatformLogos 的 KDoc）
        Image(
            painter = painterResource(result.platform.logoRes()),
            contentDescription = null,
            modifier = Modifier.size(40.dp),
            contentScale = ContentScale.Fit
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = result.platformLabel(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = result.title.ifBlank { stringResource(R.string.sh_video_content) },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (onBookmark != null) {
            IconButton(onClick = onBookmark) {
                Icon(
                    imageVector = Icons.Outlined.BookmarkAdd,
                    contentDescription = stringResource(R.string.rs_add_to_bookmark),
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

/**
 * 多选态的顶栏：结构照搬网盘多选（`ShareDetailScreen`）—— 返回键变成「退出多选」，
 * 标题换成「已选 N 张」，右侧给「全选 / 取消全选」。
 *
 * ★ 与网盘保持同一套措辞与位置：用户在多选这件事上不该学两遍。
 */
@Composable
private fun ImageSelectionTopBar(
    selectedCount: Int,
    allSelected: Boolean,
    onExit: () -> Unit,
    onToggleSelectAll: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onExit) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.sh_exit_multi_select))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.sh_selected_count_images, selectedCount),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = if (allSelected) stringResource(R.string.sh_all_selected) else stringResource(R.string.sh_tap_image_to_select),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        TextButton(onClick = onToggleSelectAll) {
            Text(if (allSelected) stringResource(R.string.sh_deselect_all) else stringResource(R.string.sh_select_all))
        }
    }
}

/** 图集分页条：`共 N 张 · 第 1/3 页` + 上一页 / 下一页 */
@Composable
private fun ImagePagerBar(page: Int, pageCount: Int, total: Int, onPageChange: (Int) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.sh_page_info, total, page + 1, pageCount),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        TextButton(onClick = { onPageChange(page - 1) }, enabled = page > 0) { Text(stringResource(R.string.sh_prev_page)) }
        TextButton(onClick = { onPageChange(page + 1) }, enabled = page < pageCount - 1) { Text(stringResource(R.string.sh_next_page)) }
    }
}

/**
 * 图集缩略图：1:1 裁剪 + 左上角「3/9」角标 + 右下角下载按钮；**长按进入多选**。
 *
 * ★ 请求头必须和全屏大图**完全一致**（同一份 [VideoMedia.headers]）：图集 CDN 校验 Referer/Cookie，
 *   缩略图漏带就会是一片灰块 —— 而点开大图又能看，这种「只有网格是坏的」最难排查。
 * ★ 多选态下右下角的下载按钮让位给勾选框：此时点格子是「选中/取消」，再摆个下载按钮只会误触
 *   （要下多张走底部工具栏的「下载所选」）。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ImageGridCell(
    media: VideoMedia,
    index: Int,
    total: Int,
    selectionMode: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onDownload: () -> Unit
) {
    val context = LocalContext.current
    val request = remember(context, media.url, media.headers) {
        ImageRequest.Builder(context)
            .data(media.url)
            .httpHeaders(previewNetworkHeaders(media.headers))
            .build()
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(MaterialTheme.shapes.medium)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Box {
            AsyncImage(
                model = request,
                contentDescription = stringResource(R.string.sh_image_index, index + 1),
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )

            // 选中标记：压一层主色薄纱。亮底图片上只画勾选框很容易看不出来
            if (selected) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.28f))
                )
            }

            CellBadge(
                text = "${index + 1}/$total",
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
            )

            if (selectionMode) {
                Checkbox(
                    checked = selected,
                    // null = 不接管点击：整格的 onClick 负责切换选中，避免点勾选框有两条路径
                    onCheckedChange = null,
                    modifier = Modifier.align(Alignment.TopEnd)
                )
            } else {
                IconButton(
                    onClick = onDownload,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(4.dp)
                        .size(34.dp)
                        .background(
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            shape = CircleShape
                        )
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Download,
                        contentDescription = stringResource(R.string.sh_download_this_image),
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}

/** 缩略图角标（半透明胶囊）：底色用它而不是纯色，压在明暗不一的图片上都读得清 */
@Composable
private fun CellBadge(text: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surfaceContainerHighest
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** 底部固定的「全部下载」：列表与网格两种布局共用同一个入口 */
@Composable
private fun DownloadAllBar(result: VideoParseResult, onDownloadAll: () -> Unit) {
    // 没有媒体时不占位（空结果通常意味着解析没拿到直链）
    if (result.medias.isEmpty()) return
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Button(
            onClick = onDownloadAll,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .height(48.dp)
        ) {
            Text(stringResource(R.string.sh_download_all_count, result.medias.size))
        }
    }
}

/** 作品信息块：作者、发布时间、正文/文案（超长折叠，点击展开，可一键复制原文） */
@Composable
private fun VideoMetaBlock(result: VideoParseResult, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    // 元信息行：作者 / 发布时间（时间戳为 0 表示未知，不显示）
    val metaLine = buildList {
        if (result.author.isNotBlank()) add(result.author)
        val date = formatVideoDate(result.timestampSeconds)
        if (date.isNotBlank()) add(date)
        if (result.medias.isNotEmpty()) add(stringResource(R.string.sh_total_items, result.medias.size))
    }.joinToString("  ·  ")

    Column(modifier = modifier.padding(bottom = 12.dp)) {
        if (metaLine.isNotBlank()) {
            Text(
                text = metaLine,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        // 文案：抖音/快手的分享文案、小红书笔记正文、B站简介都落在这里。
        // 个别平台的「文案」就是标题本身（解析器把它同时写进 text），此时仍照常展示，
        // 因为顶栏标题最多两行、必然会被截断，这里才是完整的原文。
        val caption = result.text.ifBlank { result.title }
        if (caption.isNotBlank()) {
            var expanded by remember(caption) { mutableStateOf(false) }
            val canExpand = caption.length > 60
            Text(
                text = caption,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = if (expanded) Int.MAX_VALUE else 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .padding(top = if (metaLine.isNotBlank()) 6.dp else 0.dp)
                    .clickable(enabled = canExpand) { expanded = !expanded }
            )
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 2.dp)) {
                if (canExpand) {
                    Text(
                        text = if (expanded) stringResource(R.string.sh_collapse) else stringResource(R.string.sh_expand),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .padding(end = 16.dp)
                            .clickable { expanded = !expanded }
                    )
                }
                // 复制原文而不是折叠后的显示文本：长文案正是最需要复制出去的
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clickable { copyVideoCaption(context, caption) }
                ) {
                    Icon(
                        imageVector = Icons.Outlined.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = stringResource(R.string.sh_copy_caption),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 4.dp)
                    )
                }
            }
        }
    }
}

/** 媒体类型中文标签 */
private fun videoMediaKindLabel(kind: VideoMediaKind): String = when (kind) {
    VideoMediaKind.VIDEO -> AppStrings.get(R.string.sh_media_video)
    VideoMediaKind.IMAGE -> AppStrings.get(R.string.sh_media_image)
    VideoMediaKind.AUDIO -> AppStrings.get(R.string.sh_media_audio)
}

/** 发布时间戳（秒）→ `yyyy-MM-dd`；为 0 或非法时返回空串（调用方据此不显示） */
private fun formatVideoDate(timestampSeconds: Long): String {
    if (timestampSeconds <= 0L) return ""
    return runCatching {
        SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(timestampSeconds * 1000L))
    }.getOrDefault("")
}

/**
 * 复制作品文案（复制的是**完整原文**，不是折叠后的显示文本 —— 长文案正是最需要复制出去的）。
 *
 * 走系统剪贴板 + 全局 Snackbar，与本应用其它「已复制」入口保持一致；Android 13 起系统自己会弹
 * 复制预览，这里仍给一句提示（系统提示可能被用户关掉）。
 */
private fun copyVideoCaption(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    runCatching {
        clipboard.setPrimaryClip(ClipData.newPlainText("yunx_video_caption", text))
        // 文案里可能带作品链接：告知后台剪贴板监听这是 App 自己写的，不自己提醒自己
        com.mustard.app.data.clipboard.ClipboardWatchService.markSelfCopy(text)
    }.onSuccess {
        SnackbarController.show(AppStrings.get(R.string.sh_caption_copied))
    }
}

/**
 * 点「预览」/点缩略图：把媒体转成预览条目交给全局预览页（[PreviewLauncher]）。
 *
 * ★ [group] 是**可左右翻页的一组**（图集传全部图片，视频/音频只传自己），[clicked] 是用户点的那个；
 *   `startIndex` 用**引用相等**在组内定位，即便组里有同 url 的重复项也不会翻错。
 * ★ [onDownloadMedia] 经预览页「下载」按钮回传当前页下标后再换回原始 [VideoMedia] ——
 *   于是预览页不必认识解析结果的数据模型（见 `PreviewRequest.onDownload`）。
 */
private fun openMediaPreview(
    result: VideoParseResult,
    group: List<VideoMedia>,
    clicked: VideoMedia,
    onDownloadMedia: (VideoMedia) -> Unit
) {
    // 先滤掉空直链：PreviewLauncher 内部还会再滤一次，两边滤的结果不一致就会把下标错位到别的图上
    val source = group.filter { it.url.isNotBlank() }
    if (source.isEmpty()) return
    val startIndex = source.indexOfFirst { it === clicked }
    PreviewLauncher.openMedia(
        items = source.map { it.toPreviewMedia(result.title) },
        startIndex = if (startIndex >= 0) startIndex else 0,
        title = result.title.ifBlank { clicked.fileName },
        onDownload = { index -> source.getOrNull(index)?.let(onDownloadMedia) }
    )
}

/** VideoMedia → PreviewMedia：类型映射 + 请求头 / HLS 透传（标题缺失时回退作品标题） */
private fun VideoMedia.toPreviewMedia(workTitle: String): PreviewMedia {
    // 动图（Live Photo）：预览直接播「会动的那一半」（动图资源），比只显示一张静图更贴合用户预期
    val playMotion = motionUrl.isNotBlank()
    return PreviewMedia(
        url = if (playMotion) motionUrl else url,
        kind = when {
            playMotion -> PreviewKind.VIDEO
            kind == VideoMediaKind.VIDEO -> PreviewKind.VIDEO
            kind == VideoMediaKind.IMAGE -> PreviewKind.IMAGE
            else -> PreviewKind.AUDIO
        },
        title = fileName.ifBlank { workTitle },
        headers = headers,
        isHls = isHls,
        // B站 DASH 分轨：把合并音轨一起交给预览页，由它用 MergingMediaSource 流式合并（预览也有声音）
        audioUrl = audioUrl,
        audioHeaders = audioHeaders
    )
}


/**
 * 结果页四组：图片 / 视频 / 音乐 / 文案。**空组整组隐藏**；
 * 三组媒体共用一套多选（长按进多选、多选态点击切换选中；非多选点击进预览）。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GroupedMediaContent(
    result: VideoParseResult,
    images: List<VideoMedia>,
    videos: List<VideoMedia>,
    audios: List<VideoMedia>,
    selectionMode: Boolean,
    selectedUrls: Set<String>,
    onPreview: (VideoMedia) -> Unit,
    onToggleSelect: (VideoMedia) -> Unit,
    onEnterSelection: (VideoMedia) -> Unit,
    onDownloadMedia: (VideoMedia) -> Unit,
    modifier: Modifier = Modifier
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 140.dp),
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) { VideoMetaBlock(result) }

        if (images.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }, key = "hdr_images") {
                MediaSectionHeader(stringResource(R.string.sh_section_images), images.size)
            }
            itemsIndexed(images, key = { _, m -> m.url }) { i, media ->
                MediaTile(
                    media = media,
                    badge = "${i + 1}/${images.size}",
                    selectionMode = selectionMode,
                    selected = media.url in selectedUrls,
                    onClick = { if (selectionMode) onToggleSelect(media) else onPreview(media) },
                    onLongClick = { if (!selectionMode) onEnterSelection(media) },
                    onDownload = { onDownloadMedia(media) }
                )
            }
        }

        if (videos.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }, key = "hdr_videos") {
                MediaSectionHeader(stringResource(R.string.sh_section_videos), videos.size)
            }
            itemsIndexed(videos, key = { _, m -> m.url }) { i, media ->
                MediaTile(
                    media = media,
                    badge = media.quality.ifBlank { "${i + 1}/${videos.size}" },
                    selectionMode = selectionMode,
                    selected = media.url in selectedUrls,
                    onClick = { if (selectionMode) onToggleSelect(media) else onPreview(media) },
                    onLongClick = { if (!selectionMode) onEnterSelection(media) },
                    onDownload = { onDownloadMedia(media) }
                )
            }
        }

        if (audios.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }, key = "hdr_audios") {
                MediaSectionHeader(stringResource(R.string.sh_section_audios), audios.size)
            }
            itemsIndexed(audios, key = { _, m -> m.url }) { i, media ->
                MediaTile(
                    media = media,
                    badge = media.quality.ifBlank { "${i + 1}/${audios.size}" },
                    selectionMode = selectionMode,
                    selected = media.url in selectedUrls,
                    onClick = { if (selectionMode) onToggleSelect(media) else onPreview(media) },
                    onLongClick = { if (!selectionMode) onEnterSelection(media) },
                    onDownload = { onDownloadMedia(media) }
                )
            }
        }

    }
}

/** 分组标题：图片(2) */
@Composable
private fun MediaSectionHeader(title: String, count: Int) {
    Text(
        text = "$title ($count)",
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 8.dp, start = 2.dp, bottom = 2.dp)
    )
}

/**
 * 媒体格子：图片直接用自身当缩略图，视频/音乐用解析器给的封面，
 * 没封面显示类型占位图标（不再退化成纯文字行）。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaTile(
    media: VideoMedia,
    badge: String,
    selectionMode: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onDownload: () -> Unit
) {
    val context = LocalContext.current
    val thumbUrl = media.thumbnail.ifBlank {
        if (media.kind == VideoMediaKind.IMAGE) media.url else ""
    }
    val request = remember(context, thumbUrl, media.headers) {
        ImageRequest.Builder(context)
            .data(thumbUrl)
            .httpHeaders(previewNetworkHeaders(media.headers))
            .build()
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(MaterialTheme.shapes.medium)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Box {
            if (thumbUrl.isNotBlank()) {
                AsyncImage(
                    model = request,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop
                )
            } else {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (media.kind == VideoMediaKind.VIDEO) Icons.Filled.PlayArrow else Icons.Outlined.MusicNote,
                        contentDescription = null,
                        modifier = Modifier.size(34.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (media.kind == VideoMediaKind.VIDEO) {
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(34.dp),
                    tint = androidx.compose.ui.graphics.Color.White
                )
            }

            if (selected) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.28f))
                )
            }

            if (badge.isNotBlank()) {
                CellBadge(text = badge, modifier = Modifier.align(Alignment.TopStart).padding(6.dp))
            }

            if (selectionMode) {
                Checkbox(
                    checked = selected,
                    onCheckedChange = null,
                    modifier = Modifier.align(Alignment.TopEnd)
                )
            } else {
                IconButton(
                    onClick = onDownload,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(4.dp)
                        .size(32.dp)
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape)
                ) {
                    Icon(
                        Icons.Outlined.Download,
                        contentDescription = stringResource(R.string.sh_download),
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}
