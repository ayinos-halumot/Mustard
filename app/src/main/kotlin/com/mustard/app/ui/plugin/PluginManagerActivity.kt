package com.mustard.app.ui.plugin

import com.mustard.app.plugin.PluginAccounts
import com.mustard.app.plugin.PluginVersion
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExitToApp
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.RadioButton
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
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
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mustard.app.plugin.PluginCallLog
import com.mustard.app.plugin.PluginDevSettings
import com.mustard.app.plugin.PluginHostContract
import com.mustard.app.plugin.PluginManifest
import com.mustard.app.plugin.PluginRepo
import com.mustard.app.plugin.PluginRuntime
import com.mustard.app.plugin.PluginSource
import com.mustard.app.plugin.PluginSources
import com.mustard.app.plugin.PluginStore
import com.mustard.app.ui.theme.ComposeEmptyActivityTheme
import com.mustard.app.ui.theme.LocaleController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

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

/** 从文件选中、等待用户确认安装的测试版插件；[bytes] 保留原包，确认后直接安装而无需重新选文件 */
private data class PendingDevInstall(val manifest: PluginManifest, val bytes: ByteArray)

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

    var installed by remember { mutableStateOf(PluginStore.allOrdered(context)) }
    var sources by remember { mutableStateOf(PluginSources.all(context)) }
    var busy by remember { mutableStateOf(false) }
    var showAdd by remember { mutableStateOf(false) }
    var showEdit by remember { mutableStateOf<PluginSource?>(null) }
    var confirmUninstall by remember { mutableStateOf<PluginManifest?>(null) }
    var pendingDevInstall by remember { mutableStateOf<PendingDevInstall?>(null) }
    var sheetTarget by remember { mutableStateOf<PluginSource?>(null) }
    // 正在编辑设置项的插件（null = 关闭）
    var settingsTarget by remember { mutableStateOf<PluginManifest?>(null) }
    // 正在「检查更新 / 更新安装」的插件 id：卡片按钮据此转圈并禁用，避免连点
    var checkingId by remember { mutableStateOf<String?>(null) }
    /**
     * 进页面自动检查出来的「有新版」的插件：pluginId → 检查结果。
     * 卡片据此把 ⟳ 换成 ↑（主色），点一下才真正安装 —— 检查是静默的，不弹提示。
     */
    var pendingUpdates by remember { mutableStateOf<Map<String, PluginRepo.UpdateCheck>>(emptyMap()) }

    // 库内插件（进入某来源时加载）
    var entries by remember { mutableStateOf<List<PluginRepo.Entry>>(emptyList()) }
    var detailLoading by remember { mutableStateOf(false) }
    // 版本是语义化字符串（`1.11.0`）；比较统一走 PluginVersion.compare
    var installedVersion by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    // 从登录页返回后要让账号列表重新读一次（否则登录成功但卡片还显示「登录」）
    var refreshKey by remember { mutableStateOf(0) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                // 直接读一次（不调用后面才声明的 refreshInstalled，避免局部函数先用后声明）
                val list = PluginStore.allOrdered(context)
                installed = list
                installedVersion = list.associate { it.id to it.version }
                refreshKey++
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }



    fun refreshInstalled() {
        // 按用户拖拽过的顺序取：没排过的新插件会自动追加到末尾
        installed = PluginStore.allOrdered(context)
        installedVersion = installed.associate { it.id to it.version }
    }

    /**
     * 安装自动检查/来源库检查发现的新版（卡片上的 ↑）。
     *
     * 跟 [checkUpdateFor] 的区别：这里**不再查一次** —— 版本信息在 [pendingUpdates] 里已经有了，
     * 直接按记录下来的来源 [PluginRepo.UpdateCheck.sourceUrl] 下载安装（来源决定能不能用插件自带登录页）。
     */
    fun installPending(p: PluginManifest) {
        val found = pendingUpdates[p.id] ?: return
        val entry = found.entry ?: return
        if (checkingId != null) return
        checkingId = p.id
        scope.launch {
            val src = found.sourceUrl.ifBlank { PluginRepo.DEFAULT_INDEX }
            val r = withContext(Dispatchers.IO) { PluginRepo.install(entry, src) }
            checkingId = null
            r.onSuccess { mf ->
                // 装完就从「有新版」里摘掉，图标回到 ⟳
                pendingUpdates = pendingUpdates - p.id
                val warn = PluginRepo.lastWarning
                toast("已更新到 v${mf.version}" + if (warn.isNotBlank()) "（$warn）" else "")
            }.onFailure { toast("更新失败：${it.message}") }
            refreshInstalled()
        }
    }

    /**
     * 来源库卡片的「检查并更新」：只查这一个来源（索引只拉一次），把有新版的全装上，
     * 最后用一句 Snackbar 汇总（更新 2 个，已是最新 18 个）。跟卡片上的单插件操作不同，这个入口是**批量**的。
     */
    fun checkAndUpdateSource(src: PluginSource) {
        if (busy) return
        busy = true
        scope.launch {
            val r = withContext(Dispatchers.IO) { PluginRepo.checkUpdatesBulk(context, onlySource = src.url) }
            val bulk = r.getOrNull()
            if (bulk == null) {
                busy = false
                toast("检查失败：${r.exceptionOrNull()?.message}")
                return@launch
            }
            if (bulk.compared == 0) {
                busy = false
                toast("这个来源库里没有已安装的插件")
                return@launch
            }
            var updated = 0
            var failed = 0
            bulk.updates.forEach { (id, found) ->
                val entry = found.entry ?: return@forEach
                val one = withContext(Dispatchers.IO) {
                    PluginRepo.install(entry, found.sourceUrl.ifBlank { src.url })
                }
                if (one.isSuccess) {
                    updated++
                    pendingUpdates = pendingUpdates - id
                } else {
                    failed++
                }
            }
            busy = false
            refreshInstalled()
            toast(updateSummaryText(updated, bulk.compared - bulk.updates.size, failed))
        }
    }

    /**
     * 检查更新（卡片右上的刷新按钮）：去来源库查这个 id 有没有新版本，有就顺手装。
     *
     * 状态机（[checkingId] 同时当锁用，整个「查 + 装」期间按钮转圈并禁用）：
     * 空闲 → 检查中 → `已是最新 vN` / `正在更新到 vM…` → `已更新到 vM`；任何一步失败 → `检查失败：…` / `更新失败：…`
     */
    fun checkUpdateFor(p: PluginManifest) {
        if (checkingId != null) return
        checkingId = p.id
        scope.launch {
            val r = withContext(Dispatchers.IO) { PluginRepo.checkUpdate(context, p.id) }
            r.onFailure {
                checkingId = null
                toast("检查失败：${it.message}")
            }.onSuccess { res ->
                val entry = res.entry
                if (entry == null) {
                    checkingId = null
                    toast("已是最新 v${res.installedVersion}")
                    return@onSuccess
                }
                toast("正在更新到 v${entry.version}…")
                // 装的时候带上「这个条目来自哪个 index.json」：插件来源决定能不能用自带登录页
                val src = res.sourceUrl.ifBlank { PluginRepo.DEFAULT_INDEX }
                val inst = withContext(Dispatchers.IO) { PluginRepo.install(entry, src) }
                checkingId = null
                inst.onSuccess { mf ->
                    val warn = PluginRepo.lastWarning
                    toast("已更新到 v${mf.version}" + if (warn.isNotBlank()) "（$warn）" else "")
                }.onFailure { toast("更新失败：${it.message}") }
                pendingUpdates = pendingUpdates - p.id
                refreshInstalled()
            }
        }
    }

    LaunchedEffect(Unit) {
        runCatching { PluginStore.init(context) }
        refreshInstalled()
        sources = PluginSources.all(context)
        // ★ 进插件页自动检查更新：6 小时内只跑一次（时间戳 plugin_update_check/lastAt），
        //   检查方式见 PluginRepo.checkUpdatesBulk —— **每个来源只拉一次索引**，不是每插件查一次。
        //   无新版 / 检查失败一律静默：图标不变、不弹提示。
        if (PluginRepo.updateCheckDue(context)) {
            val bulk = withContext(Dispatchers.IO) { PluginRepo.checkUpdatesBulk(context) }
            PluginRepo.markUpdateChecked(context)
            bulk.onSuccess { pendingUpdates = it.updates }
        }
    }

    fun loadSource(url: String, silent: Boolean = false) {
        detailLoading = true
        val includeDev = PluginDevSettings.isAcceptingDev(context)
        scope.launch {
            val result = withContext(Dispatchers.IO) { PluginRepo.fetchIndex(url, includeDev = includeDev) }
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

    /** 把已选中的 .mustard 字节交给 PluginStore 安装；测试版确认后也走这里 */
    fun installBytes(bytes: ByteArray) {
        scope.launch {
            busy = true
            val r = withContext(Dispatchers.IO) { PluginStore.install(bytes) }
            busy = false
            r.onSuccess { toast("已安装：${it.name} v${it.version}") }
                .onFailure { toast("安装失败：${it.message}") }
            refreshInstalled()
        }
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
            // 先只读清单判版本；解析不出来就停止，避免未知包绕过测试版确认
            val inspected = withContext(Dispatchers.IO) { PluginStore.inspect(bytes) }
            val manifest = inspected.getOrNull()
            if (manifest == null) {
                busy = false
                toast("安装失败：${inspected.exceptionOrNull()?.message ?: "读取插件清单失败"}")
                return@launch
            }
            if (PluginVersion.isDev(manifest.version) &&
                !PluginDevSettings.isAcceptingDev(context)
            ) {
                busy = false
                pendingDevInstall = PendingDevInstall(manifest, bytes)
                return@launch
            }
            busy = false
            installBytes(bytes)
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
                                val includeDev = PluginDevSettings.isAcceptingDev(context)
                                sources.filter { it.enabled }.forEach { s ->
                                    val r = withContext(Dispatchers.IO) {
                                        PluginRepo.fetchIndex(s.url, includeDev = includeDev)
                                    }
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
                            // 传入口来源：装完会记录「这个插件来自哪个库」，自带登录页只对官方库放开
                            val r = withContext(Dispatchers.IO) {
                                PluginRepo.install(entry, detailUrl ?: PluginRepo.DEFAULT_INDEX)
                            }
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
                    busy = busy,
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
                    checkingId = checkingId,
                    pendingUpdates = pendingUpdates,
                    onInstallFile = { picker.launch(arrayOf("*/*")) },
                    onOpenSources = { route = Route.SOURCES },
                    onUninstall = { confirmUninstall = it },
                    onOpenSettings = { settingsTarget = it },
                    onCheckUpdate = { checkUpdateFor(it) },
                    onUpdateNow = { installPending(it) },
                    onToast = toast,
                    onOrderChanged = { ids ->
                        PluginStore.saveOrder(context, ids)
                        refreshInstalled()
                    }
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
                    PluginCallLog.forget(p.id)
                    confirmUninstall = null
                    refreshInstalled()
                    scope.launch { toast("已卸载：${p.name}") }
                }) { Text("卸载") }
            },
            dismissButton = { TextButton(onClick = { confirmUninstall = null }) { Text("取消") } }
        )
    }

    // ---- 从文件安装测试版前的确认（仅在开关关闭时弹出；确认按钮用 error 红色） ----
    pendingDevInstall?.let { pending ->
        AlertDialog(
            onDismissRequest = { pendingDevInstall = null },
            title = { Text("安装内测版插件") },
            text = { Text("是否安装内测版插件？可能会有未知风险") },
            confirmButton = {
                TextButton(onClick = {
                    val bytes = pending.bytes
                    pendingDevInstall = null
                    installBytes(bytes)
                }) {
                    Text("确认安装", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDevInstall = null }) { Text("取消") }
            }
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
                // 只查这一个来源（索引拉一次），有新版的全装上，结果一句话汇总
                OperationRow("检查并更新", Icons.Filled.ArrowUpward) {
                    sheetTarget = null
                    checkAndUpdateSource(target)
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

    // ---- 插件设置面板（仅当插件声明了 settings 才会被打开） ----
    settingsTarget?.let { target ->
        // 用列表里最新的那份清单，避免安装/更新后还拿着旧 settings
        val fresh = installed.firstOrNull { it.id == target.id } ?: target
        PluginSettingsSheet(
            plugin = fresh,
            onDismiss = { settingsTarget = null },
            onToast = toast
        )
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
    checkingId: String?,
    pendingUpdates: Map<String, PluginRepo.UpdateCheck>,
    onInstallFile: () -> Unit,
    onOpenSources: () -> Unit,
    onUninstall: (PluginManifest) -> Unit,
    onOpenSettings: (PluginManifest) -> Unit,
    onCheckUpdate: (PluginManifest) -> Unit,
    onUpdateNow: (PluginManifest) -> Unit,
    onOrderChanged: (List<String>) -> Unit,
    onToast: (String) -> Unit
) {
    val context = LocalContext.current
    var expandedId by remember { mutableStateOf<String?>(null) }
    // 等二次确认的插件：注销 = 清空这个插件的**全部**账号（见卡片里的「注销」行）
    var logoutTarget by remember { mutableStateOf<PluginManifest?>(null) }
    // 账号表存在 SharedPreferences 里，本地改动（切换 / 删除账号 / 注销）不会自己触发重组，改一次 +1
    var accountTick by remember { mutableStateOf(0) }

    // 搜索关键词（匹配插件名 / id / 描述，忽略大小写）
    var query by remember { mutableStateOf("") }

    // 显示顺序：拖拽时就地重排（列表立刻跟手），松手再交给 PluginStore 落盘
    var order by remember { mutableStateOf(plugins) }
    // key 用整份清单而不是 id 列表：只换版本号时 id 不变，用 id 会让卡片一直显示升级前的 vN
    LaunchedEffect(plugins) { order = plugins }

    val listState = rememberLazyListState()
    var draggingId by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableStateOf(0f) }

    val keyword = query.trim()
    val shown = if (keyword.isBlank()) order else order.filter { it.matchesQuery(keyword) }
    // 搜索时列表只是子集，拖完的下标对不上真实顺序 ⇒ 有关键词时先不接拖拽
    val dragEnabled = keyword.isBlank()

    fun finishDrag(persist: Boolean) {
        if (draggingId == null) return
        draggingId = null
        dragOffset = 0f
        if (persist) onOrderChanged(order.map { it.id })
    }

    /**
     * 按当前 [dragOffset] 重算目标槽位：被拖卡片的**视觉中心**落在哪张卡片上，就把它挪到那个下标。
     *
     * 手指拖动和「边缘自动滚动」都调它 —— 列表滚过之后位移要重算，否则滚出屏幕就没法继续往远处拖。
     */
    fun reorderAround(id: String) {
        val from = order.indexOfFirst { it.id == id }
        if (from < 0) return
        val infos = listState.layoutInfo.visibleItemsInfo
        val current = infos.firstOrNull { it.key?.toString() == id } ?: return
        val center = current.offset + current.size / 2f + dragOffset
        val hovered = infos.firstOrNull { info ->
            info.key?.toString() != id &&
                center >= info.offset.toFloat() &&
                center <= (info.offset + info.size).toFloat()
        } ?: return
        val to = order.indexOfFirst { it.id == hovered.key?.toString() }
        if (to < 0 || to == from) return
        val moved = order.toMutableList()
        moved.add(to, moved.removeAt(from))
        order = moved
        // 换到新槽位后把位移补回来，卡片不会跳
        dragOffset += (current.offset - hovered.offset).toFloat()
    }

    /** 手指纵向位移 → 交给 [reorderAround] 判断要不要换位，视觉上跟手 */
    fun dragBy(id: String, dy: Float) {
        dragOffset += dy
        reorderAround(id)
    }

    // ---------------- 拖到边缘自动滚动 ----------------
    // 被拖卡片的视觉中心进入可视区上/下 72dp 内就开始滚；越贴边越快，每帧 4dp → 18dp 线性变化。
    // 每帧走 withFrameMillis（不是 animateScroll）：离开边缘 step 归零即停，松手 draggingId 变 null
    // 时 LaunchedEffect 被取消，因此不留惯性。滚动量会补回 dragOffset（卡片始终跟着手指），
    // 补完立刻重新计算目标下标，所以滚出屏幕边缘后还能继续往远处拖。
    val edgePx = with(LocalDensity.current) { 72.dp.toPx() }
    val minStepPx = with(LocalDensity.current) { 4.dp.toPx() }
    val maxStepPx = with(LocalDensity.current) { 18.dp.toPx() }

    /** 距边缘 [depth] 像素时每帧滚多少：0 → 最小 4dp，72dp → 最大 18dp */
    fun edgeStep(depth: Float): Float {
        val ratio = (depth / edgePx).coerceIn(0f, 1f)
        return minStepPx + (maxStepPx - minStepPx) * ratio
    }

    val dragActive = draggingId != null
    LaunchedEffect(dragActive) {
        if (!dragActive) return@LaunchedEffect
        val id = draggingId ?: return@LaunchedEffect
        while (true) {
            var step = 0f
            withFrameMillis {
                val info = listState.layoutInfo
                val cur = info.visibleItemsInfo.firstOrNull { it.key?.toString() == id }
                if (cur != null) {
                    val center = cur.offset + cur.size / 2f + dragOffset
                    val top = info.viewportStartOffset.toFloat()
                    val bottom = info.viewportEndOffset.toFloat()
                    step = when {
                        center < top + edgePx -> -edgeStep(top + edgePx - center)
                        center > bottom - edgePx -> edgeStep(center - bottom + edgePx)
                        else -> 0f
                    }
                }
            }
            if (step != 0f) {
                val consumed = listState.scrollBy(step)
                if (consumed != 0f) {
                    // 列表滚了，位移补回去，卡片才不会跑离手指
                    dragOffset += consumed
                    reorderAround(id)
                }
            }
            if (draggingId == null) break
        }
    }

    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
        item(key = "header-toolbar") {
            Column(Modifier.fillMaxWidth()) {
                // 搜索框：圆角 + 放大镜 + 可清除
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    singleLine = true,
                    shape = RoundedCornerShape(24.dp),
                    placeholder = { Text("搜索插件：名称 / ID / 描述") },
                    leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) {
                                Icon(Icons.Filled.Close, contentDescription = "清除搜索")
                            }
                        }
                    }
                )
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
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
        }
        if (busy) {
            item(key = "busy") {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(8.dp))
                    Text("处理中…", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (order.isEmpty()) {
            item(key = "empty-none") {
                Text(
                    "还没有插件。点「来源库」挑一个，或从文件安装。",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(16.dp)
                )
            }
        } else if (shown.isEmpty()) {
            item(key = "empty-search") {
                Text(
                    "没有匹配的插件",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(16.dp)
                )
            }
        }
        items(shown, key = { it.id }) { p ->
                @Suppress("UNUSED_EXPRESSION")
                refreshKey
                // 本地动过账号表（切换 / 删除 / 注销）也要重读一次
                @Suppress("UNUSED_EXPRESSION")
                accountTick
                val accounts = PluginAccounts.accounts(context, p.id)
                val active = PluginAccounts.activeId(context, p.id)
                // 清单里声明了 login 才算「能登录」；已经有账号的（哪怕清单后来改过）也要能进菜单注销
                val loginable = com.mustard.app.plugin.PluginLoginHostActivity.hasLogin(p)
                val hasAccountMenu = loginable || accounts.isNotEmpty()
                val expanded = expandedId == p.id
                val dragging = draggingId == p.id
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .zIndex(if (dragging) 1f else 0f)
                        // 拖拽中只做视觉位移，不参与布局测量
                        .graphicsLayer {
                            translationY = if (dragging) dragOffset else 0f
                            shadowElevation = if (dragging) 16f else 0f
                        }
                        .pluginDrag(
                            enabled = dragEnabled,
                            onDragStart = {
                                // 收起展开的账号列表，让卡片高度一致，换位更准
                                expandedId = null
                                draggingId = p.id
                                dragOffset = 0f
                            },
                            onDrag = { dy -> dragBy(p.id, dy) },
                            onDragEnd = { finishDrag(true) }
                        ),
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)
                ) {
                    Column {
                        // 主行（从左到右，右侧三个按钮的顺序是用户定的，别改）：
                        //   ☰ 拖动 · 图标 · 名称/副标题 · ⟳ 更新 · 🗑 卸载 · ⌄ 展开
                        // ★ 齿轮（插件设置）已经从这里搬进展开面板：主行只有 3 个按钮后，
                        //   名称区在 360dp 屏上从 ~48dp 回到 ~96dp，「哔哩哔哩」「123 云盘」不再被截断。
                        Row(
                            Modifier.fillMaxWidth().padding(start = 8.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // 拖拽手柄（长按整张卡片也能发起拖拽）
                            Icon(
                                Icons.Filled.Menu,
                                contentDescription = if (dragEnabled) "拖动排序" else "拖动排序（搜索时不可用）",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(end = 2.dp).size(20.dp)
                            )
                            PluginIcon(p)
                            // 名称与副标题都强制单行：副标题 `v1.6.0 · 解析` 折行会把整行顶高，也更容易挤掉名称
                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                Text(
                                    p.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    "v" + p.version + " · " +
                                        (if (p.type == PluginManifest.TYPE_DRIVE) "网盘" else "解析"),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            // ⟳ 更新：进页面自动查过且有新版时换成 ↑（主色），点一下直接装；
                            //   否则就是「检查更新」——去来源库问一次，有新版顺手装（检查中显示转圈并禁用）。
                            val pending = pendingUpdates[p.id]
                            val checking = checkingId == p.id
                            IconButton(
                                onClick = { if (pending != null) onUpdateNow(p) else onCheckUpdate(p) },
                                enabled = !checking
                            ) {
                                when {
                                    checking -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                    pending != null -> Icon(
                                        Icons.Filled.ArrowUpward,
                                        contentDescription = "有新版本 v${pending.entry?.version ?: ""}，点击更新",
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                    else -> Icon(Icons.Filled.Refresh, contentDescription = "检查更新")
                                }
                            }
                            // 🗑 卸载：紧挨在 ⌄ 左边（用户指定的位置）
                            IconButton(onClick = { onUninstall(p) }) {
                                Icon(Icons.Filled.Delete, contentDescription = "卸载")
                            }
                            // ★ 主行**不放**「登录 / 注销」图标：这两个动作只在下面展开的账号列表里。
                            //   这里的箭头只负责开合账号菜单，且「有账号内容才显示」（能登录、或已经有账号）；
                            //   它是主行最右边的按钮。
                            if (hasAccountMenu) {
                                IconButton(onClick = { expandedId = if (expanded) null else p.id }) {
                                    Icon(
                                        if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                        contentDescription = if (expanded) "收起账号菜单" else "展开账号菜单"
                                    )
                                }
                            }
                        }

                        // 展开：账号菜单（列表形式）
                        //   账号：xxx（当前）  [单选]
                        //   ─────────────
                        //   🔑 登录 / 添加账号
                        //   ⚙ 插件设置（清单里声明了 settings 才有；从主行搬下来的）
                        //   ↪ 注销（有账号时才出现；点了清空本插件**全部**账号，二次确认）
                        if (expanded) {
                            HorizontalDivider()
                            accounts.forEachIndexed { index, acc ->
                                val isActive = acc.id == active
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            PluginAccounts.setActive(context, p.id, acc.id)
                                            accountTick++
                                        },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(
                                        selected = isActive,
                                        onClick = {
                                            PluginAccounts.setActive(context, p.id, acc.id)
                                            accountTick++
                                        }
                                    )
                                    Text(
                                        // 优先显示插件登录时写进 extra.nickname 的账号昵称（如小红书 v9），
                                        // 没有昵称才退回 label；「video:XHS」这类备份迁移标记仍兜底成「<插件名>账号 N」
                                        "账号：" + readableAccountLabel(acc.label, p.name, index, acc.extra),
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (isActive) {
                                        Text(
                                            "（当前）",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    IconButton(onClick = {
                                        PluginAccounts.remove(context, p.id, acc.id)
                                        accountTick++
                                    }) {
                                        Icon(
                                            Icons.Filled.Delete,
                                            contentDescription = "删除账号",
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                            HorizontalDivider(
                                Modifier.padding(horizontal = 12.dp),
                                color = MaterialTheme.colorScheme.outlineVariant
                            )
                            if (loginable) {
                                AccountMenuRow(
                                    icon = Icons.Filled.VpnKey,
                                    label = if (accounts.isEmpty()) "登录" else "登录 / 添加账号"
                                ) {
                                    expandedId = null
                                    startLogin(context, p)
                                }
                            } else {
                                Text(
                                    "该插件不支持登录",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)
                                )
                            }
                            // 插件设置：主行腾出位置后搬到这里（只有声明了 settings 的插件才有这一行）
                            if (p.settings.isNotEmpty()) {
                                AccountMenuRow(icon = Icons.Filled.Settings, label = "插件设置") {
                                    expandedId = null
                                    onOpenSettings(p)
                                }
                            }
                            if (accounts.isNotEmpty()) {
                                AccountMenuRow(
                                    icon = Icons.Filled.ExitToApp,
                                    label = "注销（退出全部账号）",
                                    danger = true
                                ) { logoutTarget = p }
                            }
                        }
                    }
                }
            }
        }

    // ---- 注销确认：清空这个插件的**全部**账号（只清当前账号等于没退出登录）----
    logoutTarget?.let { p ->
        val n = PluginAccounts.accounts(context, p.id).size
        val count = if (n > 0) "（共 $n 个）" else ""
        AlertDialog(
            onDismissRequest = { logoutTarget = null },
            title = { Text("退出登录") },
            text = {
                Text("将退出「${p.name}」的所有账号$count：插件里的登录态会一起清空，要重新登录才能再用。")
            },
            confirmButton = {
                TextButton(onClick = {
                    PluginAccounts.clear(context, p.id)
                    logoutTarget = null
                    expandedId = null
                    accountTick++
                    onToast("已退出「${p.name}」的全部账号")
                }) { Text("退出所有账号") }
            },
            dismissButton = { TextButton(onClick = { logoutTarget = null }) { Text("取消") } }
        )
    }
}

/**
 * 打开插件登录页（新登录 = 新增一个账号）。
 *
 * 一律走 [com.mustard.app.plugin.PluginLoginHostActivity] → 通用登录页（配置驱动，见
 * [com.mustard.app.ui.login.GenericLoginScreen]）：入口 / tab / 字段全部由 `plugin.json` 的 `login` 决定，
 * 宿主不再按插件 id 分发到原版专用登录页。清单里没声明 `login` 的插件由它转发到通用 WebView 兜底页。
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
    busy: Boolean,
    onToggle: (PluginSource, Boolean) -> Unit,
    onMenu: (PluginSource) -> Unit,
    onOpen: (PluginSource) -> Unit,
    onEmpty: () -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        // 「检查并更新」是批量下载安装，可能持续几秒：给一行进度反馈，别让用户以为没反应
        if (busy) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.size(8.dp))
                Text("检查并更新中…", style = MaterialTheme.typography.bodySmall)
            }
        }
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

/**
 * 插件卡片展开后的「操作行」：登录 / 添加账号、注销。
 *
 * 跟 [OperationRow] 的区别只在颜色：注销是破坏性动作，图标与文字都用 error 色，
 * 且有账号时才出现（由调用方控制）。
 */
@Composable
private fun AccountMenuRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    danger: Boolean = false,
    onClick: () -> Unit
) {
    val tint = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
        Spacer(Modifier.size(12.dp))
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
        )
    }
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

/**
 * 备份导入时写进账号 label 的**原始平台标记**：`video:XHS` / `drive:quark` / `plugin:xxx`。
 *
 * 这些是指纹式的内部枚举名，不是给人看的账号名 —— 旧数据里存在，显示层必须兜底，
 * 不能让用户在卡片里看见「账号：video:XHS」。
 */
private val RAW_ACCOUNT_LABEL = Regex("^(video|drive|plugin):.*", RegexOption.IGNORE_CASE)

/**
 * 账号行显示名，取值顺序（2026-12 定稿）：
 * 1. 插件账号 `extra.nickname`（插件登录时写入，如小红书 v9 的登录昵称）→「<插件名> · <昵称>」；
 * 2. 正常 label 原样用（用户自定义 / 插件写入的可读名字）；
 * 3. 空串或原始平台标记 → 退成「<插件名>账号 N」（N 从 1 起）。
 *
 * 只做显示兜底，**不改写**已存数据（写入侧规则见 `PluginGenericLogin.persist` /
 * `AuthBackupManager.importYunxAccountsToPlugins`，新数据不会再产生这种 label）。
 */
private fun readableAccountLabel(
    label: String,
    pluginName: String,
    index: Int,
    extra: String = ""
): String {
    val nickname = accountNickname(extra)
    if (nickname.isNotEmpty()) return "$pluginName · $nickname"
    val raw = label.trim()
    if (raw.isNotEmpty() && !RAW_ACCOUNT_LABEL.matches(raw)) return raw
    return "${pluginName}账号 ${index + 1}"
}

/**
 * 从插件账号的 `extra`（JSON 字符串）里取昵称；解析失败 / 没有该字段 / 空串一律按「没有昵称」处理。
 *
 * ★ 这里**不能**抛异常：账号表的 extra 可能是旧版单账号迁移过来的整段 session JSON，
 *   解析失败只影响显示名，绝不能让插件页崩掉。
 */
private fun accountNickname(extra: String): String {
    if (extra.isBlank()) return ""
    return runCatching { JSONObject(extra).optString("nickname").trim() }.getOrDefault("")
}

/** 来源库「检查并更新」的汇总文案：更新 2 个，已是最新 18 个（失败 1 个） */
private fun updateSummaryText(updated: Int, latest: Int, failed: Int): String =
    "更新 $updated 个，已是最新 $latest 个" + if (failed > 0) "，失败 $failed 个" else ""

// ---------------- 来源详情 ----------------

@Composable
private fun SourceDetail(
    url: String,
    entries: List<PluginRepo.Entry>,
    loading: Boolean,
    installedVersion: Map<String, String>,
    onInstall: (PluginRepo.Entry) -> Unit
) {
    val context = LocalContext.current
    val acceptDev = PluginDevSettings.isAcceptingDev(context)
    val shown = if (acceptDev) entries else entries.filterNot { PluginVersion.isDev(it.version) }
    Column(Modifier.fillMaxSize()) {
        if (loading) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.size(8.dp))
                Text("读取中…", style = MaterialTheme.typography.bodySmall)
            }
        }
        if (!loading && shown.isEmpty()) {
            Text("这个来源库里还没有插件。", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(16.dp))
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(shown, key = { it.id }) { e ->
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
                                PluginVersion.compare(installed, e.version) >= 0 -> Icon(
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

// ---------------- 搜索 / 拖拽排序 ----------------

/**
 * 搜索匹配规则：插件名、插件 id、描述三者任一包含关键词即命中，忽略大小写。
 * 关键词为空视为全部命中（由调用方决定要不要过滤）。
 */
private fun PluginManifest.matchesQuery(keyword: String): Boolean {
    val k = keyword.lowercase()
    if (k.isBlank()) return true
    return name.lowercase().contains(k) ||
        id.lowercase().contains(k) ||
        description.lowercase().contains(k)
}

/**
 * 长按发起拖拽。挂在整张卡片上，所以长按卡片任意空白处都能拖，点按钮不受影响
 * （子按钮先消费点击，只有没被子元素接住的按下才会进到这里）。
 */
private fun Modifier.pluginDrag(
    enabled: Boolean,
    onDragStart: () -> Unit,
    onDrag: (Float) -> Unit,
    onDragEnd: () -> Unit
): Modifier =
    if (!enabled) this
    else this.pointerInput(enabled) {
        detectDragGesturesAfterLongPress(
            onDragStart = { onDragStart() },
            onDrag = { change, dragAmount ->
                change.consume()
                onDrag(dragAmount.y)
            },
            onDragEnd = { onDragEnd() },
            onDragCancel = { onDragEnd() }
        )
    }

// ---------------- 插件设置面板 ----------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PluginSettingsSheet(
    plugin: PluginManifest,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // 正在跑的那个按钮项 key：同一时间只允许一个动作（避免连点开出多个 WebView）
    var runningKey by remember(plugin.id) { mutableStateOf<String?>(null) }
    // 调用记录住在宿主内存里（PluginCallLog），不是 Compose 状态：动作跑完 +1 逼列表重读
    var logTick by remember(plugin.id) { mutableStateOf(0) }

    fun runAction(spec: PluginManifest.SettingSpec) {
        if (runningKey != null) return
        runningKey = spec.key
        scope.launch {
            val payload = awaitSettingAction(context, plugin, spec.key)
            runningKey = null
            logTick++
            onToast(settingActionText(spec.label, payload))
        }
    }

    val recent = remember(plugin.id, logTick) { PluginCallLog.recent(plugin.id) }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(plugin.name, style = MaterialTheme.typography.titleMedium, maxLines = 1)
            Text(
                "插件设置 · v${plugin.version}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp)
            )
            plugin.settings.forEach { spec ->
                PluginSettingRow(
                    plugin = plugin,
                    spec = spec,
                    running = runningKey == spec.key,
                    busy = runningKey != null,
                    onAction = { runAction(spec) }
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }

            // ---- 最近调用（只读，最多 PluginCallLog.CAPACITY 条）----
            Row(
                Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "最近调用 · 最多 ${PluginCallLog.CAPACITY} 条",
                    style = MaterialTheme.typography.titleSmall
                )
                Spacer(Modifier.weight(1f))
                if (recent.isNotEmpty()) {
                    TextButton(onClick = {
                        PluginCallLog.clear(plugin.id)
                        logTick++
                    }) { Text("清空") }
                }
            }
            if (recent.isEmpty()) {
                Text(
                    "还没有调用记录（解析 / 列表 / 直链 / 设置按钮跑过之后会出现在这里）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                recent.forEach { entry ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            entry.timeText(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.size(10.dp))
                        Text(entry.actionText(), style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.weight(1f))
                        Text(
                            entry.durationText(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.size(10.dp))
                        Text(
                            entry.resultText(),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (entry.code.isBlank()) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.error
                            }
                        )
                    }
                }
            }
        }
    }
}

/** 跑一次「设置按钮」动作（`?action=setting&key=…`）；`null` = 20 秒内插件没交出结果 */
private suspend fun awaitSettingAction(
    context: android.content.Context,
    plugin: PluginManifest,
    key: String
): JSONObject? = suspendCancellableCoroutine { cont ->
    // 必须在主线程调：PluginRuntime 要建 WebView
    PluginRuntime.runSetting(context, plugin, key) { payload ->
        if (cont.isActive) cont.resume(payload)
    }
}

/**
 * 设置动作的结果 → 一句给用户的话。
 *
 * 成功用插件自己的 `toast`（插件最清楚做了什么）；失败先问宿主认不认识这个错误码
 * （`E_UNSUPPORTED_HOST` → 「该插件需要更新版本的应用」），再退回插件原话。
 */
private fun settingActionText(label: String, payload: JSONObject?): String {
    if (payload == null) {
        return "「$label」超时（${PluginRuntime.SETTING_ACTION_TIMEOUT_SEC} 秒内插件没有返回结果）"
    }
    val toast = payload.optString("toast").trim()
    if (payload.optBoolean("ok", false)) return toast.ifBlank { "「$label」已完成" }
    val error = payload.optJSONObject("error")
    val code = error?.optString("code").orEmpty().ifBlank { payload.optString("code") }
    val raw = error?.optString("message").orEmpty().ifBlank { payload.optString("message") }
    val readable = PluginHostContract.readableError(code)
    if (readable != null) return if (raw.isBlank()) readable else "$readable（$raw）"
    return raw.ifBlank { "「$label」执行失败" + if (code.isBlank()) "" else "（$code）" }
}

/**
 * 单个设置项。四种类型都在这里渲染：
 * - switch：开关，立刻落盘
 * - select：单选（选项来自 plugin.json 的 options，点一下即存）
 * - input：输入框；secret=true 用密码样式（•••）
 * - button：**真的跑插件**（宿主以 `?action=setting&key=<key>` 打开插件，插件 `finish({ok, toast})`）
 */
@Composable
private fun PluginSettingRow(
    plugin: PluginManifest,
    spec: PluginManifest.SettingSpec,
    running: Boolean,
    busy: Boolean,
    onAction: () -> Unit
) {
    val context = LocalContext.current
    // 当前值：SharedPreferences 里存过的优先，没存过就用清单里声明的 default
    var value by remember(spec.key) {
        mutableStateOf(PluginStore.setting(context, plugin.id, spec.key) ?: spec.default)
    }

    fun save(v: String) {
        value = v
        PluginStore.putSetting(context, plugin.id, spec.key, v)
    }

    when (spec.type) {
        PluginManifest.SettingType.SWITCH -> Row(
            Modifier.fillMaxWidth().padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(spec.label, style = MaterialTheme.typography.bodyLarge)
                SettingDescribe(spec.describe)
            }
            Switch(checked = isOn(value), onCheckedChange = { save(it.toString()) })
        }

        PluginManifest.SettingType.SELECT -> Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
            Text(spec.label, style = MaterialTheme.typography.bodyLarge)
            SettingDescribe(spec.describe)
            val shown = spec.options.firstOrNull { it.first == value }?.second ?: value
            Text(
                if (shown.isBlank()) "未选择" else shown,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary
            )
            spec.options.forEach { option ->
                val optValue = option.first
                val optLabel = option.second
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { save(optValue) }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = optValue == value, onClick = { save(optValue) })
                    Text(optLabel, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }

        PluginManifest.SettingType.INPUT -> Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
            OutlinedTextField(
                value = value,
                onValueChange = { save(it) },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(spec.label) },
                singleLine = true,
                visualTransformation =
                    if (spec.secret) PasswordVisualTransformation() else VisualTransformation.None
            )
            SettingDescribe(spec.describe)
        }

        PluginManifest.SettingType.BUTTON -> Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
            OutlinedButton(onClick = onAction, enabled = !busy) {
                if (running) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(8.dp))
                    Text("执行中…")
                } else {
                    Text(spec.label)
                }
            }
            SettingDescribe(spec.describe)
        }

        else -> Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
            Text(spec.label, style = MaterialTheme.typography.bodyLarge)
            Text(
                "不支持的设置类型：${spec.type}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}

@Composable
private fun SettingDescribe(text: String) {
    if (text.isBlank()) return
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

/** 布尔值的宽松解析：`true` / `1` 都算开 */
private fun isOn(raw: String): Boolean = raw.equals("true", true) || raw == "1"
