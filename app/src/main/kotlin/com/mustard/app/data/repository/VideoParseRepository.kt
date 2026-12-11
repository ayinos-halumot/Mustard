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

package com.mustard.app.data.repository

import com.mustard.app.R
import com.mustard.app.data.network.HttpClients
import com.mustard.app.data.download.MediaNaming
import com.mustard.app.data.prefs.SettingsRepository
import com.mustard.app.data.network.video.DetectedVideoLink
import com.mustard.app.data.network.video.VideoHttp
import com.mustard.app.data.network.video.VideoLinkParser
import com.mustard.app.data.network.video.VideoParseErrorKind
import com.mustard.app.data.network.video.MediaDedupe
import com.mustard.app.data.network.video.VideoParseException
import com.mustard.app.data.network.video.VideoParseResult
import com.mustard.app.data.network.video.VideoParsers
import com.mustard.app.data.network.video.VideoPlatform
import com.mustard.app.plugin.PluginHostContract
import com.mustard.app.plugin.PluginManifest
import com.mustard.app.plugin.PluginVideoParser
import com.mustard.app.util.AppStrings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import okhttp3.OkHttpClient

/**
 * 视频链接解析仓库：把「识别链接 → 展开短链 → 按平台取 Cookie → 交给解析器」串成一步。
 *
 * 存在的意义：解析页只拿到一段用户文本，不应该知道短链展开、账号 Cookie 这些细节；
 * 各平台解析器也只需要「已识别的链接 + Cookie」。
 *
 * ★ 可见性：构造函数是 internal 的（参数 [VideoAccountRepository] 是 internal），
 *   但类本身是 public —— 否则 public 的 `ResolveViewModel` / `Factory` 无法把它放进构造签名。
 */
class VideoParseRepository internal constructor(
    private val accounts: VideoAccountRepository,
    private val settings: SettingsRepository,
    private val appContext: android.content.Context,
    private val clientProvider: () -> OkHttpClient = { HttpClients.apiClient() }
) {

    /** 从任意文本里识别并解析视频；识别不到视频链接返回 null（调用方据此回退到网盘解析） */
    suspend fun parse(text: String): VideoParseResult? {
        val link = VideoLinkParser.parse(text) ?: return null
        return parse(link)
    }

    /** 解析一条已识别的链接；识别到但解析失败一律抛 [VideoParseException] */
    suspend fun parse(link: DetectedVideoLink): VideoParseResult {
        val resolved = if (link.isShortLink) expandShortLink(link) else link

        // ★ 解析只认插件：命中 media 插件就走插件，命不中直接报「未安装插件」，不再回落到内置解析器
        val plugin = com.mustard.app.plugin.PluginStore.findFor(resolved.url)
            ?.takeIf { it.type == com.mustard.app.plugin.PluginManifest.TYPE_MEDIA }
        if (plugin == null) {
            throw VideoParseException(
                VideoParseErrorKind.UNSUPPORTED,
                "没有插件能处理这个链接：请到「设置 → 插件 → 来源库」安装对应插件"
            )
        }
        // ★ 插件失败不再统一折成一句「解析失败」：插件回传的 error.code / error.message
        //   经 PluginVideoParser.parseDetailed 一路带到 [pluginFailure]，用户能分清要登录 / 被风控 / 内容已删
        val fromPlugin = when (val outcome = PluginVideoParser.parseDetailed(appContext, plugin, resolved)) {
            is PluginVideoParser.Outcome.Success -> outcome.result
            else -> throw pluginFailure(plugin, outcome)
        }

        // 插件结果与内置结果走同一套后处理：去重 + 命名
        val (deduped, removed) = MediaDedupe.dedupe(fromPlugin.medias)
        var parsed = fromPlugin.copy(medias = deduped)
        if (removed > 0) {
            parsed = parsed.copy(
                notice = listOf(parsed.notice, "已去重 $removed 条重复媒体").filter { it.isNotBlank() }.joinToString("\n")
            )
        }
        settings.markParsed(resolved.url)
        return if (settings.mediaNamingDetailed) MediaNaming.detailed(parsed) else parsed
    }

    /** 旧的内置解析器入口（保留给单测/回退用，运行期不再被调用） */
    private suspend fun parseLegacy(link: DetectedVideoLink): VideoParseResult {
        val resolved = if (link.isShortLink) expandShortLink(link) else link
        val parser = VideoParsers.of(resolved.platform)
            ?: throw VideoParseException(
                VideoParseErrorKind.UNSUPPORTED,
                AppStrings.get(R.string.er_video_platform_unsupported, resolved.platform.displayName)
            )
        // Cookie 用「当前生效账号」（主账号优先）；未登录为空串，由解析器决定匿名可用还是提示登录
        val cookie = accounts.activeCookie(resolved.platform)
        val raw = parser.parse(resolved, cookie).withSecureMediaUrls()

        // ① 解析结果内去重（同一条帖子里重复给出的同一 URL 只保留一份）
        val (dedupedMedias, removed) = MediaDedupe.dedupe(raw.medias)
        var parsed = raw.copy(medias = dedupedMedias)

        // ② 跨次解析提示：同一链接以前解析过时给一句可读提示（不阻止本次解析，只提醒）
        val notices = ArrayList<String>(2)
        if (removed > 0) notices += AppStrings.get(R.string.em_parsed_dedup, removed)
        val previous = settings.lastParsedAt(resolved.url)
        if (previous > 0) {
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(previous))
            notices += AppStrings.get(R.string.em_link_parsed_before)
        }
        settings.markParsed(resolved.url)
        if (notices.isNotEmpty()) {
            parsed = parsed.copy(
                notice = listOf(parsed.notice, notices.joinToString("\n")).filter { it.isNotBlank() }.joinToString("\n")
            )
        }

        // 「详细命名」开关（下载设置）：在唯一出口统一改名 —— 新增平台不必各自记得处理
        return if (settings.mediaNamingDetailed) MediaNaming.detailed(parsed) else parsed
    }

    /**
     * 展开短链（v.douyin.com / xhslink.com / b23.tv …）：跟随一次重定向拿到最终地址后重新识别。
     * 最多跟 5 跳防御性兜底；拿到终址却识别不出资源 id 时，退回带终址的原结果交给解析器处理。
     */
    private suspend fun expandShortLink(link: DetectedVideoLink): DetectedVideoLink {
        var current = link
        repeat(5) {
            val next = VideoHttp.expandRedirect(
                url = current.url,
                // ★ 短链也要带对 UA：抖音的分享短链认 iOS UA（参考实现用的就是 ios_headers），
                //   拿桌面 UA 去请求容易被引导到需要 JS 的页面，拿不到 Location
                headers = mapOf("User-Agent" to shortLinkUserAgent(current.platform)),
                clientProvider = clientProvider
            ) ?: return current
            val reidentified = VideoLinkParser.parse(next) ?: return current.copy(url = next)
            if (!reidentified.isShortLink) return reidentified
            current = reidentified
        }
        return current
    }

    private fun shortLinkUserAgent(platform: VideoPlatform): String = when (platform) {
        // 抖音与快手的分享短链都认移动端 UA（参考实现用的是 ios_headers）：
        // 拿桌面 UA 请求时会被引到「桌面 SPA」页，既拿不到 Location 也拿不到 SSR 数据
        VideoPlatform.DOUYIN, VideoPlatform.KUAISHOU -> VideoHttp.UA_IPHONE
        else -> VideoHttp.UA_CHROME
    }

    /**
     * 把结果里所有直链归一化成 https（含 B站 DASH 的音轨）。
     *
     * ★ 只在这一处做：所有平台都从这里出结果，新增平台不必各自记得处理；
     *   而不做的后果是「预览 + 下载同时失败」（小红书返回的就是 http 明文链），
     *   原因藏在系统网络策略里、光看解析结果看不出来 —— 详见 [VideoHttp.secureUrl]。
     */
    private fun VideoParseResult.withSecureMediaUrls(): VideoParseResult = copy(
        medias = medias.map {
            it.copy(
                url = VideoHttp.secureUrl(it.url),
                audioUrl = VideoHttp.secureUrl(it.audioUrl)
            )
        }
    )

    // ---------------- 插件错误码 → 用户可见文案 ----------------

    /**
     * 插件失败 → [VideoParseException]。
     *
     * 分工：**kind 表达类别（决定语义），message 保留插件原文（日志/排障可查），
     * userText 才是用户看到的那一句话**。以前三者混成一句「解析失败」，
     * 插件的诊断信息全丢，用户没法判断该去登录、该等一会儿，还是该换链接。
     */
    private fun pluginFailure(plugin: PluginManifest, outcome: PluginVideoParser.Outcome): VideoParseException {
        val name = plugin.name
        return when (outcome) {
            // 成功分支在调用处已取走 result，这里只做兜底
            is PluginVideoParser.Outcome.Success ->
                VideoParseException(VideoParseErrorKind.UNKNOWN, "插件「$name」解析成功但没有结果")

            // 宿主自己的超时：与「插件报错」分开，提示可重试
            is PluginVideoParser.Outcome.Timeout -> VideoParseException(
                VideoParseErrorKind.NETWORK,
                "插件「$name」超时：${outcome.seconds} 秒内没有返回（宿主超时，不是插件报错）",
                userText = "插件「$name」响应超时（${outcome.seconds} 秒），可重试"
            )

            // ok:true 但一条可用媒体都没有：多半是平台改版、插件没跟上
            is PluginVideoParser.Outcome.NoMedia -> VideoParseException(
                VideoParseErrorKind.UNKNOWN,
                "插件「$name」返回 ok 但没有可用媒体" + noteOf(outcome.message),
                userText = "插件「$name」没有解析出可下载的内容" + noteOf(outcome.message)
            )

            is PluginVideoParser.Outcome.PluginError -> {
                val code = outcome.code.uppercase(Locale.ROOT)
                val raw = outcome.message.trim()
                when (code) {
                    // 用户唯一能自己解决的一类：去插件里登录。UNSUPPORTED 的通用文案会把这句吞掉
                    "NEED_LOGIN", "NEED_HOST_FP", "LOGIN_REQUIRED" -> {
                        val text = "需要在插件里登录：$name" + noteOf(raw)
                        VideoParseException(VideoParseErrorKind.UNSUPPORTED, text, userText = text)
                    }

                    // 风控/限流：沿用 BLOCKED 的语气（「请稍后重试」），并带上插件原话（HTTP 412 / 429 等）
                    "BLOCKED" -> {
                        val text = blockedText() + noteOf(raw)
                        VideoParseException(VideoParseErrorKind.BLOCKED, text, userText = text)
                    }

                    // 内容没了：三条文案殊途同归，但插件原文（哪个 id、什么状态码）要留下
                    "NOT_FOUND", "REMOVED" -> {
                        val text = notFoundText() + noteOf(raw)
                        VideoParseException(VideoParseErrorKind.NOT_FOUND, text, userText = text)
                    }

                    // 链接形态不支持 / 插件自己解析失败：插件原文就是最有用的说明，整句给用户
                    "UNSUPPORTED", "BAD_ARGS", "PARSE_FAILED", "NO_LINK", "NO_MEDIA" -> VideoParseException(
                        VideoParseErrorKind.UNSUPPORTED,
                        raw.ifBlank { "插件「$name」不支持这类链接" }
                    )

                    // 宿主缺能力（新插件 + 老宿主）：既不是用户的问题也不是插件写错，提示去更新应用
                    "E_UNSUPPORTED_HOST", "UNSUPPORTED_HOST" -> {
                        val text = (
                            PluginHostContract.readableError("E_UNSUPPORTED_HOST")
                                ?: "该插件需要更新版本的应用"
                            ) + noteOf(raw)
                        VideoParseException(VideoParseErrorKind.UNSUPPORTED, text, userText = text)
                    }

                    else -> VideoParseException(
                        VideoParseErrorKind.UNKNOWN,
                        "插件「$name」报错（code=${code.ifBlank { "未给出" }}）" + noteOf(raw),
                        userText = raw.ifBlank { "插件「$name」解析失败（未给出原因）" }
                    )
                }
            }
        }
    }

    /** 插件说明的拼接形式：`。插件说明：原文`；没有原文就是空串（用户能一眼看出这是插件自己的话） */
    private fun noteOf(raw: String): String = raw.takeIf { it.isNotBlank() }?.let { "。插件说明：$it" }.orEmpty()

    private fun blockedText(): String =
        AppStrings.get(R.string.em_parse_blocked).ifBlank { "平台风控拦截了本次请求，请稍后重试" }

    private fun notFoundText(): String =
        AppStrings.get(R.string.em_parse_not_found).ifBlank { "内容不存在、已删除或不可见" }
}
