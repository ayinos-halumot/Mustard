package com.mustard.app.plugin

/**
 * 插件权限名（`plugin.json` 的 `permissions[]`）。
 *
 * ★ 解析本身是「按字符串匹配」的（见 [PluginManifest.has]）：`has("kv")` 直接比对字符串、
 *   `has("request")` 连 `request:<domain>` 前缀形式一起认。所以**新增权限名不需要改清单解析逻辑**，
 *   老插件（只声明 `request:<domain>` / `session` / `login` / `download` / `webview`）行为不变。
 *
 * ★ 这个对象存在的意义：桥里不再散落魔法字符串，插件页以后要展示「这个插件要什么权限」时
 *   也有唯一一份清单可读。**未在此列出的自定义权限名照样能写进清单**（不会被拒绝）。
 *
 * | 权限 | 作用 |
 * |---|---|
 * | `request:<domain>` | 宿主代发 HTTP；同时决定 `webviewEval` / `openWeb` / `download` 能碰哪些域名 |
 * | `session` | 读当前账号的登录态 Cookie（`mustard.session()`，请求/下载自动带上） |
 * | `login` | 插件卡片显示「登录」入口 |
 * | `download` | `mustard.download()` 把直链交给宿主下载器 |
 * | `webview` | 历史权限名（老清单里会声明），当前桥不单独校验；真实能力拆成了 `eval` / `web` |
 * | `kv` | `mustard.kv.*` 插件私有键值存储（256KB/插件） |
 * | `eval` | `mustard.webviewEval()` 用隐藏 WebView 跑脚本（30s 硬超时） |
 * | `web` | `mustard.openWeb()` 打开可见 WebView 让用户操作，宿主抓 Cookie 回来 |
 */
object PluginPermissions {

    const val REQUEST = "request"
    const val SESSION = "session"
    const val LOGIN = "login"
    const val DOWNLOAD = "download"
    const val WEBVIEW = "webview"

    /** 新增：插件私有 KV（`mustard.kv.*`） */
    const val KV = "kv"

    /** 新增：隐藏 WebView 求值（`mustard.webviewEval`） */
    const val EVAL = "eval"

    /** 新增：可见 WebView 抓 Cookie（`mustard.openWeb`） */
    const val WEB = "web"

    /** 宿主当前认识的权限名（`request` 实际书写形式是 `request:<domain>`） */
    val ALL: List<String> = listOf(REQUEST, SESSION, LOGIN, DOWNLOAD, WEBVIEW, KV, EVAL, WEB)
}
