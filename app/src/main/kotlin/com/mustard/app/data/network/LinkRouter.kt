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

package com.mustard.app.data.network

import com.mustard.app.data.network.video.DetectedVideoLink
import com.mustard.app.data.network.video.VideoLinkParser
import com.mustard.app.data.network.video.PluginMediaLinks
import com.mustard.app.data.network.video.VideoPlatform
import com.mustard.app.data.network.video.VideoPlatform

/**
 * 一条链接属于哪条解析流程。
 *
 * 「收藏 / 历史里的媒体链接点开被判无法识别」的根因是：收藏页只把链接丢给网盘解析
 * （`ShareLinkParser`），而 B站 / 微博 / 小红书 / 抖音这些是**视频平台**，网盘解析器当然认不出。
 * 修法不是再写一套识别正则，而是把「先视频、再 GitHub、最后网盘」这个既有顺序抽出来共用 ——
 * 识别的三个判定器本身就是现成的能力：
 *
 * - 视频：`VideoLinkParser.parse`（抖音 / 小红书 / 快手 / 微博 / AcFun / B站 / Pixiv / 微信 / IG / X）
 * - GitHub：`GitHubLinkParser.parse`
 * - 网盘：`ShareLinkParser.parse`（夸克 / UC / 迅雷 / 百度 / 139 / 123 / 115 / 光鸭 / 蓝奏系）
 *
 * ★ 顺序必须与解析页实际执行的顺序一致，否则「列表里显示的类型」和「点下去走哪条流程」会不一致。
 */
enum class LinkKind {
    /** 媒体平台（视频 / 图文 / 公众号 / 图床直链） */
    MEDIA,

    /** 网盘分享 */
    DRIVE,

    /** GitHub 仓库 / 账号 / 文件直链 */
    GITHUB,

    /** 三种都识别不出 */
    UNKNOWN
}

object LinkRouter {

    /** 识别结果：类型 + 命中的那份识别数据（未命中的为 null） */
    data class Route(
        val kind: LinkKind,
        val media: DetectedVideoLink? = null,
        val share: ParsedShare? = null,
        val github: GitHubLinkType? = null
    )

    /**
     * 按解析页的既有优先级识别链接：视频 → GitHub → 网盘。
     *
     * ★ 只在链接上判定（各识别器内部自己抽 URL），不做文案推断。
     */
    fun classify(text: String): Route {
        (VideoLinkParser.parse(text) ?: PluginMediaLinks.detect(text))?.let { return Route(LinkKind.MEDIA, media = it) }
        GitHubLinkParser.parse(text)?.let { return Route(LinkKind.GITHUB, github = it) }
        ShareLinkParser.parse(text)?.let { return Route(LinkKind.DRIVE, share = it) }
        return Route(LinkKind.UNKNOWN)
    }

    /** 便捷判定：是不是媒体平台链接（收藏时用来决定标哪个平台） */
    fun mediaLink(text: String): DetectedVideoLink? = VideoLinkParser.parse(text) ?: PluginMediaLinks.detect(text)

    /**
     * 库里存的 `platform` → 类型。
     *
     * 先看存下来的平台名（视频平台名 / 网盘平台名 / `GITHUB`），**存不下再按链接重新识别**：
     * 历史数据里媒体链接当年是存成空 platform 的，靠这一步也能正确分类，不需要数据迁移。
     */
    fun kindOf(platform: String, link: String): LinkKind {
        if (platform == SharePlatform.GITHUB.name) return LinkKind.GITHUB
        if (VideoPlatform.fromName(platform) != null) return LinkKind.MEDIA
        if (SharePlatform.entries.any { it.name == platform }) return LinkKind.DRIVE
        return classify(link).kind
    }

    /**
     * 库里存的 `platform` → 展示名（当前语言）。
     *
     * 网盘 / 视频平台都用各自枚举自带的 `displayName`（与解析页同一份文案口径）；
     * 识别不出的返回空串，由调用方决定兜底文案。
     */
    fun platformLabel(platform: String, link: String): String {
        SharePlatform.entries.firstOrNull { it.name == platform }?.let { return it.displayName }
        VideoPlatform.fromName(platform)?.let { return it.displayName }
        // 老数据（平台列为空）：按链接重新认一次，认出来就用平台名
        val route = classify(link)
        return when (route.kind) {
            LinkKind.MEDIA -> route.media?.let { if (it.platform == VideoPlatform.PLUGIN && it.pluginName.isNotBlank()) it.pluginName else it.platform.displayName }.orEmpty()
            LinkKind.GITHUB -> "GitHub"
            LinkKind.DRIVE -> route.share?.platform?.displayName.orEmpty()
            LinkKind.UNKNOWN -> ""
        }
    }
}
