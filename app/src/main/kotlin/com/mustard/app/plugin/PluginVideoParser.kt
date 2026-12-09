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

    suspend fun parse(
        context: Context,
        plugin: PluginManifest,
        link: DetectedVideoLink
    ): VideoParseResult? = suspendCancellableCoroutine { cont ->
        PluginRuntime.run(
            host = context,
            plugin = plugin,
            query = mapOf("url" to link.url),
            timeoutSec = plugin.timeoutSec
        ) { payload ->
            if (cont.isActive) cont.resume(payload?.let { map(plugin, link, it) })
        }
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
            title = payload.optString("title").ifBlank { meta.optString("title") },
            author = meta.optString("author"),
            authorId = meta.optString("authorId"),
            cover = payload.optString("cover").ifBlank { medias.firstOrNull()?.thumbnail.orEmpty() },
            medias = medias,
            notice = payload.optString("notice")
        )
    }
}
