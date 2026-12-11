package com.mustard.app.plugin

import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject

/**
 * 插件自带登录页注入的 `window.mustard` 门面脚本（见 [PluginLoginWebActivity]）。
 *
 * 与隐藏 WebView 的完整门面 [PluginRuntime] 的区别：
 * - **只放登录页用得上的 API**：`request` / `cookies` / `kv.*` / `session` / `session.save` / `log`；
 * - **不注入插件解析用的 `finish`**：本页用独立回调 `mustard.loginDone({ok, cookie?, extra?, message?})`。
 *   这样作者写登录页时不会误把结果交回「插件解析」那条通道（那条通道在本页没有宿主消费者）。
 * - 没有 `batch` / `openWeb` / `download` / `webviewEval`：登录页只需要「发请求 + 交登录态」。
 *
 * 失败形状与其它能力层 API 一致：`{ok:false, error:{code, message}}`（`call()` 的兜底是 `__error`）。
 */
internal object PluginLoginPageFacade {

    const val SCRIPT: String = """
<script>
(function () {
  if (window.mustard) return;
  var N = window.mustardNative;
  if (!N) return;
  function call(name, arg) {
    try { return JSON.parse(N[name](JSON.stringify(arg || {})) || '{}'); }
    catch (e) { return { __error: 'E_BRIDGE', message: String(e) }; }
  }
  var sessionFn = function () { try { return JSON.parse(N.session() || '{}'); } catch (e) { return {}; } };
  sessionFn.save = function (o) { return Promise.resolve(call('sessionSave', o)); };
  window.mustard = {
    request: function (o) { return Promise.resolve(call('request', o)); },
    cookies: function (o) { return Promise.resolve(call('cookies', o)); },
    kv: {
      get: function (k) { return call('kvGet', { key: String(k) }); },
      set: function (k, v) { return call('kvSet', { key: String(k), value: v }); },
      remove: function (k) { return call('kvRemove', { key: String(k) }); },
      keys: function () { return call('kvKeys', {}); }
    },
    session: sessionFn,
    log: function (m) { try { N.log(String(m)); } catch (e) {} },
    /* 本页的结果回调：{ok, cookie?, extra?, message?} */
    loginDone: function (p) { try { N.loginDone(JSON.stringify(p || {})); } catch (e) {} }
  };
})();
</script>
"""
}

/**
 * 登录页的 JS 桥：把精简门面接到 [PluginRuntime.PluginBridge] 的既有实现上。
 *
 * ★ 为什么包一层而不是直接用 `PluginBridge.attach()`：`attach()` 会把整个桥（含 `finish`）注册成
 *   `mustardNative`，而本页明确不要 `finish`；这里只转发登录页需要的那些方法，并额外提供 `loginDone`。
 * ★ 转发目标都是 [PluginRuntime.PluginBridge] 的公开实现 —— 权限模型（未声明即拒绝）、
 *   域名白名单、Cookie 读取口径与插件页面完全一致，没有第二套。
 * ★ `loginDone` 可能在 WebView 的 JavaBridge 线程被调用，回调实现负责切主线程。
 */
class PluginLoginPageBridge(
    context: Context,
    plugin: PluginManifest,
    private val onLoginDone: (JSONObject) -> Unit
) {
    private val inner = PluginRuntime.PluginBridge(context, plugin) { /* 本页不使用 finish */ }

    fun attach(view: WebView) {
        view.addJavascriptInterface(this, "mustardNative")
    }

    fun destroy() {
        runCatching { inner.destroy() }
    }

    // ---------------- 转发给既有桥（权限/白名单口径不变） ----------------

    @JavascriptInterface
    fun request(argsJson: String): String = inner.request(argsJson)

    @JavascriptInterface
    fun cookies(argsJson: String): String = inner.cookies(argsJson)

    @JavascriptInterface
    fun kvGet(argsJson: String): String = inner.kvGet(argsJson)

    @JavascriptInterface
    fun kvSet(argsJson: String): String = inner.kvSet(argsJson)

    @JavascriptInterface
    fun kvRemove(argsJson: String): String = inner.kvRemove(argsJson)

    @JavascriptInterface
    fun kvKeys(argsJson: String): String = inner.kvKeys(argsJson)

    @JavascriptInterface
    fun session(): String = inner.session()

    @JavascriptInterface
    fun sessionSave(argsJson: String): String = inner.sessionSave(argsJson)

    @JavascriptInterface
    fun log(message: String) {
        inner.log(message)
    }

    // ---------------- 登录页专用 ----------------

    /** `mustard.loginDone({ok, cookie?, extra?, message?})` */
    @JavascriptInterface
    fun loginDone(argsJson: String) {
        val payload = runCatching { JSONObject(argsJson) }.getOrElse { JSONObject() }
        onLoginDone(payload)
    }
}
