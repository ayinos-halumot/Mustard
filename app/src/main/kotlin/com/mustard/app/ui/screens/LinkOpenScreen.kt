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

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.mustard.app.R
import com.mustard.app.data.prefs.LinkOpenTarget
import com.mustard.app.data.prefs.SettingsRepository
import com.mustard.app.ui.SnackbarController
import com.mustard.app.ui.theme.ListGroupGap
import com.mustard.app.ui.theme.ListGroupPos
import com.mustard.app.ui.theme.listGroupShape
import com.mustard.app.util.AppStrings
import com.mustard.app.util.LinkOpener

/**
 * 「分享链接一键唤起」设置页。
 *
 * 列表不是写死的：每次页面恢复都重新读 [LinkOpenTarget.all]（已安装插件 + 构建时生成的
 * `assets/link_filters.json`），因此插件安装、卸载或后台状态变化后，开关会跟着增删。
 * 插件项对应清单里构建时生成的 activity-alias；没有生成 alias 的第三方插件仍显示一行，
 * 但开关置灰，说明它只能走分享 / 剪贴板 / 应用内。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LinkOpenScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val settingsRepo = remember { SettingsRepository(context) }
    var targets by remember { mutableStateOf(LinkOpenTarget.all(context)) }
    var states by remember { mutableStateOf(targets.associateWith { settingsRepo.linkOpen(it) }) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                // 插件可能在别的页面刚装/刚卸：先按最新安装集合对齐组件，再重建列表。
                LinkOpener.syncAll(context)
                val fresh = LinkOpenTarget.all(context)
                targets = fresh
                states = fresh.associateWith { settingsRepo.linkOpen(it) }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val enabledCount = targets.count { it.alias != null && states[it] == true }

    BackHandler { onBack() }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(R.string.link_open_v2_title),
                        style = MaterialTheme.typography.titleLarge
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.vm_back)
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
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp)
        ) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.link_open_v2_intro),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.link_open_v2_dynamic_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.link_open_v2_third_party_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.link_open_v2_disable_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // 一键跳到系统的关联页：免选择器的唯一落地方式（域名验证做不到，只能手动关联）
            val rowInteraction = remember { MutableInteractionSource() }
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.large)
                    .clickable(
                        interactionSource = rowInteraction,
                        indication = ripple(bounded = true)
                    ) { openLinkHandlingSettings(context) },
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.link_open_v2_open_settings),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.link_open_v2_settings_desc),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = stringResource(
                    R.string.vm_link_open_enabled_count,
                    enabledCount,
                    targets.size
                ),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
            )

            targets.forEachIndexed { index, target ->
                if (index > 0) Spacer(modifier = Modifier.height(ListGroupGap))
                LinkOpenRow(
                    target = target,
                    checked = target.alias != null && states[target] == true,
                    switchEnabled = target.alias != null,
                    shape = listGroupShape(
                        when (index) {
                            0 -> ListGroupPos.FIRST
                            targets.lastIndex -> ListGroupPos.LAST
                            else -> ListGroupPos.MIDDLE
                        }
                    ),
                    onCheckedChange = { on ->
                        states = states + (target to on)
                        settingsRepo.setLinkOpen(target, on)
                        LinkOpener.apply(context, target, on)
                        val label = if (target.labelRes != 0) {
                            AppStrings.get(target.labelRes)
                        } else {
                            target.pluginName.ifBlank { target.id }
                        }
                        SnackbarController.show(
                            if (on) {
                                AppStrings.get(R.string.vm_link_open_enabled_toast, label)
                            } else {
                                AppStrings.get(R.string.vm_link_open_disabled_toast, label)
                            }
                        )
                    }
                )
            }
        }
    }
}

/** 单个注册项：名字 + 域名样例 + 开关（样式与设置页的开关行一致） */
@Composable
private fun LinkOpenRow(
    target: LinkOpenTarget,
    checked: Boolean,
    switchEnabled: Boolean,
    shape: Shape,
    onCheckedChange: (Boolean) -> Unit
) {
    // ★ 与设置页的开关行同一套规范（#164「设置整行 Switch 语义」）：整行 toggleable + role=Switch，
    //   尾部 Switch 自己不处理点击 —— 这样 TalkBack 读出来的是「夸克网盘，已开启」，
    //   而不是一个没有名字、也不知道开的是什么的开关。
    val interactionSource = remember { MutableInteractionSource() }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .toggleable(
                value = checked,
                enabled = switchEnabled,
                role = Role.Switch,
                interactionSource = interactionSource,
                indication = ripple(bounded = true),
                onValueChange = onCheckedChange
            ),
        shape = shape,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (target.labelRes != 0) {
                        stringResource(target.labelRes)
                    } else {
                        target.pluginName.ifBlank { target.id }
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium
                )
                val detail = when {
                    target.alias == null -> stringResource(R.string.link_open_v2_plugin_not_in_manifest)
                    target.sampleRes != 0 -> stringResource(target.sampleRes)
                    else -> target.sample
                }
                if (detail.isNotBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            // onCheckedChange = null：点击交给整行处理，避免行与开关各响应一次
            Switch(checked = checked, onCheckedChange = null, enabled = switchEnabled)
        }
    }
}

/**
 * 打开系统的「默认打开 / 打开支持的链接」页 —— 用户在那里把分享链接域名手动关联给芥子。
 *
 * 这是免选择器直开的**唯一**落地方式：域名验证要求每个域名自己托管 assetlinks.json，
 * 第三方 App 做不到（官方文档「在您的应用中打开您的应用无法验证的网域」一节给的就是手动关联）。
 * `ACTION_APP_OPEN_BY_DEFAULT_SETTINGS` 是 API 31+，低版本没有这个页面，退到应用详情页。
 */
private fun openLinkHandlingSettings(context: android.content.Context) {
    val pkgUri = Uri.parse("package:${context.packageName}")
    val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Intent(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, pkgUri)
    } else {
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
    }
    runCatching { context.startActivity(intent) }.onFailure {
        SnackbarController.show(AppStrings.get(R.string.vm_link_open_settings_failed))
    }
}
