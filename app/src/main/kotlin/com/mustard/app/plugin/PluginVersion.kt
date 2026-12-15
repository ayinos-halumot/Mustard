package com.mustard.app.plugin

import org.json.JSONObject
import java.math.BigInteger

/**
 * 插件版本号：语义化 **`大.次.小`**（如 `1.11.0`）或测试版 **`大.次.小-devN`**（如 `1.12.0-dev3`，
 * N 为正整数）。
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
 * 先比 `大.次.小` 三段数字（缺段补 0，非数字段按 0）；核心版本相同时正式版高于测试版，
 * 两个测试版按 dev 后的数字做数值比较（`dev10 > dev2`）。`v` / `V` 前缀被忽略；
 * 只有规范的小写 `-devN` 会保留并参与预发布比较，`-beta`、`-dev0`、`-dev` 等无效后缀丢弃。
 *
 * [PluginHostContract.compare] 仍只比三段核心版本（供 `minApp` 使用），不调用它做插件版本比较。
 */
object PluginVersion {

    /** 清单里没写 `version` 时的兜底 */
    const val INITIAL = "1.0.0"

    /** 规范测试版后缀：小写 dev + 正整数（无前导零） */
    private val DEV_SUFFIX = Regex("^dev([1-9][0-9]*)$")

    /**
     * 归一成 `大.次.小` 或 `大.次.小-devN`：
     * - 旧的整数 `N`（数字，或 `"11"` 这种纯数字字符串）→ `1.N.0`
     * - `1.11` → `1.11.0`；`v1.11.0` → `1.11.0`；空 → [INITIAL]
     * - `1.12.0-dev3` → 保留 `-dev3`；`-beta` / `-dev0` 等非规范后缀丢弃
     * - 非数字段按 0（`1.x.3` → `1.0.3`），任何输入都不抛异常
     */
    fun normalize(raw: String?): String {
        val s = raw?.trim().orEmpty()
            .removePrefix("v").removePrefix("V")
            .substringBefore('+')
            .trim()
        if (s.isEmpty()) return INITIAL
        val dash = s.indexOf('-')
        val coreRaw = (if (dash >= 0) s.substring(0, dash) else s).trim()
        val suffix = if (dash >= 0) s.substring(dash + 1) else ""
        if (coreRaw.isEmpty()) return INITIAL
        if (coreRaw.all { it in '0'..'9' }) {
            // 旧整数版本 N → 1.N.0（迁移基线，见类注释）
            val n = coreRaw.toIntOrNull() ?: return INITIAL
            return "1.$n.0"
        }
        val seg = coreRaw.split('.').map { part -> part.takeWhile { it in '0'..'9' }.toIntOrNull() ?: 0 }
        val major = seg.getOrElse(0) { 0 }
        val minor = seg.getOrElse(1) { 0 }
        val patch = seg.getOrElse(2) { 0 }
        val core = "$major.$minor.$patch"
        val dev = DEV_SUFFIX.matchEntire(suffix)?.groupValues?.get(1) ?: return core
        return "$core-dev$dev"
    }

    /** 是否是旧整数写法（纯数字）；归一是 [normalize] 的事，这里只用于提示 / 日志 */
    fun isLegacy(raw: String?): Boolean {
        val s = raw?.trim()?.removePrefix("v")?.removePrefix("V").orEmpty()
        return s.isNotEmpty() && s.all { it in '0'..'9' }
    }

    /** 归一后是否带有效的 `-devN` 测试版后缀 */
    fun isDev(raw: String?): Boolean = normalize(raw).contains('-')

    /** 去掉测试版后缀后的核心版本（`1.12.0-dev3` → `1.12.0`） */
    fun baseVersion(raw: String?): String = normalize(raw).substringBefore('-')

    /** 语义化比较：`a > b` → 1，`a == b` → 0，`a < b` → -1（两边先归一，支持 -devN） */
    fun compare(a: String?, b: String?): Int {
        val x = parseNormalized(normalize(a))
        val y = parseNormalized(normalize(b))
        val n = maxOf(x.core.size, y.core.size)
        for (i in 0 until n) {
            val d = x.core.getOrElse(i) { 0 }.compareTo(y.core.getOrElse(i) { 0 })
            if (d != 0) return if (d < 0) -1 else 1
        }
        val xDev = x.dev
        val yDev = y.dev
        return when {
            xDev == null && yDev == null -> 0
            xDev == null -> 1 // 同核心版本：正式版 > 测试版
            yDev == null -> -1
            else -> xDev.compareTo(yDev) // dev10 > dev2，不用字典序
        }
    }

    private data class Parsed(val core: List<Int>, val dev: BigInteger?)

    /** 只解析 [normalize] 产出的规范串，因此 dev 后的数字一定可以转成 BigInteger */
    private fun parseNormalized(normalized: String): Parsed {
        val dash = normalized.indexOf('-')
        val corePart = if (dash >= 0) normalized.substring(0, dash) else normalized
        val core = corePart.split('.').map { it.toIntOrNull() ?: 0 }
        val dev = if (dash >= 0) {
            normalized.substring(dash + 1).removePrefix("dev").toBigIntegerOrNull()
        } else {
            null
        }
        return Parsed(core, dev)
    }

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
