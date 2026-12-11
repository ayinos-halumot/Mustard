package com.mustard.app.plugin

import android.content.Context
import java.net.URI

/**
 * 插件包的**安装来源**记录，以及「自带登录页」的来源白名单。
 *
 * 为什么需要单独记一份：安装流程（[PluginRepo.install] / 文件选择器 / assets 内置包）只把
 * `plugin.json` 里声明的东西落进 [PluginStore]，**来源库地址从来没被保存过** ——
 * 而「插件自带登录页」属于插件作者提供的可执行界面，必须只对官方库来源开放。
 * 所以这里在**从来源库安装成功后**记一行 `插件 id → index.json 地址`，由 [PluginLoginPage] 用来判定。
 *
 * 存储：SharedPreferences `plugin_origin`，键 `source:<插件 id>`，值是安装时那个 index.json 的 URL。
 *
 * ★ **查不到记录 = 不允许**（老版本装的插件、从文件装的插件都没有记录）：
 *   「校验不了」不等于「允许」，与登录引擎的域名闸门口径一致（[PluginGenericLogin]）。
 */
object PluginOrigin {

    private const val PREFS = "plugin_origin"
    private const val KEY_PREFIX = "source:"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 记下「这个插件是从哪个 index.json 装来的」（只在来源库安装成功后调用） */
    fun record(context: Context, pluginId: String, sourceUrl: String) {
        val id = pluginId.trim()
        val src = sourceUrl.trim()
        if (id.isBlank() || src.isBlank()) return
        prefs(context).edit().putString(KEY_PREFIX + id, src).apply()
    }

    /** 卸载时清掉来源记录（插件都不在了，留着只会让重装后的来源判断产生歧义） */
    fun forget(context: Context, pluginId: String) {
        val id = pluginId.trim()
        if (id.isBlank()) return
        prefs(context).edit().remove(KEY_PREFIX + id).apply()
    }

    /** 安装来源（index.json 地址）；没有记录返回空串 */
    fun sourceOf(context: Context, pluginId: String): String =
        prefs(context).getString(KEY_PREFIX + pluginId.trim(), "").orEmpty()

    /**
     * 是否来自「Mustard 官方库」。
     *
     * 判定（逐层收紧，任一层不满足就是「不是官方」）：
     * 1. 有来源记录 —— 没有记录直接 false（老插件 / 文件安装 / 测试包都算「来源未知」）；
     * 2. 来源与 [PluginRepo.DEFAULT_INDEX] **同一主机**；
     * 3. 能解析出仓库标识时，还必须与官方库**同一个仓库**
     *    （`cdn.jsdelivr.net/gh/<owner>/<repo>` 与 `raw.githubusercontent.com/<owner>/<repo>` 两种形态）。
     *
     * 第 3 条比「同主机」更紧一点：jsDelivr 上任何人都能挂 index.json，只按主机算等于把限制放开给所有人。
     * 解析不出仓库标识（例如官方库换了 CDN 形态）时退化到第 2 条，不把官方库自己挡在门外。
     */
    fun fromOfficialLibrary(context: Context, pluginId: String): Boolean {
        val source = sourceOf(context, pluginId)
        if (source.isBlank()) return false
        val officialHost = hostOf(PluginRepo.DEFAULT_INDEX) ?: return false
        val sourceHost = hostOf(source) ?: return false
        if (sourceHost != officialHost) return false
        val officialRepo = repoKeyOf(PluginRepo.DEFAULT_INDEX)
        val sourceRepo = repoKeyOf(source)
        if (officialRepo == null || sourceRepo == null) return true
        return sourceRepo == officialRepo
    }

    private fun hostOf(raw: String): String? =
        runCatching { URI(raw.trim()).host }.getOrNull()
            ?.lowercase()
            ?.takeIf { it.isNotBlank() }

    /**
     * `<owner>/<repo>` 形态的仓库标识：
     * - `https://cdn.jsdelivr.net/gh/<owner>/<repo>@<ref>/…`
     * - `https://raw.githubusercontent.com/<owner>/<repo>/<ref>/…`
     *
     * 其它形态返回 null（由调用方退化到「同主机」判定）。
     */
    private fun repoKeyOf(raw: String): String? {
        val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return null
        val segs = uri.path.orEmpty().trim('/').split('/').filter { it.isNotBlank() }
        return when (uri.host?.lowercase()) {
            "cdn.jsdelivr.net" -> {
                val owner = segs.getOrNull(1)
                val repo = segs.getOrNull(2)?.substringBefore('@')
                if (segs.getOrNull(0) == "gh" && owner != null && !repo.isNullOrBlank()) {
                    "${owner.lowercase()}/${repo.lowercase()}"
                } else null
            }

            "raw.githubusercontent.com" -> {
                val owner = segs.getOrNull(0)
                val repo = segs.getOrNull(1)
                if (owner != null && !repo.isNullOrBlank()) "${owner.lowercase()}/${repo.lowercase()}" else null
            }

            else -> null
        }
    }
}
