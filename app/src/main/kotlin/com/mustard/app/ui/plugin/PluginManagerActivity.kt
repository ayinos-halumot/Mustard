package com.mustard.app.ui.plugin

import com.mustard.app.plugin.PluginAccounts
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ExitToApp
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material3.RadioButton
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mustard.app.plugin.PluginManifest
import com.mustard.app.plugin.PluginRepo
import com.mustard.app.plugin.PluginSource
import com.mustard.app.plugin.PluginSources
import com.mustard.app.plugin.PluginStore
import com.mustard.app.ui.theme.ComposeEmptyActivityTheme
import com.mustard.app.ui.theme.LocaleController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 插件管理：三个页面
 * 1. 主页：已装插件列表 + 「来源库」入口 + 「从文件安装」
 * 2. 来源库：卡片列表（数量徽章 / 开关 / ⋮ 操作表），可添加、编辑、删除、刷新
 * 3. 来源详情：库内插件，可安装 / 更新
 */
class PluginManagerActivity : ComponentActivity() {

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(LocaleController.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ComposeEmptyActivityTheme {
                PluginManagerScreen(onClose = { finish() })
            }
        }
    }
}

private enum class Route { MAIN, SOURCES }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginManagerScreen(onClose: () -> Unit, embedded: Boolean = false) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val toast: (String) -> Unit = { msg -> scope.launch { snackbar.showSnackbar(msg) } }

    var route by remember { mutableStateOf(Route.MAIN) }
    var detailUrl by remember { mutableStateOf<String?>(null) }
    // 返回手势：二级页先退回插件主页（嵌入式时否则会直接退出到桌面）
    androidx.activity.compose.BackHandler(enabled = embedded && (route == Route.SOURCES || detailUrl != null)) {
        if (detailUrl != null) detailUrl = null else route = Route.MAIN
    }

    var installed by remember { mutableStateOf(PluginStore.all()) }
    var sources by remember { mutableStateOf(PluginSources.all(context)) }
    var busy by remember { mutableStateOf(false) }
    var showAdd by remember { mutableStateOf(false) }
    var showEdit by remember { mutableStateOf<PluginSource?>(null) }
    var confirmUninstall by remember { mutableStateOf<PluginManifest?>(null) }
    var sheetTarget by remember { mutableStateOf<PluginSource?>(null) }

    // 库内插件（进入某来源时加载）
    var entries by remember { mutableStateOf<List<PluginRepo.Entry>>(emptyList()) }
    var detailLoading by remember { mutableStateOf(false) }
    var installedVersion by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    // 从登录页返回后要让账号列表重新读一次（否则登录成功但卡片还显示「登录」）
    var refreshKey by remember { mutableStateOf(0) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                // 直接读一次（不调用后面才声明的 refreshInstalled，避免局部函数先用后声明）
                val list = PluginStore.all()
                installed = list
                installedVersion = list.associate { it.id to it.version }
                refreshKey++
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }



    fun refreshInstalled() {
        installed = PluginStore.all()
        installedVersion = installed.associate { it.id to it.version }
    }

    LaunchedEffect(Unit) {
        runCatching { PluginStore.init(context) }
        refreshInstalled()
        sources = PluginSources.all(context)
    }

    fun loadSource(url: String, silent: Boolean = false) {
        detailLoading = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { PluginRepo.fetchIndex(url) }
            detailLoading = false
            result.onSuccess { list ->
                entries = list
                PluginSources.touch(context, url, list.size)
                sources = PluginSources.all(context)
            }.onFailure {
                if (!silent) toast("拉取失败：${it.message}")
            }
        }
    }

    LaunchedEffect(detailUrl) {
        val url = detailUrl ?: return@LaunchedEffect
        loadSource(url)
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            val bytes = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
            }
            if (bytes == null) {
                busy = false
                toast("读取文件失败")
                return@launch
            }
            val r = withContext(Dispatchers.IO) { PluginStore.install(bytes) }
            busy = false
            r.onSuccess { toast("已安装：${it.name} v${it.version}") }
                .onFailure { toast("安装失败：${it.message}") }
            refreshInstalled()
        }
    }

    val title = when {
        detailUrl != null -> titleOf(detailUrl!!, sources)
        route == Route.SOURCES -> "来源库"
        else -> "插件"
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            if (!embedded) TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = {
                        when {
                            detailUrl != null -> detailUrl = null
                            route == Route.SOURCES -> route = Route.MAIN
                            else -> onClose()
                        }
                    }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回") }
                },
                actions = {
                    if (route == Route.SOURCES && detailUrl == null) {
                        IconButton(onClick = {
                            scope.launch {
                                var n = 0
                                sources.filter { it.enabled }.forEach { s ->
                                    val r = withContext(Dispatchers.IO) { PluginRepo.fetchIndex(s.url) }
                                    r.onSuccess {
                                        PluginSources.touch(context, s.url, it.size)
                                        n++
                                    }
                                }
                                sources = PluginSources.all(context)
                                toast(if (n > 0) "已刷新 $n 个来源库" else "没有可刷新的来源库")
                            }
                        }) { Icon(Icons.Filled.Refresh, contentDescription = "刷新") }
                        IconButton(onClick = { showAdd = true }) {
                            Icon(Icons.Filled.Add, contentDescription = "添加来源库")
                        }
                    }
                }
            )
        }
    ) { padding ->
        val contentModifier = if (embedded) Modifier.fillMaxSize() else Modifier.fillMaxSize().padding(padding)
        Column(contentModifier) {
            // 嵌入式时没有自带顶栏：二级页（来源库 / 某来源详情）在这里补一行返回
            if (embedded && (route == Route.SOURCES || detailUrl != null)) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 4.dp, top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = {
                        if (detailUrl != null) detailUrl = null else route = Route.MAIN
                    }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回") }
                    Text(title, style = MaterialTheme.typography.titleMedium)
                }
            }
            when {
                detailUrl != null -> SourceDetail(
                    url = detailUrl!!,
                    entries = entries,
                    loading = detailLoading,
                    installedVersion = installedVersion,
                    onInstall = { entry ->
                        scope.launch {
                            busy = true
                            val r = withContext(Dispatchers.IO) { PluginRepo.install(entry) }
                            busy = false
                            r.onSuccess {
                                val warn = PluginRepo.lastWarning
                                toast(
                                    "已安装：${it.name} v${it.version}" + if (warn.isNotBlank()) "（$warn）" else ""
                                )
                                refreshInstalled()
                            }.onFailure { toast("安装失败：${it.message}") }
                        }
                    }
                )

                route == Route.SOURCES -> SourceList(
                    sources = sources,
                    onToggle = { s, on ->
                        PluginSources.setEnabled(context, s.url, on)
                        sources = PluginSources.all(context)
                    },
                    onMenu = { sheetTarget = it },
                    onOpen = { detailUrl = it.url },
                    onEmpty = { showAdd = true }
                )

                else -> InstalledList(
                    refreshKey = refreshKey,
                    plugins = installed,
                    busy = busy,
                    onInstallFile = { picker.launch(arrayOf("*/*")) },
                    onOpenSources = { route = Route.SOURCES },
                    onUninstall = { confirmUninstall = it }
                )
            }
        }
    }

    // ---- 添加来源库 ----
    if (showAdd) {
        SourceDialog(
            title = "添加来源库",
            initialName = "",
            initialUrl = "https://",
            onDismiss = { showAdd = false },
            onConfirm = { name, url ->
                PluginSources.add(context, url, name)
                sources = PluginSources.all(context)
                showAdd = false
                toast("已添加来源库")
            }
        )
    }

    // ---- 编辑来源库 ----
    showEdit?.let { target ->
        SourceDialog(
            title = "编辑来源库",
            initialName = target.name,
            initialUrl = target.url,
            onDismiss = { showEdit = null },
            onConfirm = { name, url ->
                PluginSources.remove(context, target.url)
                PluginSources.add(context, url, name)
                sources = PluginSources.all(context)
                showEdit = null
                toast("已保存")
            }
        )
    }

    // ---- 卸载确认 ----
    confirmUninstall?.let { p ->
        AlertDialog(
            onDismissRequest = { confirmUninstall = null },
            title = { Text("卸载插件") },
            text = { Text("确定卸载「${p.name}」？插件设置与登录态会一起删除。") },
            confirmButton = {
                TextButton(onClick = {
                    PluginStore.uninstall(p.id)
                    confirmUninstall = null
                    refreshInstalled()
                    scope.launch { toast("已卸载：${p.name}") }
                }) { Text("卸载") }
            },
            dismissButton = { TextButton(onClick = { confirmUninstall = null }) { Text("取消") } }
        )
    }

    // ---- 来源库操作表 ----
    sheetTarget?.let { target ->
        ModalBottomSheet(onDismissRequest = { sheetTarget = null }) {
            Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
                Text(
                    target.title(),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
                )
                OperationRow("浏览", Icons.Filled.Check) {
                    sheetTarget = null
                    detailUrl = target.url
                }
                OperationRow("编辑来源库", Icons.Filled.Edit) {
                    sheetTarget = null
                    showEdit = target
                }
                OperationRow("删除来源库", Icons.Filled.Delete) {
                    sheetTarget = null
                    PluginSources.remove(context, target.url)
                    sources = PluginSources.all(context)
                    scope.launch { toast("已删除来源库") }
                }
            }
        }
    }
}

private fun titleOf(url: String, sources: List<PluginSource>): String =
    sources.firstOrNull { it.url == url }?.title() ?: url.substringAfter("//").substringBefore("/")

// ---------------- 主页：已装插件 ----------------

@Composable
private fun InstalledList(
    refreshKey: Int,
    plugins: List<PluginManifest>,
    busy: Boolean,
    onInstallFile: () -> Unit,
    onOpenSources: () -> Unit,
    onUninstall: (PluginManifest) -> Unit
) {
    val context = LocalContext.current
    var expandedId by remember { mutableStateOf<String?>(null) }

    LazyColumn(Modifier.fillMaxSize()) {
        item {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(onClick = onInstallFile, modifier = Modifier.weight(1f), enabled = !busy) {
                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(6.dp))
                Text("从文件安装")
            }
            FilledTonalButton(onClick = onOpenSources, modifier = Modifier.weight(1f)) {
                Text("来源库")
            }
        }
        }
        if (busy) {
            item {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(8.dp))
                    Text("处理中…", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (plugins.isEmpty()) {
            item {
                Text(
                    "还没有插件。点「来源库」挑一个，或从文件安装。",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(16.dp)
                )
            }
        }
        items(plugins, key = { it.id }) { p ->
                @Suppress("UNUSED_EXPRESSION")
                refreshKey
                val accounts = PluginAccounts.accounts(context, p.id)
                val active = PluginAccounts.activeId(context, p.id)
                val expanded = expandedId == p.id
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)
                ) {
                    Column {
                        // 主行：图标 + 名称/版本 + 右侧图标按钮
                        Row(
                            Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            PluginIcon(p)
                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                Text(p.name, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "v" + p.version,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        "  ·  " + if (p.type == PluginManifest.TYPE_DRIVE) "网盘" else "解析",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            // 登录 / 注销（互斥显示）
                            // ★ 没有原版登录页、plugin.json 里也没声明 login 的插件（微信 / 微博）不给登录入口：
                            //   点开只会落到一个没有地址的通用 WebView，等于假入口。
                            if (accounts.isEmpty()) {
                                if (com.mustard.app.plugin.PluginLoginHostActivity.hasLogin(p)) {
                                    IconButton(onClick = { startLogin(context, p) }) {
                                        Icon(Icons.Filled.AccountCircle, contentDescription = "登录")
                                    }
                                }
                            } else {
                                IconButton(onClick = { PluginAccounts.clear(context, p.id) }) {
                                    Icon(Icons.Filled.ExitToApp, contentDescription = "注销")
                                }
                            }
                            // 插件设置（有才显示）
                            if (p.settings.isNotEmpty()) {
                                IconButton(onClick = { }) {
                                    Icon(Icons.Filled.Settings, contentDescription = "插件设置")
                                }
                            }
                            // 更多账号 / 展开
                            if (accounts.isNotEmpty()) {
                                IconButton(onClick = { expandedId = if (expanded) null else p.id }) {
                                    Icon(
                                        if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                        contentDescription = "账号列表"
                                    )
                                }
                            }
                            IconButton(onClick = { onUninstall(p) }) {
                                Icon(Icons.Filled.Delete, contentDescription = "卸载")
                            }
                        }

                        // 展开：多账号列表（切换 / 删除 / 添加）
                        if (expanded && accounts.isNotEmpty()) {
                            HorizontalDivider()
                            accounts.forEach { acc ->
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(
                                        selected = acc.id == active,
                                        onClick = { PluginAccounts.setActive(context, p.id, acc.id); expandedId = null }
                                    )
                                    Text(
                                        acc.label,
                                        style = MaterialTheme.typography.bodyMedium,
                                        modifier = Modifier.weight(1f)
                                    )
                                    IconButton(onClick = { PluginAccounts.remove(context, p.id, acc.id) }) {
                                        Icon(Icons.Filled.Delete, contentDescription = "删除账号")
                                    }
                                }
                            }
                            TextButton(
                                onClick = { startLogin(context, p) },
                                modifier = Modifier.padding(start = 8.dp, bottom = 4.dp)
                            ) { Text("添加账号") }
                        }
                    }
                }
            }
        }
    }

/**
 * 打开插件登录页（新登录 = 新增一个账号）。
 *
 * 走 [com.mustard.app.plugin.PluginLoginHostActivity]：夸克/迅雷/B站/小红书这四个**复用原版登录页**，
 * 其它插件由它转发给通用 WebView 兜底（见该类的分发规则）。
 */
private fun startLogin(context: android.content.Context, p: PluginManifest) {
    runCatching {
        context.startActivity(
            android.content.Intent(context, com.mustard.app.plugin.PluginLoginHostActivity::class.java)
                .putExtra(com.mustard.app.plugin.PluginLoginHostActivity.EXTRA_PLUGIN_ID, p.id)
        )
    }
}

@Composable
private fun PluginIcon(p: PluginManifest) {
    val file: File? = PluginStore.iconOf(p.id)
    androidx.compose.foundation.layout.Box(
        modifier = Modifier
            .size(44.dp)
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
            .then(
                if (file == null) Modifier.background(MaterialTheme.colorScheme.primaryContainer) else Modifier
            ),
        contentAlignment = Alignment.Center
    ) {
        if (file != null) {
            coil3.compose.AsyncImage(
                model = file,
                contentDescription = null,
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Text(p.name.take(1), style = MaterialTheme.typography.titleMedium)
        }
    }
}

// ---------------- 来源库列表 ----------------

@Composable
private fun SourceList(
    sources: List<PluginSource>,
    onToggle: (PluginSource, Boolean) -> Unit,
    onMenu: (PluginSource) -> Unit,
    onOpen: (PluginSource) -> Unit,
    onEmpty: () -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        if (sources.isEmpty()) {
            Text(
                "还没有来源库。点右上角 + 添加一个 index.json 地址。",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(16.dp)
            )
            TextButton(onClick = onEmpty) { Text("添加来源库") }
            return@Column
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(sources, key = { it.url }) { s ->
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Filled.Menu,
                            contentDescription = "拖动排序（暂未启用）",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Column(
                            Modifier
                                .weight(1f)
                                .padding(start = 8.dp)
                                .clickable { onOpen(s) }
                        ) {
                            Text(s.title(), style = MaterialTheme.typography.titleSmall, maxLines = 1)
                            Text(
                                s.url.substringAfter("//").substringBefore("/"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                            Text(
                                if (s.lastCheckAt > 0) "上次检查：" + fmtTime(s.lastCheckAt) else "尚未检查",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (s.count > 0) {
                            Text(
                                "${s.count}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp)
                            )
                        }
                        Switch(checked = s.enabled, onCheckedChange = { onToggle(s, it) })
                        IconButton(onClick = { onMenu(s) }) {
                            Icon(Icons.Filled.MoreVert, contentDescription = "更多")
                        }
                    }
                }
            }
        }
    }
}


// ---------------- 弹窗与小组件 ----------------

@Composable
private fun SourceDialog(
    title: String,
    initialName: String,
    initialUrl: String,
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit
) {
    var name by remember { mutableStateOf(initialName) }
    var url by remember { mutableStateOf(initialUrl) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称（可空，自动取域名）") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("index.json 地址") },
                    singleLine = true,
                    placeholder = { Text("https://…/dist/index.json") }
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val u = url.trim()
                if (u.startsWith("http")) onConfirm(name.trim(), u)
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
private fun OperationRow(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        leadingContent = { Icon(icon, contentDescription = null) },
        headlineContent = { Text(label) },
        modifier = Modifier.clickable(onClick = onClick)
    )
}

private fun fmtTime(ts: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ts))

// ---------------- 来源详情 ----------------

@Composable
private fun SourceDetail(
    url: String,
    entries: List<PluginRepo.Entry>,
    loading: Boolean,
    installedVersion: Map<String, Int>,
    onInstall: (PluginRepo.Entry) -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        if (loading) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.size(8.dp))
                Text("读取中…", style = MaterialTheme.typography.bodySmall)
            }
        }
        if (!loading && entries.isEmpty()) {
            Text("这个来源库里还没有插件。", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(16.dp))
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(entries, key = { it.id }) { e ->
                val installed = installedVersion[e.id]
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)
                ) {
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        headlineContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(e.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Spacer(Modifier.size(8.dp))
                                Text(
                                    "v" + e.version,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        },
                        supportingContent = {
                            if (e.desc.isNotBlank()) {
                                Text(e.desc, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        },
                        trailingContent = {
                            when {
                                installed == null -> FilledTonalButton(onClick = { onInstall(e) }) { Text("添加") }
                                installed >= e.version -> Icon(
                                    Icons.Filled.Check,
                                    contentDescription = "已安装",
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                else -> FilledTonalButton(onClick = { onInstall(e) }) { Text("更新") }
                            }
                        }
                    )
                }
            }
        }
    }
}
