package com.mustard.app.plugin

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 插件登录态：**多账号**，每个插件各自一份账号表。
 *
 * 存储结构（SharedPreferences `plugin_accounts`，键 = 插件 id）：
 * ```json
 * { "active": "<accountId>", "accounts": [
 *     { "id": "...", "label": "账号1", "cookie": "...", "extra": "{...}" }
 * ]}
 * ```
 *
 * - 插件发请求时宿主持有 [cookieForActive]，插件侧无感（`session` 权限）
 * - 备份/恢复走 [exportAll] / [importAll]（与认证备份同一个字段，向后兼容旧的单账号字符串）
 */
object PluginAccounts {

    private const val PREFS = "plugin_accounts"

    data class Account(
        val id: String,
        val label: String,
        val cookie: String = "",
        val extra: String = ""
    )

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun accounts(context: Context, pluginId: String): List<Account> {
        val raw = prefs(context).getString(pluginId, null) ?: return emptyList()
        return runCatching {
            val o = JSONObject(raw)
            val arr = o.optJSONArray("accounts") ?: JSONArray()
            (0 until arr.length()).mapNotNull { i ->
                val a = arr.optJSONObject(i) ?: return@mapNotNull null
                Account(
                    id = a.optString("id").ifBlank { UUID.randomUUID().toString() },
                    label = a.optString("label", "账号"),
                    cookie = a.optString("cookie"),
                    extra = a.optString("extra")
                )
            }
        }.getOrDefault(emptyList())
    }

    fun activeId(context: Context, pluginId: String): String {
        val raw = prefs(context).getString(pluginId, null) ?: return ""
        return runCatching { JSONObject(raw).optString("active") }.getOrDefault("")
    }

    fun active(context: Context, pluginId: String): Account? {
        val list = accounts(context, pluginId)
        if (list.isEmpty()) return null
        val id = activeId(context, pluginId)
        return list.firstOrNull { it.id == id } ?: list.first()
    }

    fun save(context: Context, pluginId: String, list: List<Account>, active: String) {
        val arr = JSONArray()
        list.forEach { a ->
            arr.put(
                JSONObject()
                    .put("id", a.id)
                    .put("label", a.label)
                    .put("cookie", a.cookie)
                    .put("extra", a.extra)
            )
        }
        prefs(context).edit()
            .putString(pluginId, JSONObject().put("active", active).put("accounts", arr).toString())
            .apply()
    }

    /** 新增或更新账号；返回账号 id */
    fun upsert(context: Context, pluginId: String, account: Account): String {
        val list = accounts(context, pluginId).toMutableList()
        val idx = list.indexOfFirst { it.id == account.id }
        if (idx >= 0) list[idx] = account else list.add(account)
        val active = activeId(context, pluginId).ifBlank { account.id }
        save(context, pluginId, list, active)
        return account.id
    }

    fun remove(context: Context, pluginId: String, accountId: String) {
        val list = accounts(context, pluginId).filterNot { it.id == accountId }
        val active = activeId(context, pluginId)
        save(context, pluginId, list, if (active == accountId) (list.firstOrNull()?.id ?: "") else active)
    }

    fun setActive(context: Context, pluginId: String, accountId: String) {
        save(context, pluginId, accounts(context, pluginId), accountId)
    }

    fun clear(context: Context, pluginId: String) {
        prefs(context).edit().remove(pluginId).apply()
    }

    /** 当前生效账号的 Cookie（插件请求时宿主自动带） */
    fun cookieForActive(context: Context, pluginId: String): String =
        active(context, pluginId)?.cookie.orEmpty()

    // ---------------- 备份 ----------------

    /** 导出：插件 id → 账号表 JSON（与旧版单账号字符串兼容） */
    fun exportAll(context: Context): Map<String, String> {
        val out = HashMap<String, String>()
        prefs(context).all.forEach { (k, v) -> if (v is String && v.isNotBlank()) out[k] = v }
        return out
    }

    fun importAll(context: Context, data: Map<String, String>): Int {
        val e = prefs(context).edit()
        var n = 0
        data.forEach { (pluginId, raw) ->
            // 旧格式：直接是 session 的 JSON（没有 accounts 字段）→ 包成单账号
            val normalized = runCatching {
                val o = JSONObject(raw)
                if (o.has("accounts")) raw
                else JSONObject()
                    .put("active", "legacy")
                    .put(
                        "accounts", JSONArray().put(
                            JSONObject()
                                .put("id", "legacy")
                                .put("label", "导入的账号")
                                .put("cookie", o.optString("cookie"))
                                .put("extra", raw)
                        )
                    )
                    .toString()
            }.getOrDefault(raw)
            e.putString(pluginId, normalized)
            n++
        }
        e.apply()
        return n
    }
}
