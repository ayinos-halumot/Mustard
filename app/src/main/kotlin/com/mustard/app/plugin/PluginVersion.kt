package com.mustard.app.plugin

import org.json.JSONObject

/**
 * 插件版本号：语义化 **`大.次.小`**（如 `1.11.0`）。
 *
 * 三段含义（作者按此递增；宿主只做数值比较，不校验递增是否「合理」）：
 * - **大版本**：大幅改动 —— UI 重做、底层重构、契约用法整体换掉；
 * - **次版本**：功能添加 —— 支持新的链接形态、新设置项、新接口；
 * - **小版本**：bug 修复 —— 行为不变，结果更对。
 *
 * ### 兼容旧的整数版本
 *
 * 早期 `plugin.json` 的 `version` 是整数 `N`（`1`、`6`、`11` …）。读取时一律归一成
 * **`1.N.0`**（`11` 变成 `1.11.0`，`6` 变成 `1.6.0`）：已装旧版的设备本地清单还是整数，
 * 若直接按大小比，`1.11.0` 会「小于」`11`，这批设备就永远收不到更新。
 * 归一之后新老版本号落在同一坐标系里，`1.11.0` 与 `1.11.0` 相等才是「已是最新」。
 *
 * ### 比较规则
 *
 * 用 [PluginHostContract.compare] 的口径：只比 `大.次.小` 三段数字、缺段补 0、
 * 容忍 `v` / `V` 前缀，`-beta` / `+build` 这类尾巴不参与比较，非数字段按 0 处理（不抛异常）。
 */
object PluginVersion {

    /** 清单里没写 `version` 时的兜底 */
    const val INITIAL = "1.0.0"

    /**
     * 归一成 `大.次.小`：
     * - 旧的整数 `N`（数字，或 `"11"` 这种纯数字字符串）→ `1.N.0`
     * - `1.11` → `1.11.0`；`v1.11.0` → `1.11.0`；空 → [INITIAL]
     * - 非数字段按 0（`1.x.3` → `1.0.3`），任何输入都不抛异常
     */
    fun normalize(raw: String?): String {
        val s = raw?.trim().orEmpty()
            .removePrefix("v").removePrefix("V")
            .substringBefore('+')
            .substringBefore('-')
            .trim()
        if (s.isEmpty()) return INITIAL
        if (s.all { it in '0'..'9' }) {
            // 旧整数版本 N → 1.N.0（迁移基线，见类注释）
            val n = s.toIntOrNull() ?: return INITIAL
            return "1.$n.0"
        }
        val seg = s.split('.').map { part -> part.takeWhile { it in '0'..'9' }.toIntOrNull() ?: 0 }
        val major = seg.getOrElse(0) { 0 }
        val minor = seg.getOrElse(1) { 0 }
        val patch = seg.getOrElse(2) { 0 }
        return "$major.$minor.$patch"
    }

    /** 是否是旧整数写法（纯数字）；归一是 [normalize] 的事，这里只用于提示 / 日志 */
    fun isLegacy(raw: String?): Boolean {
        val s = raw?.trim()?.removePrefix("v")?.removePrefix("V").orEmpty()
        return s.isNotEmpty() && s.all { it in '0'..'9' }
    }

    /** 语义化比较：`a > b` → 1，`a == b` → 0，`a < b` → -1（两边先归一） */
    fun compare(a: String?, b: String?): Int =
        PluginHostContract.compare(normalize(a), normalize(b))

    /** `a` 是否比 `b` 新（= 该提示更新） */
    fun isNewer(a: String?, b: String?): Boolean = compare(a, b) > 0

    /**
     * 从 `plugin.json` / `index.json` 读 `version`：数字与字符串都认，统一归一。
     *
     * `org.json` 对 `optInt` / `optString` 的处理各家实现不完全一致（有的只认 String），
     * 所以先取原始值再 `toString()`，与 [PluginManifest.parse] 里其它标量字段同一口径。
     */
    fun fromJson(o: JSONObject, key: String = "version"): String {
        val v = o.opt(key)
        if (v == null || v == JSONObject.NULL) return INITIAL
        return normalize(v.toString())
    }
}
