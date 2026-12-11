package com.mustard.app.plugin

import android.content.Context
import com.mustard.app.R
import com.mustard.app.util.AppStrings
import org.json.JSONObject
import java.util.UUID

/**
 * 插件自带登录页（`login.mode = "page"`）的宿主侧逻辑：**能不能用** + **怎么落库**。
 *
 * 分两块：
 * 1. [access]：来源白名单（只放行 Mustard 官方库来源，见 [PluginOrigin]）与页面路径合法性；
 * 2. [save]：把页面交回（或宿主抓取）的 Cookie + extra 写成账号 —— 落库链条**复用**
 *    [PluginGenericLogin] 已有的 `saveWeb` / `saveCookie`（它们内部走 `persist`：
 *    主键复用、extra 合并、双写原版账号表），这里**不重写**那套逻辑。
 *
 * ★ 页面本体的加载、JS 桥与界面在 [PluginLoginWebActivity]。
 */
object PluginLoginPage {

    /** 清单没写 `login.page` 时的默认页面 */
    const val DEFAULT_PAGE = "login.html"

    /** 自带登录页的可用性判定 */
    enum class Access {
        /** 可以用 */
        OK,

        /** 清单没声明 `login`，或 `login.mode` 不是 `page` */
        NOT_PAGE,

        /** 是 `page` 模式，但 `login.page` 不像一个插件包内的 HTML 相对路径 */
        PAGE_MISSING,

        /** 来源不是 Mustard 官方库（含「查不到来源」） */
        SOURCE_DENIED
    }

    fun access(context: Context, plugin: PluginManifest): Access {
        val spec = plugin.login ?: return Access.NOT_PAGE
        if (spec.mode != PluginLoginMode.PAGE) return Access.NOT_PAGE
        if (!isAllowedPage(spec.page)) return Access.PAGE_MISSING
        return if (PluginOrigin.fromOfficialLibrary(context, plugin.id)) Access.OK else Access.SOURCE_DENIED
    }

    /** 实际要加载的页面路径（相对插件包根目录） */
    fun pageFile(spec: PluginManifest.LoginSpec): String {
        val raw = spec.page.trim().ifBlank { DEFAULT_PAGE }
        return raw.trimStart('/')
    }

    /**
     * 页面路径是否合法：**只接受插件包内的 HTML 相对路径**。
     *
     * 拒绝：绝对路径、`..` 上跳、带协议（`http://`）或查询串 —— 这些都会让「自带登录页」
     * 变成「任意文件 / 任意站点加载」，而页面是按 HTML 注入宿主的桥的。
     */
    fun isAllowedPage(raw: String): Boolean {
        val p = raw.trim().ifBlank { DEFAULT_PAGE }
        if (p.startsWith("/") || p.startsWith("\\")) return false
        if (p.contains("..")) return false
        if (p.contains("://")) return false
        if (p.contains('?') || p.contains('#')) return false
        val lower = p.lowercase()
        return lower.endsWith(".html") || lower.endsWith(".htm")
    }

    /**
     * 把页面的登录态写成账号。
     *
     * @param cookie 宿主从 CookieManager 抓到的整串（页面也可以自己用 `loginDone.cookie` 给一份，由调用方定优先级）
     * @param extra  页面用 `loginDone.extra` 交回的额外凭证（token / deviceId / nickname 之类）
     *
     * 落库路径按配置自动选，**都复用引擎**：
     * - `login.web.url`（或老段 `login.url`）的主机在 `request:` 白名单里 → [PluginGenericLogin.saveWeb]：
     *   完整语义（Cookie + extra 合并 + 双写原版账号表）；页面路径本身在 `mustard.local`，
     *   不参与这道校验；
     * - 否则有 Cookie → 先把 extra 并进**当前账号**，再 [PluginGenericLogin.saveCookie]
     *   （`persist` 读的是当前账号的 extra，所以合并必须在它之前发生，这一步只是把合并结果放进存储层）；
     * - 只剩 extra（登录态在 localStorage 的令牌型平台）→ 直接并进当前账号。
     *
     * ★ 必须在**后台线程**调用（里面有 SharedPreferences / Room 写入）。
     */
    suspend fun save(
        context: Context,
        plugin: PluginManifest,
        spec: PluginManifest.LoginSpec,
        cookie: String,
        extra: Map<String, String>
    ): PluginGenericLogin.Outcome {
        val cookieText = cookie.trim()
        val extraObject = JSONObject()
        extra.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) extraObject.put(k, v) }

        if (cookieText.isBlank() && extraObject.length() == 0) {
            return PluginGenericLogin.Outcome(false, AppStrings.get(R.string.lg_no_login_state))
        }

        if (PluginGenericLogin.webEntryAllowed(plugin)) {
            return PluginGenericLogin.saveWeb(context, plugin, cookieText, extra)
        }

        if (cookieText.isNotBlank()) {
            if (extraObject.length() > 0) mergeIntoActive(context, plugin, extraObject)
            return PluginGenericLogin.saveCookie(context, plugin, cookieText)
        }

        mergeIntoActive(context, plugin, extraObject)
        return PluginGenericLogin.Outcome(true)
    }

    /**
     * 把 extra 并进**当前生效账号**（没有账号就建一个空的）。
     *
     * 只做「读 → 合并 → 写回同一行」，账号主键与 label 沿用既有账号；
     * 真正决定落库的那一步仍然交给引擎（`saveCookie` / `saveWeb` → `persist`）。
     */
    private fun mergeIntoActive(context: Context, plugin: PluginManifest, extra: JSONObject) {
        val existing = PluginAccounts.active(context, plugin.id)
        val merged = runCatching { JSONObject(existing?.extra.orEmpty()) }.getOrDefault(JSONObject())
        extra.keys().forEach { key ->
            val value = extra.optString(key)
            if (key.isNotBlank() && value.isNotBlank()) merged.put(key, value)
        }
        val fallbackLabel = AppStrings.get(R.string.lg_generic_account_label_for, plugin.name).ifBlank { plugin.name }
        val id = existing?.id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        PluginAccounts.upsert(
            context,
            plugin.id,
            PluginAccounts.Account(
                id = id,
                label = existing?.label?.takeIf { it.isNotBlank() } ?: fallbackLabel,
                cookie = existing?.cookie.orEmpty(),
                extra = merged.toString()
            )
        )
        PluginAccounts.setActive(context, plugin.id, id)
    }
}
