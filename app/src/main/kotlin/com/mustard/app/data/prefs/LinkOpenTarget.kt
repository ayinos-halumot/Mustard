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

package com.mustard.app.data.prefs

import androidx.annotation.StringRes
import com.mustard.app.R
import com.mustard.app.plugin.PluginStore
import org.json.JSONObject

/**
 * 深链接（分享链接一键唤起）的注册项。
 *
 * 插件项由「已安装插件 + 构建时产物 `assets/link_filters.json`」动态生成，不再写死平台 enum。
 * [alias] 为 null 表示这个插件没有进入当前 APK 的 manifest（第三方插件、或生成清单时没有覆盖到），
 * 设置页仍显示一行但开关不可操作 —— 它只能走分享 / 剪贴板 / 应用内，系统不会直接派链接进来。
 *
 * ★ 非 null 的 [alias] 必须与生成的 `AndroidManifest.xml` activity-alias **逐字一致**：
 *   清单里的 intent-filter 改不了，用户在设置里改「哪些链接由芥子接管」只能靠启停这些组件
 *   （见 [com.mustard.app.util.LinkOpener]），类名对不上就会静默失效。
 *
 * 默认全部启用；[prefKey] 里存的是用户意愿（true/false）。
 */
data class LinkOpenTarget(
    /** 稳定 id；插件项形如 `plugin:quark`，内置项为 `magnet` / `self_schemes` 等 */
    val id: String,
    /** activity-alias 的完整类名；null = 当前安装包没有为它生成清单项 */
    val alias: String?,
    /** 内置项的字符串资源；插件项为 0（名称来自已安装插件） */
    @StringRes val labelRes: Int = 0,
    /** 插件显示名；仅 [pluginId] 非 null 时使用 */
    val pluginName: String = "",
    /** 插件链接样例（来自生成的域名过滤清单）；空 = 没有可用样例 */
    val sample: String = "",
    /** 内置项的本地化样例说明（优先于 [sample]）；0 表示无 */
    @StringRes val sampleRes: Int = 0,
    /** SharedPreferences 键（默认开） */
    val prefKey: String,
    /** 插件 id；null = 磁力 / 自有协议 / 分享 / 选中文本这类内置项 */
    val pluginId: String? = null
) {
    /** 是否由已安装插件动态生成 */
    val isPlugin: Boolean
        get() = pluginId != null

    companion object {
        /** 插件开关的 SharedPreferences 键前缀；完整键为 `link_open_plugin_<插件 id>` */
        const val PREF_KEY_PLUGIN_PREFIX = "link_open_plugin_"

        /** 磁力链接：magnet:?xt=... */
        val MAGNET = LinkOpenTarget(
            id = "magnet",
            alias = "com.mustard.app.link.MagnetLink",
            labelRes = R.string.vm_link_target_magnet,
            sample = "magnet:?xt=urn:btih:...",
            prefKey = "link_open_magnet"
        )

        /**
         * 自有协议：mustard://（新）与 yunx://（兼容）在同一个 alias 上，
         * 所以设置页只有一个开关，启用/关闭会同时作用于两个 scheme。
         *
         * 沿用旧键 `link_open_yunx`，升级后用户之前关闭过 yunx 的意愿不会丢。
         */
        val CUSTOM_SCHEMES = LinkOpenTarget(
            id = "self_schemes",
            alias = "com.mustard.app.link.YunxLink",
            labelRes = R.string.link_open_v2_target_self_protocol,
            sample = "mustard://resolve?url=... / yunx://resolve?url=...",
            prefKey = "link_open_yunx"
        )

        /** 分享到芥子（ACTION_SEND） */
        val SHARE = LinkOpenTarget(
            id = "share",
            alias = "com.mustard.app.link.ShareLink",
            labelRes = R.string.vm_link_target_share,
            sampleRes = R.string.vm_link_target_share_sample,
            prefKey = "link_open_share"
        )

        /** 选中文本解析（ACTION_PROCESS_TEXT） */
        val PROCESS_TEXT = LinkOpenTarget(
            id = "process_text",
            alias = "com.mustard.app.link.ProcessTextLink",
            labelRes = R.string.vm_link_target_process_text,
            sampleRes = R.string.vm_link_target_process_text_sample,
            prefKey = "link_open_process_text"
        )

        /** 固定项按页面顺序排在插件项后面 */
        val BUILT_INS: List<LinkOpenTarget> = listOf(MAGNET, CUSTOM_SCHEMES, SHARE, PROCESS_TEXT)

        /**
         * 当前设置页应显示的完整列表：已安装插件（按 [PluginStore.all] 的名称顺序）+ 固定项。
         *
         * 插件是否启用由宿主统一管理：装上的插件就是活跃插件；当前代码没有「停用单个插件」的状态，
         * 所以这里以 `PluginStore.all()` 为准。插件安装/卸载后面板恢复时会重新调用本方法。
         */
        fun all(context: android.content.Context): List<LinkOpenTarget> {
            val catalog = catalog(context)
            val plugins = runCatching { PluginStore.all() }.getOrDefault(emptyList()).map { plugin ->
                val generated = catalog[plugin.id]
                val alias = generated?.alias
                LinkOpenTarget(
                    id = "plugin:${plugin.id}",
                    alias = alias,
                    pluginName = plugin.name,
                    sample = if (alias != null) generated?.sample.orEmpty() else "",
                    prefKey = PREF_KEY_PLUGIN_PREFIX + plugin.id,
                    pluginId = plugin.id
                )
            }
            return plugins + BUILT_INS
        }

        /**
         * 当前安装包里已经生成 manifest alias 的插件：插件 id → alias。
         *
         * [com.mustard.app.util.LinkOpener.syncAll] 用它把「已卸载插件」对应的组件也关掉，
         * 否则卸载后清单项还停在上次启用状态，系统仍可能把链接派进来。
         */
        fun catalogAliases(context: android.content.Context): Map<String, String> =
            catalog(context).mapNotNull { (id, entry) -> entry.alias?.let { id to it } }.toMap()

        private data class CatalogEntry(
            val alias: String?,
            val sample: String
        )

        @Volatile
        private var cachedCatalog: Map<String, CatalogEntry>? = null

        private fun catalog(context: android.content.Context): Map<String, CatalogEntry> {
            cachedCatalog?.let { return it }
            val parsed = runCatching<Map<String, CatalogEntry>> {
                val raw = context.applicationContext.assets
                    .open("link_filters.json")
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
                val array = JSONObject(raw).optJSONArray("plugins")
                    ?: return@runCatching emptyMap<String, CatalogEntry>()
                val out = LinkedHashMap<String, CatalogEntry>()
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val id = item.optString("id").trim()
                    if (id.isEmpty()) continue
                    val alias = if (item.isNull("alias")) {
                        null
                    } else {
                        item.optString("alias").trim().takeIf { it.isNotEmpty() }
                    }
                    val ruleCount = item.optJSONArray("rules")?.length() ?: 0
                    out[id] = CatalogEntry(
                        alias = alias?.takeIf { ruleCount > 0 },
                        sample = item.optString("sample", "")
                    )
                }
                out
            }.getOrDefault(emptyMap())
            cachedCatalog = parsed
            return parsed
        }
    }
}
