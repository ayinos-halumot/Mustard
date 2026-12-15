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
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Article
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.mustard.app.R
import com.mustard.app.data.prefs.SettingsRepository
import com.mustard.app.ui.SnackbarController
import com.mustard.app.util.AppLogEntry
import com.mustard.app.util.AppLogLevel
import com.mustard.app.util.AppStrings
import com.mustard.app.util.DiagnosticLog
import com.mustard.app.util.LogExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val COLLAPSED_CHAR_LIMIT = 200
private const val COLLAPSED_MAX_LINES = 4
private val warningYellow = Color(0xFFF2B544)

/**
 * 「应用日志」二级页：读取 DiagnosticLog 的最近尾日志，支持级别统计/筛选、关键字搜索、
 * 单条/当前显示复制、导出与清空。列表最多展示 [DiagnosticLog.RECENT_ENTRY_LIMIT] 条，
 * 每个文件只读尾部（见 [DiagnosticLog.readRecent]）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppLogScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settingsRepo = remember { SettingsRepository(context) }
    val lifecycleOwner = LocalLifecycleOwner.current

    var entries by remember { mutableStateOf<List<AppLogEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var refreshTick by remember { mutableStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var selectedLevel by rememberSaveable { mutableStateOf<AppLogLevel?>(null) }
    var expandedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showActions by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var recordAllNetworkRequests by remember { mutableStateOf(settingsRepo.recordAllNetworkRequests) }
    var disableLengthLimit by remember { mutableStateOf(settingsRepo.disableLogLengthLimit) }

    BackHandler { onBack() }

    // 从后台回到页面时自动刷新；首次进入由下面的 LaunchedEffect(0) 读取。
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshTick += 1
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(refreshTick) {
        loading = true
        entries = withContext(Dispatchers.IO) {
            runCatching {
                DiagnosticLog.readRecent(context, DiagnosticLog.RECENT_ENTRY_LIMIT)
            }.getOrDefault(emptyList())
        }
        loading = false
    }

    val errorCount = remember(entries) { entries.count { it.level == AppLogLevel.ERROR } }
    val warnCount = remember(entries) { entries.count { it.level == AppLogLevel.WARN } }
    val infoCount = remember(entries) { entries.count { it.level == AppLogLevel.INFO } }
    val searchMatched = remember(entries, query) {
        val keyword = query.trim()
        if (keyword.isEmpty()) {
            entries
        } else {
            entries.filter {
                it.message.contains(keyword, ignoreCase = true) ||
                    it.module.contains(keyword, ignoreCase = true)
            }
        }
    }
    val visibleEntries = remember(searchMatched, selectedLevel) {
        val level = selectedLevel
        if (level == null) searchMatched else searchMatched.filter { it.level == level }
    }

    val copyAllVisible: () -> Unit = {
        if (visibleEntries.isNotEmpty()) {
            copyPlainText(context, visibleEntries.joinToString("\n") { it.plainText })
            SnackbarController.show(AppStrings.get(R.string.app_log_copied_count, visibleEntries.size))
            showActions = false
        }
    }

    val exportToDownloads: () -> Unit = {
        if (!exporting) {
            exporting = true
            scope.launch {
                val ok = withContext(Dispatchers.IO) { LogExporter.saveToDownloads(context) }
                exporting = false
                SnackbarController.show(
                    if (ok) AppStrings.get(R.string.snack_log_saved)
                    else AppStrings.get(R.string.snack_log_save_failed)
                )
            }
        }
    }

    val exportDiagnostics: () -> Unit = {
        if (!exporting) {
            showActions = false
            exporting = true
            scope.launch {
                val zip = withContext(Dispatchers.IO) { LogExporter.exportDiagnosticZip(context) }
                val shared = zip != null && LogExporter.share(context, zip)
                exporting = false
                SnackbarController.show(
                    if (zip != null && shared) AppStrings.get(R.string.snack_diag_log_shared, zip.name)
                    else AppStrings.get(R.string.snack_diag_log_empty)
                )
            }
        }
    }

    val clearLogs: () -> Unit = {
        showClearConfirm = false
        scope.launch {
            val result: Pair<Boolean, List<AppLogEntry>> = withContext(Dispatchers.IO) {
                val cleared = DiagnosticLog.clear(context)
                val latest: List<AppLogEntry> = if (cleared) {
                    runCatching {
                        DiagnosticLog.readRecent(context, DiagnosticLog.RECENT_ENTRY_LIMIT)
                    }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
                cleared to latest
            }
            if (result.first) {
                expandedIds = emptySet()
                entries = result.second
                SnackbarController.show(AppStrings.get(R.string.app_log_clear_done))
            } else {
                SnackbarController.show(AppStrings.get(R.string.app_log_clear_failed))
            }
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.app_log_title),
                        style = MaterialTheme.typography.titleLarge
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                },
                actions = {
                    IconButton(onClick = exportToDownloads, enabled = !exporting) {
                        Icon(
                            imageVector = Icons.Outlined.Download,
                            contentDescription = stringResource(R.string.app_log_export)
                        )
                    }
                    IconButton(onClick = { showActions = true }) {
                        Icon(
                            imageVector = Icons.Outlined.MoreVert,
                            contentDescription = stringResource(R.string.app_log_actions)
                        )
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
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                placeholder = { Text(stringResource(R.string.app_log_search_hint)) },
                leadingIcon = {
                    Icon(Icons.Outlined.Search, contentDescription = null)
                },
                trailingIcon = if (query.isNotEmpty()) {
                    {
                        IconButton(onClick = { query = "" }) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = stringResource(R.string.app_log_search_clear)
                            )
                        }
                    }
                } else {
                    null
                },
                singleLine = true,
                shape = MaterialTheme.shapes.large
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                LogFilterChip(
                    label = stringResource(R.string.app_log_filter_all, entries.size),
                    selected = selectedLevel == null,
                    onClick = { selectedLevel = null }
                )
                LogFilterChip(
                    label = stringResource(R.string.app_log_filter_error, errorCount),
                    selected = selectedLevel == AppLogLevel.ERROR,
                    onClick = { selectedLevel = AppLogLevel.ERROR },
                    icon = Icons.Outlined.ErrorOutline,
                    iconTint = MaterialTheme.colorScheme.error
                )
                LogFilterChip(
                    label = stringResource(R.string.app_log_filter_warn, warnCount),
                    selected = selectedLevel == AppLogLevel.WARN,
                    onClick = { selectedLevel = AppLogLevel.WARN },
                    icon = Icons.Outlined.Warning,
                    iconTint = warningYellow
                )
                LogFilterChip(
                    label = stringResource(R.string.app_log_filter_info, infoCount),
                    selected = selectedLevel == AppLogLevel.INFO,
                    onClick = { selectedLevel = AppLogLevel.INFO },
                    icon = Icons.Outlined.Info,
                    iconTint = MaterialTheme.colorScheme.primary
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                when {
                    loading && entries.isEmpty() -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator()
                        }
                    }
                    visibleEntries.isEmpty() -> {
                        LogEmptyState(hasAnyLogs = entries.isNotEmpty())
                    }
                    else -> {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(items = visibleEntries, key = { it.id }) { entry ->
                                LogEntryCard(
                                    entry = entry,
                                    expanded = entry.id in expandedIds,
                                    onToggleExpand = {
                                        expandedIds = if (entry.id in expandedIds) {
                                            expandedIds - entry.id
                                        } else {
                                            expandedIds + entry.id
                                        }
                                    },
                                    onCopy = {
                                        copyPlainText(context, entry.plainText)
                                        SnackbarController.show(AppStrings.get(R.string.app_log_copied_one))
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showActions) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showActions = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(bottom = 16.dp)
            ) {
                Text(
                    text = stringResource(R.string.app_log_actions_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
                )
                LogSheetActionRow(
                    icon = Icons.Outlined.ContentCopy,
                    title = stringResource(R.string.app_log_copy_visible),
                    enabled = visibleEntries.isNotEmpty(),
                    onClick = copyAllVisible
                )
                LogSheetActionRow(
                    icon = Icons.Outlined.History,
                    title = stringResource(R.string.app_log_last_run),
                    subtitle = stringResource(R.string.app_log_last_run_unavailable),
                    enabled = false,
                    onClick = {}
                )
                LogSheetActionRow(
                    icon = Icons.Outlined.BugReport,
                    title = stringResource(R.string.app_log_export_diagnostics),
                    enabled = !exporting,
                    onClick = exportDiagnostics
                )
                LogSheetSwitchRow(
                    icon = Icons.Outlined.Cloud,
                    title = stringResource(R.string.app_log_record_network),
                    subtitle = stringResource(R.string.app_log_record_network_desc),
                    checked = recordAllNetworkRequests,
                    onCheckedChange = { checked ->
                        recordAllNetworkRequests = checked
                        settingsRepo.recordAllNetworkRequests = checked
                        DiagnosticLog.setRecordAllNetworkRequests(checked)
                    }
                )
                LogSheetSwitchRow(
                    icon = Icons.Outlined.Tune,
                    title = stringResource(R.string.app_log_disable_length_limit),
                    subtitle = stringResource(R.string.app_log_disable_length_limit_desc),
                    checked = disableLengthLimit,
                    onCheckedChange = { checked ->
                        disableLengthLimit = checked
                        settingsRepo.disableLogLengthLimit = checked
                        DiagnosticLog.setDisableLengthLimit(checked)
                    }
                )
                LogSheetActionRow(
                    icon = Icons.Outlined.DeleteSweep,
                    title = stringResource(R.string.app_log_clear),
                    tint = MaterialTheme.colorScheme.error,
                    onClick = {
                        showActions = false
                        showClearConfirm = true
                    }
                )
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text(stringResource(R.string.app_log_clear_title)) },
            text = { Text(stringResource(R.string.app_log_clear_message)) },
            confirmButton = {
                TextButton(onClick = clearLogs) {
                    Text(
                        text = stringResource(R.string.app_log_clear_confirm),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun LogFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    icon: ImageVector? = null,
    iconTint: Color? = null
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(text = label, maxLines = 1) },
        leadingIcon = if (icon != null) {
            {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = iconTint ?: LocalContentColor.current
                )
            }
        } else {
            null
        }
    )
}

@Composable
private fun LogEmptyState(hasAnyLogs: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = Icons.Outlined.Article,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier.size(40.dp)
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = stringResource(if (hasAnyLogs) R.string.app_log_no_match else R.string.app_log_empty),
            style = MaterialTheme.typography.titleMedium
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = stringResource(if (hasAnyLogs) R.string.app_log_no_match_hint else R.string.app_log_empty_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun LogEntryCard(
    entry: AppLogEntry,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onCopy: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isError = entry.level == AppLogLevel.ERROR
    val levelIcon = when (entry.level) {
        AppLogLevel.ERROR -> Icons.Outlined.ErrorOutline
        AppLogLevel.WARN -> Icons.Outlined.Warning
        AppLogLevel.INFO -> Icons.Outlined.Info
    }
    val levelTint = when (entry.level) {
        AppLogLevel.ERROR -> MaterialTheme.colorScheme.error
        AppLogLevel.WARN -> warningYellow
        AppLogLevel.INFO -> MaterialTheme.colorScheme.primary
    }
    val containerColor = if (isError) {
        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.28f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val borderColor = if (isError) {
        MaterialTheme.colorScheme.error.copy(alpha = 0.75f)
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
    }
    val expandable = entry.message.length > COLLAPSED_CHAR_LIMIT ||
        entry.message.count { it == '\n' } >= COLLAPSED_MAX_LINES
    val collapsed = expandable && !expanded

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = BorderStroke(if (isError) 1.dp else 0.5.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = expandable, onClick = onToggleExpand)
                .padding(start = 12.dp, end = 6.dp, top = 10.dp, bottom = 12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = levelIcon,
                    contentDescription = stringResource(levelLabelRes(entry.level)),
                    tint = levelTint,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Text(
                        text = logModuleBadge(entry),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .widthIn(max = 112.dp)
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = entry.time,
                    style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = onToggleExpand,
                    enabled = expandable,
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                        contentDescription = stringResource(
                            if (expanded) R.string.app_log_collapse else R.string.app_log_expand
                        ),
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(
                    onClick = onCopy,
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.ContentCopy,
                        contentDescription = stringResource(R.string.app_log_copy_entry),
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = entry.message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = if (collapsed) COLLAPSED_MAX_LINES else Int.MAX_VALUE,
                overflow = if (collapsed) TextOverflow.Ellipsis else TextOverflow.Visible,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 6.dp)
            )
        }
    }
}

@Composable
private fun LogSheetActionRow(
    icon: ImageVector,
    title: String,
    onClick: () -> Unit,
    subtitle: String? = null,
    enabled: Boolean = true,
    tint: Color? = null
) {
    val contentColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
        tint != null -> tint
        else -> MaterialTheme.colorScheme.onSurface
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = contentColor
            )
            if (subtitle != null) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.72f)
                )
            }
        }
    }
}

@Composable
private fun LogSheetSwitchRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.width(16.dp))
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@StringRes
private fun levelLabelRes(level: AppLogLevel): Int = when (level) {
    AppLogLevel.ERROR -> R.string.app_log_level_error
    AppLogLevel.WARN -> R.string.app_log_level_warn
    AppLogLevel.INFO -> R.string.app_log_level_info
}

/** 把磁盘模块名转成徽标文案；上传请求与数据库事件使用截图里的友好名称。 */
private fun logModuleBadge(entry: AppLogEntry): String {
    if (entry.module == DiagnosticLog.NETWORK && entry.message.startsWith("event=upload_")) {
        return "Upload Data"
    }
    return when (entry.module) {
        DiagnosticLog.DB -> "Data Sync"
        DiagnosticLog.NETWORK -> "Network"
        DiagnosticLog.DOWNLOAD -> "Download"
        DiagnosticLog.WEBVIEW -> "WebView"
        DiagnosticLog.CRYPTO -> "Crypto"
        DiagnosticLog.OPERATION -> "Operation"
        "plugin_login" -> "Plugin Login"
        else -> entry.module
            .split('_')
            .filter { it.isNotBlank() }
            .joinToString(" ") { part -> part.replaceFirstChar { ch -> ch.uppercaseChar() } }
            .ifBlank { entry.module }
    }
}

private fun copyPlainText(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("app_log", text))
}
