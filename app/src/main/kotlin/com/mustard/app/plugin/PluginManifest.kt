package com.mustard.app.plugin

import org.json.JSONArray
import org.json.JSONObject

/**
 * 插件清单（`plugin.json`）。
 *
 * 两类插件：
 * - [TYPE_MEDIA] 媒体解析：链接 → 媒体列表
 * - [TYPE_DRIVE] 网盘：分享链接 → 文件列表 / 直链
 *
 * 图标：包根目录的 `icon.png`（512×512，可选）。宿主把它显示在账号列表、
 * 插件列表与解析结果里；缺失时 UI 用首字母色块兜底。
 */
data class PluginManifest(
    val id: String,
    val name: String,
    val version: Int,
    val spec: String = "1.0",
    val minApp: String = "2.0.0",
    val type: String = TYPE_MEDIA,
    val description: String = "",
    val match: List<String> = emptyList(),
    val permissions: List<String> = emptyList(),
    val ua: String = "",
    val timeoutSec: Int = 40,
    val icon: String = "icon.png",
    val login: LoginSpec? = null,
    val settings: List<SettingSpec> = emptyList()
) {
    /** 权限是否声明（未声明即拒绝） */
    fun has(perm: String): Boolean =
        permissions.any { it == perm || it.startsWith("$perm:") }

    /** 请求某个域名是否被允许：`request:*.example.com` / `request:example.com` */
    fun allowsHost(host: String): Boolean {
        val h = host.lowercase()
        return permissions.any { p ->
            if (!p.startsWith("request:")) return@any false
            val pattern = p.removePrefix("request:").lowercase()
            when {
                pattern == "*" -> true
                pattern.startsWith("*.") -> h == pattern.removePrefix("*.") || h.endsWith(pattern.removePrefix("*"))
                else -> h == pattern || h.endsWith(".$pattern")
            }
        }
    }

    /** 链接是否由该插件处理 */
    fun matches(url: String): Boolean = match.any { r ->
        runCatching { Regex(r).containsMatchIn(url) }.getOrDefault(false)
    }

    data class LoginSpec(
        val url: String = "",
        val domains: List<String> = emptyList(),
        val cookieDomains: List<String> = emptyList(),
        val ua: String = "",
        val fresh: Boolean = false,
        val script: String = ""
    )

    data class SettingSpec(
        val key: String,
        val label: String,
        val type: String = "switch",     // switch | select | input
        val default: String = "",
        val options: List<Pair<String, String>> = emptyList() // value to label
    )

    companion object {
        const val TYPE_MEDIA = "media"
        const val TYPE_DRIVE = "drive"

        fun parse(json: String): PluginManifest {
            val o = JSONObject(json)
            val login = o.optJSONObject("login")?.let { l ->
                LoginSpec(
                    url = l.optString("url"),
                    domains = l.optJSONArray("domains").toStringList(),
                    cookieDomains = l.optJSONArray("cookieDomains").toStringList(),
                    ua = l.optString("ua"),
                    fresh = l.optBoolean("fresh", false),
                    script = l.optString("script")
                )
            }
            val settings = ArrayList<SettingSpec>()
            o.optJSONArray("settings")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    val options = ArrayList<Pair<String, String>>()
                    s.optJSONArray("options")?.let { opts ->
                        for (j in 0 until opts.length()) {
                            val op = opts.optJSONObject(j) ?: continue
                            options.add(op.optString("value") to op.optString("label", op.optString("value")))
                        }
                    }
                    settings.add(
                        SettingSpec(
                            key = s.optString("key"),
                            label = s.optString("label", s.optString("key")),
                            type = s.optString("type", "switch"),
                            default = s.optString("default"),
                            options = options
                        )
                    )
                }
            }
            return PluginManifest(
                id = o.optString("id"),
                name = o.optString("name", o.optString("id")),
                version = o.optInt("version", 1),
                spec = o.optString("spec", "1.0"),
                minApp = o.optString("minApp", "2.0.0"),
                type = o.optString("type", TYPE_MEDIA),
                description = o.optString("description"),
                match = o.optJSONArray("match").toStringList(),
                permissions = o.optJSONArray("permissions").toStringList(),
                ua = o.optString("ua"),
                timeoutSec = o.optInt("timeoutSec", 40),
                icon = o.optString("icon", "icon.png"),
                login = login,
                settings = settings
            )
        }

        private fun JSONArray?.toStringList(): List<String> {
            if (this == null) return emptyList()
            return (0 until length()).mapNotNull { optString(it).takeIf { s -> s.isNotBlank() } }
        }
    }
}
