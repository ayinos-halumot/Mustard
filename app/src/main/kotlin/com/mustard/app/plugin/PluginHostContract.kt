package com.mustard.app.plugin

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 宿主 ↔ 插件的**契约闸门**：版本门 + 能力自证 + 错误码文案。
 *
 * 三件事集中在这里，避免每隔一类插件就靠「发新 APK」来对齐：
 * 1. [caps]：插件可以问宿主「你是谁、你会什么」（`mustard.caps()`），不用靠试探；
 * 2. [satisfies]：安装时用 `plugin.json` / `index.json` 的 `minApp` 做 `>=` 判定，不满足直接拒绝安装；
 * 3. [readableError]：把 `E_UNSUPPORTED_HOST` 这类宿主侧错误码翻成用户看得懂的话。
 *
 * ### 版本比较规则（`>=` 判定）
 *
 * - 只比较**主.次.修订**三段数字：`v` 前缀、`+build` 元数据一律忽略，缺段按 0 补齐
 *   （`2.0` == `2.0.0`，`2.0.0.1` > `2.0.0`）。
 * - **预发布标识（`-devN` / `-beta`）不参与比较**。这不是偷懒：宿主当前是 `2.0.0-dev1`，
 *   而插件库里的 22 个插件**全部**写着 `minApp: "2.0.0"`；按严格 SemVer，`2.0.0-dev1 < 2.0.0`
 *   会把它们无一例外挡在门外。`-devN` 只是构建标签，契约与 `2.0.0` 相同，所以按「同版本」处理。
 * - `minApp` 不填 / 留空 = **不限制**（老清单的常态）。
 */
object PluginHostContract {

    /** 契约版本：宿主能力集合发生**不兼容**变化时才 +1（加能力不算） */
    const val SPEC = 1

    /** 取不到 versionName 时的兜底（只在极早期初始化失败时用得上） */
    const val FALLBACK_VERSION = "2.0.0"

    /**
     * 宿主当前提供的插件 API 全表（`mustard.caps()` 的 `apis`）。
     *
     * 新增 API 一律往这里加；插件可以先查这张表再决定走哪条路，
     * 而不是「调一下、拿到 E_BRIDGE 猜是不是网络挂了」。
     */
    val APIS: List<String> = listOf(
        "request",        // mustard.request
        "request.base64", // request({as:'base64'}) → 二进制/验证码图按 base64 回传
        "request.charset",// request({charset:'gbk'}) → 按指定编码解码（GBK 站点）
        "request.retry",  // request({retry:{times,backoffMs}}) → 仅对 5xx/超时重试
        "request.private",// request({allowPrivate:true}) → 需 private 权限，默认拦私网
        "batch",          // mustard.batch
        "kv",             // mustard.kv.*
        "eval",           // mustard.webviewEval
        "eval.ua",        // webviewEval({ua}) → 覆盖 UA（客户端提示同步）
        "eval.waitFor",   // webviewEval({waitFor:{selector,js,ms}}) → 等条件再执行
        "eval.hook",      // webviewEval({hook:{urlPattern}}) → 抓页面自身 XHR/fetch 响应体
        "eval.cookies",   // webviewEval 结果里带 cookies
        "eval.cookieInject", // webviewEval({cookie,cookies}) → 加载前把 Cookie 写进 CookieManager
        "web",            // mustard.openWeb
        "cookies",        // mustard.cookies({domain}) → 读 CookieManager
        "download",       // mustard.download
        "download.merge", // download({mergeAudioUrl,mergeAudioHeaders,audioOnly,motionUrl})
        "progress",       // mustard.progress
        "onCancel",       // mustard.onCancel
        "session.save",   // mustard.session.save（会话回写）
        "setting.action"  // settings[].type="button" → 宿主用 ?action=setting 跑插件
    )

    /** 宿主当前版本号（`PackageInfo.versionName`，与「关于」页同源） */
    fun appVersion(context: Context): String =
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull()?.trim()?.takeIf { it.isNotBlank() } ?: FALLBACK_VERSION

    /** `mustard.caps()` 的返回体：`{ok:true, app:"2.0.0-dev1", spec:1, apis:[...]}` */
    fun caps(context: Context): JSONObject {
        val apis = JSONArray()
        APIS.forEach { apis.put(it) }
        return JSONObject()
            .put("ok", true)
            .put("app", appVersion(context))
            .put("spec", SPEC)
            .put("apis", apis)
    }

    // ---------------- 版本闸门 ----------------

    /** 宿主版本是否满足插件声明的 `minApp`（空白 = 不限制） */
    fun satisfies(minApp: String, hostVersion: String): Boolean {
        val need = minApp.trim()
        if (need.isEmpty()) return true
        return compare(hostVersion, need) >= 0
    }

    /** 语义化版本比较：`a > b` → 1，`a == b` → 0，`a < b` → -1（规则见类注释） */
    fun compare(a: String, b: String): Int {
        val x = core(a)
        val y = core(b)
        val n = maxOf(x.size, y.size)
        for (i in 0 until n) {
            val d = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
            if (d != 0) return if (d < 0) -1 else 1
        }
        return 0
    }

    /** `"v2.0.0-dev1+build7"` → `[2, 0, 0]` */
    private fun core(v: String): List<Int> {
        val s = v.trim()
            .removePrefix("v").removePrefix("V")
            .substringBefore('+')
            .substringBefore('-')
        if (s.isBlank()) return emptyList()
        return s.split('.').map { seg ->
            seg.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
    }

    /** 安装被版本门拦下时的可读原因（直接进 `require {}`，UI 会显示成「安装失败：…」） */
    fun installRefusal(minApp: String, hostVersion: String, name: String = ""): String {
        val who = if (name.isBlank()) "该插件" else "插件「$name」"
        return "$who 需要 Mustard $minApp 或更高版本（当前 $hostVersion），请先更新应用再安装"
    }

    // ---------------- 错误码 → 用户可读 ----------------

    /**
     * 宿主自己知道该怎么解释的错误码；返回 null = 交给调用方原有的文案。
     *
     * 重点是 `E_UNSUPPORTED_HOST`：插件调了本宿主没有的 API（新插件 + 老宿主），
     * 用户看到的应该是「该插件需要更新版本的应用」，而不是一个裸错误码。
     */
    fun readableError(code: String): String? = when (code.trim().uppercase()) {
        "E_UNSUPPORTED_HOST" -> "该插件需要更新版本的应用（宿主缺少它要用的能力）"
        "E_PERM" -> "插件没有声明这项能力所需的权限，已被宿主拦下"
        "E_BRIDGE" -> "插件与宿主的通信失败"
        else -> null
    }
}
