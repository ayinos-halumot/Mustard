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

package com.mustard.app.data.clipboard

import android.content.Context
import com.mustard.app.data.network.C139KoulingParser
import com.mustard.app.data.network.GitHubLinkParser
import com.mustard.app.data.network.ShareLinkParser
import com.mustard.app.data.network.SharePlatform
import com.mustard.app.data.network.video.VideoLinkParser
import com.mustard.app.data.network.video.PluginMediaLinks
import com.mustard.app.data.network.video.VideoPlatform
import com.mustard.app.data.prefs.LinkOpenTarget
import com.mustard.app.data.prefs.SettingsRepository
import com.mustard.app.plugin.PluginStore

/**
 * 剪贴板监听命中后的结果。
 *
 * @param text     交给解析链路的原始文本（保留提取码 / 口令，不截断）
 * @param platform 平台展示名（通知正文用）
 * @param pluginId 命中的插件 id（来自 [PluginStore.findFor]）；null = 没命中任何已装插件（内置解析器识别 / 纯口令）
 */
data class DetectedShareLink(
    val text: String,
    val platform: String,
    val pluginId: String?
)

/**
 * 「这段剪贴板文本是不是可解析的分享链接」的唯一判断入口（纯逻辑，不碰剪贴板也不发通知）。
 *
 * 识别顺序与解析页一致：网盘分享（[ShareLinkParser]）→ 139 口令（[C139KoulingParser]）→
 * 视频/图文作品（[VideoLinkParser]）→ GitHub（[GitHubLinkParser]）。
 *
 * 插件开关过滤：用链接去 [PluginStore.findFor] 找处理它的插件，再查该插件在
 * 「分享链接一键唤起」里的开关（[LinkOpenTarget.all] + [SettingsRepository.linkOpen]）。
 * 开关关着 → 返回 null（不提醒）。找不到插件、或文本里压根没有 http 链接（纯口令）→ 放行。
 */
object ClipboardLinkDetector {

    /** 剪贴板里超过这个长度的文本直接忽略：正常分享文案远小于它，避免拿长文跑正则 */
    private const val MAX_TEXT_LENGTH = 2000

    private val urlRegex = Regex("""https?://[^\s"'<>，。；、）)】]+""")
    private val whitespaceRegex = Regex("""\s+""")

    fun detect(context: Context, raw: String): DetectedShareLink? {
        val text = raw.trim()
        if (text.isEmpty() || text.length > MAX_TEXT_LENGTH) return null
        val app = context.applicationContext

        val share = ShareLinkParser.parse(text)
        val video = if (share == null) (VideoLinkParser.parse(text) ?: PluginMediaLinks.detect(text)) else null
        val platform: String = when {
            share != null -> share.platform.displayName
            C139KoulingParser.parse(text) != null -> SharePlatform.C139.displayName
            video != null -> if (video.platform == VideoPlatform.PLUGIN && video.pluginName.isNotBlank()) video.pluginName else video.platform.displayName
            GitHubLinkParser.parse(text) != null -> SharePlatform.GITHUB.displayName
            else -> return null
        }

        // 没有 http 链接的纯口令：没有域名可交给插件匹配，按内置口令解析放行
        val url = urlRegex.find(text)?.value ?: return DetectedShareLink(text, platform, null)

        val plugin = runCatching { PluginStore.findFor(url) }.getOrNull() ?: return DetectedShareLink(text, platform, null)
        val target = runCatching { LinkOpenTarget.all(app) }.getOrNull()
            ?.firstOrNull { it.pluginId == plugin.id }
            ?: return DetectedShareLink(text, platform, plugin.id)
        val enabled = runCatching { SettingsRepository(app).linkOpen(target) }.getOrDefault(true)
        if (!enabled) return null
        return DetectedShareLink(text, platform, plugin.id)
    }

    /** 通知正文里的摘要：压成一行、最多 [maxChars] 个字符 */
    fun summarize(text: String, maxChars: Int = 80): String {
        val oneLine = text.replace(whitespaceRegex, " ").trim()
        return if (oneLine.length <= maxChars) oneLine else oneLine.take(maxChars).trimEnd() + "…"
    }
}
