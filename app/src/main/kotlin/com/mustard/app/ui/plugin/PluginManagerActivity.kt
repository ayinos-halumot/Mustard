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

package com.mustard.app.ui.plugin

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.mustard.app.plugin.PluginManifest
import com.mustard.app.plugin.PluginRepo
import com.mustard.app.plugin.PluginStore
import com.mustard.app.ui.theme.ComposeEmptyActivityTheme
import com.mustard.app.ui.theme.LocaleController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 插件管理页。
 *
 * 只做「壳」：安装 / 卸载 / 拉索引全部交给 [PluginStore] 与 [PluginRepo]，
 * 所有耗时操作都在 [Dispatchers.IO] 上跑，结果用 Snackbar 告知；失败不弹窗、不吞异常。
 *
 * 页面分两块：
 * - 已装插件：图标（包内 icon.png，缺失时首字母色块）+ 名称版本 + 类型 + 说明 + 卸载
 * - 来源库：index.json 地址的增删与展开，展开后可逐个安装
 */
class PluginManagerActivity : ComponentActivity() {

    /** 与应用内语言保持一致（资源在 attachBaseContext 里按用户选择解析） */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleController.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ComposeEmptyActivityTheme {
                PluginManagerScreen(onBack = { finish() })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PluginManagerScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    // 已装插件与来源列表：安装、卸载、增删来源之后统一重新取一次，保证界面和磁盘一致
    var installed by remember { mutableStateOf(PluginStore.all()) }
    var sources by remember { mutableStateOf(PluginRepo.sources(context)) }

    // 来源库的展开状态与每个来源已拉到的条目（没拉过就没有这个 key）
    var expanded by remember { mutableStateOf<Set<String>>(emptySet()) }
    var sourceEntries by remember { mutableStateOf<Map<String, List<PluginRepo.Entry>>>(emptyMap()) }
    var loadingSource by remember { mutableStateOf<String?>(null) }
    var installingEntry by remember { mutableStateOf<String?>(null) }

    // 从文件安装期间禁用按钮，避免连点重复解包
    var busy by remember { mutableStateOf(false) }

    // 弹窗状态：卸载确认 / 添加来源
    var pendingUninstall by remember { mutableStateOf<PluginManifest?>(null) }
    var showAddSource by remember { mutableStateOf(false) }
    var newSourceUrl by remember { mutableStateOf("") }

    // 兜底初始化：正常由 YunXApp.onCreate 完成，这里再跑一次是幂等的；
    // 随后刷新一次列表（Activity 可能在插件目录变化后被再次打开）
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { runCatching { PluginStore.init(context) } }
        installed = PluginStore.all()
        sources = PluginRepo.sources(context)
    }

    // 从文件安装：系统文件选择器 → 读字节 → PluginStore.install（解包、校验、原子替换都在那边）
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("无法读取所选文件")
                    PluginStore.install(bytes).getOrThrow()
                }
            }
            busy = false
            result.onSuccess { manifest ->
                installed = PluginStore.all()
                snackbar.showSnackbar("已安装「${manifest.name}」v${manifest.version}")
            }.onFailure { e ->
                snackbar.showSnackbar("安装失败：${e.message ?: "未知错误"}")
            }
        }
    }

    // 卸载：删目录后立刻刷新列表（插件设置与登录态不动，见 PluginStore.uninstall）
    val uninstall: (PluginManifest) -> Unit = { manifest ->
        scope.launch {
            val ok = withContext(Dispatchers.IO) { PluginStore.uninstall(manifest.id) }
            installed = PluginStore.all()
            snackbar.showSnackbar(
                if (ok) "已卸载「${manifest.name}」" else "卸载「${manifest.name}」失败：无法删除插件目录"
            )
        }
    }

    // 拉某个来源的 index.json：成功才展开，失败只提示，不把半截列表留在界面上
    val fetchSource: (String) -> Unit = { url ->
        scope.launch {
            loadingSource = url
            val result = withContext(Dispatchers.IO) { PluginRepo.fetchIndex(url) }
            loadingSource = null
            result.onSuccess { list ->
                sourceEntries = sourceEntries + (url to list)
                expanded = expanded + url
                if (list.isEmpty()) snackbar.showSnackbar("该来源没有可用插件")
            }.onFailure { e ->
                snackbar.showSnackbar("拉取来源失败：${e.message ?: "未知错误"}")
            }
        }
    }

    // 删除来源：只动 SharedPreferences 里的地址列表，已装插件不受影响
    val removeSource: (String) -> Unit = { url ->
        scope.launch {
            withContext(Dispatchers.IO) { PluginRepo.removeSource(context, url) }
            sources = PluginRepo.sources(context)
            expanded = expanded - url
            sourceEntries = sourceEntries - url
            snackbar.showSnackbar("已删除来源")
        }
    }

    // 从来源安装：PluginRepo 会下载、校验 sha256、失败换镜像，最后交给 PluginStore 解包
    val installEntry: (PluginRepo.Entry) -> Unit = { entry ->
        scope.launch {
            installingEntry = entry.id
            val result = withContext(Dispatchers.IO) { PluginRepo.install(entry) }
            installingEntry = null
            result.onSuccess { manifest ->
                installed = PluginStore.all()
                // 索引缓存与安装包哈希对不上时 PluginRepo 会留一句提示，比「已安装」更该让用户看到
                val warning = PluginRepo.lastWarning
                snackbar.showSnackbar(
                    if (warning.isBlank()) {
                        "已安装「${manifest.name}」v${manifest.version}"
                    } else {
                        warning
                    }
                )
            }.onFailure { e ->
                snackbar.showSnackbar("安装失败：${e.message ?: "未知错误"}")
            }
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Text(text = "插件", style = MaterialTheme.typography.titleLarge)
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回"
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        snackbarHost = { SnackbarHost(snackbar) }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // ---------- 顶部操作 ----------
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    FilledTonalButton(
                        onClick = {
                            filePicker.launch(
                                arrayOf("application/zip", "application/octet-stream", "*/*")
                            )
                        },
                        enabled = !busy,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Add,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = "从文件安装")
                    }
                    OutlinedButton(
                        onClick = {
                            newSourceUrl = ""
                            showAddSource = true
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Cloud,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = "添加来源")
                    }
                }
            }

            // ---------- 已装插件 ----------
            item {
                SectionHint(text = "已装插件")
            }
            if (installed.isEmpty()) {
                item {
                    EmptyCard(text = "还没有安装任何插件。点上面的「从文件安装」，或者从下面的来源库里挑一个。")
                }
            } else {
                items(installed, key = { it.id }) { manifest ->
                    InstalledPluginRow(
                        manifest = manifest,
                        onUninstall = { pendingUninstall = it }
                    )
                }
            }

            // ---------- 来源库 ----------
            item {
                Spacer(modifier = Modifier.height(8.dp))
                SectionHint(text = "来源库")
            }
            if (sources.isEmpty()) {
                item {
                    EmptyCard(text = "还没有来源，先添加一个 index.json 地址。")
                }
            } else {
                items(sources, key = { "source:$it" }) { url ->
                    SourceCard(
                        url = url,
                        expanded = expanded.contains(url),
                        loading = loadingSource == url,
                        entries = sourceEntries[url],
                        installingId = installingEntry,
                        onToggle = {
                            if (expanded.contains(url)) {
                                expanded = expanded - url
                            } else {
                                val cached = sourceEntries[url]
                                if (cached != null) {
                                    expanded = expanded + url
                                } else {
                                    fetchSource(url)
                                }
                            }
                        },
                        onRemove = { removeSource(url) },
                        onInstall = { entry -> installEntry(entry) }
                    )
                }
            }
        }
    }

    // ---------- 卸载确认 ----------
    val uninstallTarget = pendingUninstall
    if (uninstallTarget != null) {
        AlertDialog(
            onDismissRequest = { pendingUninstall = null },
            title = { Text(text = "卸载插件") },
            text = {
                Text(
                    text = "确定卸载「${uninstallTarget.name}」？" +
                        "该插件的本地文件会被删除，插件的设置与登录态保留。"
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingUninstall = null
                        uninstall(uninstallTarget)
                    }
                ) {
                    Text(text = "卸载")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingUninstall = null }) {
                    Text(text = "取消")
                }
            }
        )
    }

    // ---------- 添加来源 ----------
    if (showAddSource) {
        AlertDialog(
            onDismissRequest = { showAddSource = false },
            title = { Text(text = "添加来源") },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "填写插件库的 index.json 地址，之后可以在来源库里浏览并安装插件。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedTextField(
                        value = newSourceUrl,
                        onValueChange = { newSourceUrl = it },
                        singleLine = true,
                        label = { Text(text = "index.json 地址") },
                        placeholder = { Text(text = "https://…/index.json") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val url = newSourceUrl.trim()
                        showAddSource = false
                        if (url.isBlank()) {
                            scope.launch { snackbar.showSnackbar("地址不能为空") }
                        } else {
                            scope.launch {
                                withContext(Dispatchers.IO) { PluginRepo.addSource(context, url) }
                                sources = PluginRepo.sources(context)
                                snackbar.showSnackbar("已添加来源")
                            }
                        }
                    }
                ) {
                    Text(text = "添加")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddSource = false }) {
                    Text(text = "取消")
                }
            }
        )
    }
}

// ---------------- 列表行 ----------------

/** 已装插件一行：图标 + 名称版本 + 类型 + 说明 + 卸载按钮 */
@Composable
private fun InstalledPluginRow(
    manifest: PluginManifest,
    onUninstall: (PluginManifest) -> Unit
) {
    // 图标是包内文件；换版本后路径不变、内容会变，所以缓存键带上 version
    val iconFile = remember(manifest.id, manifest.version) { PluginStore.iconOf(manifest.id) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            PluginIcon(file = iconFile, label = manifest.name)
            Spacer(modifier = Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = manifest.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "v${manifest.version}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = pluginTypeLabel(manifest.type),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                if (manifest.description.isNotBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = manifest.description,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            IconButton(onClick = { onUninstall(manifest) }) {
                Icon(
                    imageVector = Icons.Outlined.Delete,
                    contentDescription = "卸载",
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

/** 来源卡片：地址 + 查看/收起 + 删除；展开后逐个列出条目 */
@Composable
private fun SourceCard(
    url: String,
    expanded: Boolean,
    loading: Boolean,
    entries: List<PluginRepo.Entry>?,
    installingId: String?,
    onToggle: () -> Unit,
    onRemove: () -> Unit,
    onInstall: (PluginRepo.Entry) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = url,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (loading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp
                    )
                } else {
                    TextButton(onClick = onToggle) {
                        Text(text = if (expanded) "收起" else "查看")
                    }
                }
                IconButton(onClick = onRemove) {
                    Icon(
                        imageVector = Icons.Outlined.Delete,
                        contentDescription = "删除来源",
                        tint = MaterialTheme.colorScheme.error
                    )
                }
            }
            if (expanded && entries != null) {
                if (entries.isEmpty()) {
                    Text(
                        text = "该来源没有插件",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 4.dp, horizontal = 4.dp)
                    )
                } else {
                    entries.forEach { entry ->
                        EntryRow(
                            entry = entry,
                            installing = installingId == entry.id,
                            onInstall = { onInstall(entry) }
                        )
                    }
                }
            }
        }
    }
}

/** 来源里的一个条目：图标 + 名称版本 + 说明 + 安装按钮 */
@Composable
private fun EntryRow(
    entry: PluginRepo.Entry,
    installing: Boolean,
    onInstall: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        PluginIcon(file = null, label = entry.name, size = 36.dp)
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "v${entry.version}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (entry.desc.isNotBlank()) {
                Text(
                    text = entry.desc,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        if (installing) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp
            )
        } else {
            OutlinedButton(onClick = onInstall) {
                Text(text = "安装")
            }
        }
    }
}

/** 插件图标：包内 icon.png（Coil 直接吃 File），没有就退回首字母色块 */
@Composable
private fun PluginIcon(
    file: File?,
    label: String,
    size: Dp = 44.dp
) {
    val shape = RoundedCornerShape(12.dp)
    if (file != null) {
        AsyncImage(
            model = file,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(size)
                .clip(shape)
        )
    } else {
        Box(
            modifier = Modifier
                .size(size)
                .clip(shape)
                .background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label.trim().take(1).ifEmpty { "?" }.uppercase(),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
        }
    }
}

@Composable
private fun SectionHint(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 4.dp)
    )
}

@Composable
private fun EmptyCard(text: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(16.dp)
        )
    }
}

/** 插件类型的中文名；未知类型原样显示，方便发现清单写错 */
private fun pluginTypeLabel(type: String): String = when (type) {
    PluginManifest.TYPE_MEDIA -> "媒体解析"
    PluginManifest.TYPE_DRIVE -> "网盘"
    else -> type
}
