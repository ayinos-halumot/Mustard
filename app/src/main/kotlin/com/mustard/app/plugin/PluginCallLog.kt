package com.mustard.app.plugin

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 插件最近调用记录（最小版）：每个插件一个 20 条的环形缓冲。
 *
 * 记什么：`时间 / 动作 / 耗时 / 错误码`。动作只有四类，与宿主的调用入口一一对应：
 * - `url`     ：媒体解析（`PluginRuntime.run` 带 `?url=`，无 `action`）
 * - `list`    ：网盘 `?action=list`
 * - `direct`  ：网盘 `?action=direct`
 * - `setting` ：设置按钮 `?action=setting&key=…`
 *
 * 只存在内存里（进程结束即清空）：这是排障用的「刚刚发生了什么」，
 * 不是审计日志，没必要落盘，也不该让用户以为被长期记录。
 * 记录点是唯一的（[PluginRuntime.run]），所以四类动作不会有人漏记。
 */
object PluginCallLog {

    /** 每个插件保留多少条 */
    const val CAPACITY = 20

    const val ACTION_URL = "url"
    const val ACTION_LIST = "list"
    const val ACTION_DIRECT = "direct"
    const val ACTION_SETTING = "setting"

    data class Entry(
        val time: Long,
        val action: String,
        val durationMs: Long,
        /** 空串 = 这次调用没报错 */
        val code: String
    ) {
        fun timeText(): String = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(time))
        fun actionText(): String = when (action) {
            ACTION_URL -> "解析"
            ACTION_LIST -> "列表"
            ACTION_DIRECT -> "直链"
            ACTION_SETTING -> "设置"
            else -> action
        }
        fun durationText(): String = if (durationMs >= 1000L) "${durationMs / 1000}.${(durationMs % 1000) / 100}s" else "${durationMs}ms"
        fun resultText(): String = if (code.isBlank()) "OK" else code
    }

    private val buckets = ConcurrentHashMap<String, ArrayDeque<Entry>>()

    /** 记一条（新 → 旧：头部是最新的） */
    fun record(pluginId: String, action: String, durationMs: Long, errorCode: String) {
        if (pluginId.isBlank()) return
        val bucket = buckets.getOrPut(pluginId) { ArrayDeque(CAPACITY) }
        synchronized(bucket) {
            bucket.addFirst(Entry(System.currentTimeMillis(), action, durationMs, errorCode.trim()))
            while (bucket.size > CAPACITY) bucket.removeLast()
        }
    }

    /** 按时间倒序取最近调用（最多 [CAPACITY] 条） */
    fun recent(pluginId: String): List<Entry> {
        val bucket = buckets[pluginId] ?: return emptyList()
        synchronized(bucket) { return bucket.toList() }
    }

    fun clear(pluginId: String) {
        buckets.remove(pluginId)
    }

    /** 卸载插件时一起清掉，避免同名 id 重新装上后看到上一份的记录 */
    fun forget(pluginId: String) = clear(pluginId)

    // ---------------- 记录点辅助 ----------------

    /** 从插件 payload 里取错误码：`null`（宿主超时）→ `E_TIMEOUT`；`ok:true` → 空串 */
    fun errorCodeOf(payload: org.json.JSONObject?): String {
        if (payload == null) return "E_TIMEOUT"
        if (payload.optBoolean("ok", false)) return ""
        val nested = payload.optJSONObject("error")?.optString("code").orEmpty()
        if (nested.isNotBlank()) return nested
        val legacy = payload.optString("__error").orEmpty()
        if (legacy.isNotBlank()) return legacy
        return payload.optString("code").orEmpty()
    }
}
