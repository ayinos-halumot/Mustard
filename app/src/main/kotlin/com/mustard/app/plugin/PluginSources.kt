package com.mustard.app.plugin

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** 一个来源库（用户添加的 index.json） */
data class PluginSource(
    val url: String,
    val name: String = "",
    val enabled: Boolean = true,
    val lastCheckAt: Long = 0L,
    /** 上次刷新时库内插件数量；0 = 未刷新过 */
    val count: Int = 0
) {
    /** 卡片标题：优先自定义名，其次 index.json 名，最后域名 */
    fun title(): String = name.ifBlank { url.substringAfter("//").substringBefore("/") }
}

/**
 * 来源库管理（持久化在 SharedPreferences 的 JSON 数组里）。
 *
 * 兼容旧数据：早期只存 URL 字符串数组，读到字符串就当成「未命名、启用中」的来源。
 */
object PluginSources {

    private const val PREFS = "plugin_sources"
    private const val KEY = "list"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun all(context: Context): List<PluginSource> {
        val raw = prefs(context).getString(KEY, null)
        if (raw.isNullOrBlank()) {
            val seed = listOf(PluginSource(PluginRepo.DEFAULT_INDEX, "Mustard 官方库"))
            save(context, seed)
            return seed
        }
        val list = runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val el = arr.opt(i)
                when (el) {
                    is String -> if (el.isBlank()) null else PluginSource(el)
                    is JSONObject -> PluginSource(
                        url = el.optString("url"),
                        name = el.optString("name"),
                        enabled = el.optBoolean("enabled", true),
                        lastCheckAt = el.optLong("lastCheckAt", 0),
                        count = el.optInt("count", 0)
                    )
                    else -> null
                }
            }.filter { it.url.isNotBlank() }
        }.getOrDefault(emptyList())
        // 迁移：jsDelivr 有 12h 缓存（会出现「库里已 22 个、客户端只剩 8 个」），
        // 换成无缓存的 raw 地址，用户无需手动改来源。
        val legacy = "https://cdn.jsdelivr.net/gh/ayinos-halumot/Mustard-Plugins@main/dist/index.json"
        if (list.none { it.url == legacy }) return list
        val migrated = list.map { if (it.url == legacy) it.copy(url = PluginRepo.DEFAULT_INDEX, count = 0, lastCheckAt = 0) else it }
        save(context, migrated)
        return migrated
    }

    fun save(context: Context, list: List<PluginSource>) {
        val arr = JSONArray()
        list.forEach { s ->
            arr.put(
                JSONObject()
                    .put("url", s.url)
                    .put("name", s.name)
                    .put("enabled", s.enabled)
                    .put("lastCheckAt", s.lastCheckAt)
                    .put("count", s.count)
            )
        }
        prefs(context).edit().putString(KEY, arr.toString()).apply()
    }

    fun add(context: Context, url: String, name: String = "") {
        val list = all(context).toMutableList()
        if (list.none { it.url == url }) list.add(PluginSource(url, name))
        save(context, list)
    }

    fun remove(context: Context, url: String) {
        save(context, all(context).filterNot { it.url == url })
    }

    fun rename(context: Context, url: String, name: String) {
        save(context, all(context).map { if (it.url == url) it.copy(name = name) else it })
    }

    fun setEnabled(context: Context, url: String, enabled: Boolean) {
        save(context, all(context).map { if (it.url == url) it.copy(enabled = enabled) else it })
    }

    fun touch(context: Context, url: String, count: Int) {
        save(
            context,
            all(context).map {
                if (it.url == url) it.copy(lastCheckAt = System.currentTimeMillis(), count = count) else it
            }
        )
    }
}
