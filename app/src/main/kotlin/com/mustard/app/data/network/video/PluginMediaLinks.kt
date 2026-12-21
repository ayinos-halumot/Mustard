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

package com.mustard.app.data.network.video

import com.mustard.app.plugin.PluginManifest
import com.mustard.app.plugin.PluginStore

/**
 * 按**已安装媒体插件的 `match` 正则**识别分享链接。
 *
 * ★ 为什么需要它：宿主 `VideoLinkParser` 里有一份写死的平台枚举（抖音/小红书/…）。
 *   如果每次加平台都往枚举里塞规则，就等于「加插件还要重新编译宿主」——违背插件化。
 *   这里提供通用兜底：内置规则识别不到时，从文本里抽出第一个 URL，去已安装的 media 插件里
 *   找 `match` 命中的那个，构造一个 `platform = VideoPlatform.PLUGIN` 的链接对象；
 *   显示名/下载线程平台/文件名简称全部取命中的插件（id/name），宿主不感知具体平台。
 *
 * 匹配顺序：PluginStore.all()（按名称排序）里第一个 media 且 matches(url) 的插件。
 */
object PluginMediaLinks {

    private val urlRegex = Regex("""https?://[^\s]+""")

    /** 与 VideoLinkParser.TRAILING 一致：文案里链接后面常跟的中文标点 */
    private const val TRAILING = "。，,；;)]}\"'、！？…"

    /**
     * 从任意文本识别插件平台的媒体链接；没有插件命中返回 null。
     * 调用顺序约定：先 `VideoLinkParser.parse(text)`（内置平台/短链/直链规则），失败再调这里。
     */
    fun detect(text: String): DetectedVideoLink? {
        val raw = text.trim()
        if (raw.isEmpty()) return null
        val url = urlRegex.find(raw)?.value?.trimEnd(*TRAILING.toCharArray()) ?: return null
        if (!url.startsWith("http")) return null
        val plugin = runCatching { PluginStore.all() }.getOrNull().orEmpty()
            .firstOrNull { it.type == PluginManifest.TYPE_MEDIA && it.matches(url) }
            ?: return null
        return DetectedVideoLink(
            platform = VideoPlatform.PLUGIN,
            kind = "plugin",
            id = "",
            url = url,
            isShortLink = false,
            pluginId = plugin.id,
            pluginName = plugin.name
        )
    }
}
