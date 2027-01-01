package com.mustard.app.plugin

import android.content.Context
import com.mustard.app.data.network.video.DetectedVideoLink
import com.mustard.app.data.network.video.VideoMedia
import com.mustard.app.data.network.video.VideoMediaKind
import com.mustard.app.data.network.video.VideoParseResult
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * 用插件解析媒体链接：宿主跑插件的 `ui/index.html`，把返回的 payload 映射成 [VideoParseResult]。
 *
 * 这是「解析只认插件」的唯一入口：能命中插件就走这里，命不中由上层报「未安装插件」。
 */
object PluginVideoParser {

    /**
     * 一次插件解析的结果：成功才带 [Success.result]，失败带上插件自报的错误码与说明。
     *
     * 存在的意义：以前失败一律折成 `null`，插件回的 `error.code`
     * （`NEED_LOGIN` / `BLOCKED` / `NOT_FOUND` / `UNSUPPORTED`）和 `error.message` 被直接丢掉，
     * 上层只能统一报一句「解析失败」，用户分不清是要登录、被风控，还是内容已删除。
     */
    sealed interface Outcome {
        /** 插件给了可用媒体 */
        data class Success(val result: VideoParseResult) : Outcome

        /** 插件明确报错（payload `ok:false`）：[code] / [message] 原样保留，缺省填空串、不编造 */
        data class PluginError(val code: String, val message: String) : Outcome

        /** 宿主自己的超时：插件在 `timeoutSec` 秒内没有调用 `mustard.finish()` */
        data class Timeout(val seconds: Int) : Outcome

        /** 插件说成功（`ok:true`），但没有一条可用媒体 */
        data class NoMedia(val message: String) : Outcome
    }

    /** 只要结果：任何失败（含超时）都返回 null —— 保留给不关心失败原因的调用方 */
    suspend fun parse(
        context: Context,
        plugin: PluginManifest,
        link: DetectedVideoLink
    ): VideoParseResult? = (parseDetailed(context, plugin, link) as? Outcome.Success)?.result

    /** 带失败原因：仓库据此把插件错误码映射成用户看得懂的提示 */
    suspend fun parseDetailed(
        context: Context,
        plugin: PluginManifest,
        link: DetectedVideoLink
    ): Outcome = suspendCancellableCoroutine { cont ->
        PluginRuntime.run(
            host = context,
            plugin = plugin,
            query = mapOf("url" to link.url),
            timeoutSec = plugin.timeoutSec
        ) { payload ->
            if (cont.isActive) cont.resume(readOutcome(plugin, link, payload))
        }
    }

    /**
     * payload → [Outcome]。
     *
     * 回调拿到 `null` 只有一个来源：宿主在 [PluginRuntime.run] 里挂的 postDelayed 超时，
     * 所以「宿主超时」与「插件自己报错」能分开（[Outcome.Timeout] vs [Outcome.PluginError]）。
     */
    private fun readOutcome(plugin: PluginManifest, link: DetectedVideoLink, payload: JSONObject?): Outcome {
        if (payload == null) return Outcome.Timeout(plugin.timeoutSec)
        if (payload.optBoolean("ok", false)) {
            val parsed = map(plugin, link, payload)
            return if (parsed != null) Outcome.Success(parsed) else Outcome.NoMedia(payload.optString("notice").trim())
        }
        val error = payload.optJSONObject("error")
        // 少数插件把 code/message 放顶层，或只在 notice 里写一句：按「插件自己的说法」依次兜底
        val code = error?.optString("code").orEmpty().trim().ifBlank { payload.optString("code").trim() }
        val message = error?.optString("message").orEmpty().trim()
            .ifBlank { payload.optString("message").trim() }
            .ifBlank { payload.optString("notice").trim() }
        return Outcome.PluginError(code, message)
    }

    private fun map(plugin: PluginManifest, link: DetectedVideoLink, payload: JSONObject): VideoParseResult? {
        if (!payload.optBoolean("ok", false)) return null

        val meta = payload.optJSONObject("meta") ?: JSONObject()
        val medias = ArrayList<VideoMedia>()
        payload.optJSONArray("media")?.let { arr ->
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val url = m.optString("url")
                if (url.isBlank()) continue
                val kind = when (m.optString("kind", "video")) {
                    "image" -> VideoMediaKind.IMAGE
                    "audio" -> VideoMediaKind.AUDIO
                    else -> VideoMediaKind.VIDEO
                }
                val headers = HashMap<String, String>()
                m.optJSONObject("headers")?.keys()?.forEach { k -> headers[k] = m.optJSONObject("headers")!!.optString(k) }
                val audioHeaders = HashMap<String, String>()
                m.optJSONObject("audioHeaders")?.keys()?.forEach { k ->
                    audioHeaders[k] = m.optJSONObject("audioHeaders")!!.optString(k)
                }
                medias.add(
                    VideoMedia(
                        url = url,
                        kind = kind,
                        fileName = m.optString("name"),
                        isHls = m.optBoolean("isHls", false),
                        headers = headers,
                        quality = m.optString("quality"),
                        audioUrl = m.optString("audioUrl"),
                        audioHeaders = audioHeaders,
                        motionUrl = m.optString("motionUrl"),
                        thumbnail = m.optString("thumbnail")
                    )
                )
            }
        }
        if (medias.isEmpty()) return null

        return VideoParseResult(
            platform = link.platform,
            platformName = if (link.platform == com.mustard.app.data.network.video.VideoPlatform.PLUGIN) plugin.name else "",
            pluginId = plugin.id,
            // 文件名缩写 / 保存文件夹名都由插件自带，宿主不写死任何具体平台：
            //  - meta.fileTag：详细命名的平台缩写（如 heybox / xhs）；插件没给时 PLUGIN 平台回退 meta.platform，其余用内置默认
            //  - meta.folder ：按平台分文件夹保存时的目录名（如 小黑盒）；插件没给时用平台展示名
            platformTag = meta.optString("fileTag").trim().ifBlank {
                if (link.platform == com.mustard.app.data.network.video.VideoPlatform.PLUGIN) meta.optString("platform").trim() else ""
            },
            saveFolder = meta.optString("folder").trim(),
            title = payload.optString("title").ifBlank { meta.optString("title") },
            author = meta.optString("author"),
            authorId = meta.optString("authorId"),
            avatar = meta.optString("avatar"),
            cover = payload.optString("cover").ifBlank { medias.firstOrNull()?.thumbnail.orEmpty() },
            text = meta.optString("text"),
            // 发布时刻：插件在 meta.timestamp 里给 epoch 秒（部分插件给毫秒，这里统一归一到秒）。
            // 没有它，下载文件名与结果页的「发布日期」就是空的（原版解析器每个平台都填了）。
            timestampSeconds = timestampSecondsOf(meta),
            medias = medias,
            notice = payload.optString("notice")
        )
    }

    /**
     * 从插件 meta 里取发布时间并归一到 **秒**。
     *
     * 兼容几种常见写法：timestamp / pubdate / createTime / created_at / time，
     * 数值超过 1e11 视为毫秒（2013 年以后的毫秒时间戳都大于这个量级），整除 1000。
     */
    private fun timestampSecondsOf(meta: JSONObject): Long {
        val keys = listOf(
            "timestamp", "timestampSeconds", "pubdate", "pubDate",
            "createTime", "created_at", "taken_at_timestamp", "time", "date"
        )
        for (k in keys) {
            if (!meta.has(k)) continue
            val raw = meta.opt(k)
            val v = when (raw) {
                is Number -> raw.toLong()
                is String -> raw.trim().toLongOrNull() ?: 0L
                else -> 0L
            }
            if (v <= 0L) continue
            return if (v > 100_000_000_000L) v / 1000L else v
        }
        return 0L
    }
}
