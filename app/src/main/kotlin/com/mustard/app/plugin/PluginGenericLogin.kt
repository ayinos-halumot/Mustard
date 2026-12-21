/*
 * YunX (云析) - A network drive share-link parser and high-speed downloader for Android.
 * Copyright (C) 2026 CYQawa
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.mustard.app.plugin

import android.content.Context
import android.webkit.CookieManager
import com.mustard.app.R
import com.mustard.app.data.db.AppDatabase
import com.mustard.app.data.db.BaiduAccountEntity
import com.mustard.app.data.db.C139AccountEntity
import com.mustard.app.data.db.GuangYaAccountEntity
import com.mustard.app.data.db.ILanzouAccountEntity
import com.mustard.app.data.db.LanzouAccountEntity
import com.mustard.app.data.db.Pan115AccountEntity
import com.mustard.app.data.db.Pan123AccountEntity
import com.mustard.app.data.db.QuarkAccountEntity
import com.mustard.app.data.db.UCAccountEntity
import com.mustard.app.data.db.VideoAccountEntity
import com.mustard.app.data.db.XunleiAccountEntity
import com.mustard.app.data.db.resolveAccountSlot
import com.mustard.app.data.download.DownloadPlatform
import com.mustard.app.data.network.HttpClients
import com.mustard.app.data.network.Pan123DeviceId
import com.mustard.app.data.network.video.VideoPlatform
import com.mustard.app.util.AppStrings
import com.mustard.app.util.DiagnosticLog
import com.mustard.app.util.LogRedactor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.UUID

/**
 * 插件通用登录引擎：**只按 `plugin.json` 的 `login` 配置办事**，不认识任何具体平台。
 *
 * 界面在 [com.mustard.app.ui.login.GenericLoginScreen]，本对象负责它背后的四件事：
 *
 * 1. **发请求**：按 [PluginManifest.LoginSpec.steps]（老清单 = 单步 [PluginManifest.LoginSpec.api]）
 *    逐条发；每步响应里的字段可以抽成变量喂给下一步，`{account}` / `{password}` / `{smsCode}` /
 *    `{captcha}` 与内置变量（`{timestamp}` / `{uuid}` / `{deviceId}` …）在 `api` / `body` / `headers`
 *    里都能用。走项目已有的网络层 [HttpClients.apiClient]（与各平台 API 同一个 OkHttp 实例：
 *    共用代理、连接池、UA 口径）。
 * 2. **判成功**：各步按自己的 `success` 判定；最后一步决定成败。没配 `success` 时只要求 HTTP 2xx。
 * 3. **取凭证**：抓 [PluginManifest.LoginSpec.cookieDomains] 的 Cookie（**每一步**响应的 `Set-Cookie`
 *    都进罐，再补 [CookieManager] 里这些域的整域 Cookie），并按 [PluginManifest.LoginSpec.extraFrom]
 *    从最后一步的响应 JSON（或变量表）里提取额外凭证（token / deviceId 之类）。
 * 4. **双写**：先写插件账号表 [PluginAccounts]（插件侧 `session()` 读这里），再写**原版账号表**
 *    （该平台在原版有对应仓库/表时才写，见 [writeOriginalAccount]），保证「插件登录」与「网盘认证页登录」
 *    看到的是同一个账号。
 *
 * ★ 安全口径（沿用项目既有约定）：请求体与响应体**一律不写诊断日志**（里面有密码/令牌），
 *   只记方法、URL（已脱敏）、状态码、耗时与错误。
 * ★ CookieManager 只能在有 Looper 的线程（主线程）用，取 Cookie 那一步显式切回 [Dispatchers.Main]。
 */
object PluginGenericLogin {

    /**
     * 一次登录 / 发码的结果：`ok=false` 时 [message] 是可直接展示给用户的错误文案，
     * [code] 是排查用的错误码（`E_DOMAIN` 等），界面不显示。
     */
    data class Outcome(val ok: Boolean, val message: String = "", val code: String = "")

    private const val DEFAULT_UA = "Mozilla/5.0 (Linux; Android 14) Mustard/2.0"

    /** 登录请求不允许使用的 HTTP 方法：字段（含密码）会被拼进查询串 */
    private val GET_LIKE_METHODS = setOf("GET", "HEAD")

    /** 发码时抽到的变量（creditkey / token 之类）在提交时可复用的时长 */
    private const val SMS_VAR_TTL_MS = 10 * 60 * 1000L

    /** 发码响应里抽出来的变量缓存：键 = 插件 id + 账号，避免提交前重复发码（重复发码会被风控） */
    private val smsVarCache = java.util.concurrent.ConcurrentHashMap<String, SmsVarEntry>()

    private class SmsVarEntry(val vars: Map<String, String>, val at: Long)

    // ======================= 对外入口（界面按 tab 调这几个） =======================

    /**
     * 账号密码登录（配置了图形验证码时一并带上 [captcha]）。
     *
     * 有 `login.steps` 就按步骤逐个请求（后一步可用前一步抽出的变量），没有就等价于**一步**：
     * 打 [PluginManifest.LoginSpec.api] 那一次老请求 —— 老清单的行为与改造前完全一致。
     */
    suspend fun loginWithPassword(
        context: Context,
        plugin: PluginManifest,
        account: String,
        password: String,
        captcha: String = ""
    ): Outcome {
        val spec = plugin.login ?: return Outcome(false, errorText(R.string.lg_generic_login_failed))
        if (!spec.supportsAccount) return Outcome(false, errorText(R.string.lg_generic_login_unsupported))
        if (account.isBlank() || password.isBlank()) return Outcome(false, errorText(R.string.lg_generic_login_failed))
        val steps = loginSteps(spec)
        if (steps.isEmpty()) return Outcome(false, errorText(R.string.lg_generic_login_unsupported))
        val vars = linkedMapOf("account" to account, "password" to password, "captcha" to captcha)
        val run = runSteps(
            plugin = plugin,
            spec = spec,
            steps = steps,
            vars = vars,
            captchaField = if (spec.supportsCaptcha) spec.captchaField else "",
            captcha = captcha
        )
        run.failure?.let { return it }
        return finish(context, plugin, spec, run.text, run.cookie, vars)
    }

    /**
     * 短信登录提交。
     *
     * - 配了 `sms.submitApi` / `sms.submitSteps`（发码端点 ≠ 提交端点）：先备齐发码响应里抽出来的
     *   变量（缓存优先，没缓存才补发一次码），再按提交配置走；
     * - 没配：回落到账号登录的步骤 —— 老清单就是「把 `{account}` / `{smsCode}` 填进 `login.api`」，
     *   与改造前完全一致。
     */
    suspend fun loginWithSms(
        context: Context,
        plugin: PluginManifest,
        account: String,
        code: String
    ): Outcome {
        val spec = plugin.login ?: return Outcome(false, errorText(R.string.lg_generic_login_failed))
        if (!spec.supportsSms) return Outcome(false, errorText(R.string.lg_generic_login_unsupported))
        if (account.isBlank() || code.isBlank()) return Outcome(false, errorText(R.string.lg_generic_login_failed))
        val vars = linkedMapOf("account" to account, "phone" to account, "smsCode" to code, "code" to code)
        val submitSteps = smsSubmitSteps(spec)
        if (submitSteps.isEmpty()) {
            val steps = loginSteps(spec)
            if (steps.isEmpty()) return Outcome(false, errorText(R.string.lg_generic_login_unsupported))
            val run = runSteps(plugin, spec, steps, vars, captchaField = "", captcha = "")
            run.failure?.let { return it }
            return finish(context, plugin, spec, run.text, run.cookie, vars)
        }
        if (spec.smsExtract.isNotEmpty()) {
            val sent = smsCodeVars(plugin, spec, account)
            sent.failure?.let { return it }
            vars.putAll(sent.vars)
        }
        val run = runSteps(
            plugin = plugin,
            spec = spec,
            steps = submitSteps,
            vars = vars,
            captchaField = "",
            captcha = "",
            failText = R.string.lg_generic_sms_code_invalid
        )
        run.failure?.let { return it }
        return finish(context, plugin, spec, run.text, run.cookie, vars)
    }

    /** 发送短信验证码：只看 [PluginManifest.LoginSpec.smsApi] 的响应，不落库 */
    suspend fun sendSms(context: Context, plugin: PluginManifest, account: String): Outcome {
        val spec = plugin.login ?: return Outcome(false, errorText(R.string.lg_generic_network_error))
        if (!spec.supportsSms) return Outcome(false, errorText(R.string.lg_generic_login_unsupported))
        if (account.isBlank()) return Outcome(false, errorText(R.string.lg_generic_login_failed))
        val sent = requestSmsCode(plugin, spec, account)
        sent.failure?.let { return it }
        rememberSmsVars(plugin, account, sent.vars)
        return Outcome(true)
    }

    /**
     * 手动填 Cookie / 网页登录抓到的 Cookie 直接落库。
     *
     * 只做形态校验（非空且含 `name=value`），不发网络请求 —— 每个平台校验 Cookie 的接口不一样，
     * 宿主不猜；真失效了由插件侧请求报 NEED_LOGIN，用户回来重填即可。
     */
    suspend fun saveCookie(context: Context, plugin: PluginManifest, rawCookie: String): Outcome {
        val spec = plugin.login ?: return Outcome(false, errorText(R.string.lg_generic_cookie_invalid))
        val cookie = rawCookie.trim()
        if (cookie.isEmpty() || !cookie.contains('=')) {
            return Outcome(false, errorText(R.string.lg_generic_cookie_invalid))
        }
        // extra 传 null = 「只换 Cookie，已有的 extra（token / deviceId 等）原样保留」：
        // 令牌型平台（迅雷 / 123 / 光鸭 / 优享）手动重填 Cookie 后 token 不会被清零
        persist(context, plugin, cookie, null)
        DiagnosticLog.event("plugin_login", "cookie_saved", "plugin=${plugin.id} domains=${spec.cookieDomains.size}")
        return Outcome(true)
    }

    /**
     * 网页登录（或页面里手动点「保存」）拿到的凭证落库。
     *
     * Cookie 由 [probeCookies] 从 [CookieManager] 抓（配置里 [PluginManifest.LoginSpec.cookieDomains]
     * 的整域 Cookie），[extra] 是 [PluginManifest.LoginSpec.webExtract] 里那些 JS 表达式在页面上的取值
     * （登录态存在 localStorage、Cookie 里没有令牌的平台靠它补 token）。
     *
     * Cookie 与 extra 全空说明网页里其实还没登录：返回失败文案，**不关页面**，让用户继续操作或重试。
     */
    suspend fun saveWeb(
        context: Context,
        plugin: PluginManifest,
        cookie: String,
        extra: Map<String, String>
    ): Outcome {
        val spec = plugin.login ?: return Outcome(false, errorText(R.string.lg_generic_cookie_invalid))
        // 网页登录的入口地址同样要在白名单里：否则插件可以借「网页登录 + web.extract」读任意站点内容
        denyHost(plugin, spec.webEntry)?.let { return it }
        val cookieText = cookie.trim()
        val extraObject = JSONObject()
        extra.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) extraObject.put(k, v) }
        if (cookieText.isBlank() && extraObject.length() == 0) {
            return Outcome(false, errorText(R.string.lg_no_login_state_web))
        }
        persist(context, plugin, cookieText, extraObject)
        DiagnosticLog.event(
            "plugin_login",
            "web_saved",
            "plugin=${plugin.id} domains=${spec.cookieDomains.size} extra=${extraObject.length()}"
        )
        return Outcome(true)
    }

    /**
     * 抓当前网页登录态：配置声明的域（含 `www.` 变体）+ 接口/网页地址主机的整域 Cookie。
     *
     * ★ 必须在主线程调用（[CookieManager] 依赖当前线程的 Looper）；界面侧的自动检测与「保存」都跑在主线程。
     */
    fun probeCookies(plugin: PluginManifest, spec: PluginManifest.LoginSpec): String =
        harvestCookies(plugin, spec, "")

    /**
     * 取一张图形验证码：返回可显示的内容（http(s) 图片地址 / `data:image/...` / 纯文本验证码）。
     *
     * 取值优先级：`captcha.imagePath` 指向的 JSON 值 → 响应本身是图片地址或 data URI → 响应 JSON 里
     * 第一个像地址的字符串 → 整段文本。
     */
    suspend fun fetchCaptcha(plugin: PluginManifest): String? {
        val spec = plugin.login ?: return null
        if (!spec.supportsCaptcha) return null
        denyHost(plugin, spec.captchaApi)?.let { return null }
        val res = execute(
            url = spec.captchaApi,
            method = spec.captchaMethod,
            contentType = PluginLoginBody.JSON,
            fields = emptyMap(),
            headers = spec.headers,
            ua = uaOf(plugin, spec)
        )
        if (res.error != null || res.status !in 200..299) return null
        val text = res.text.trim()
        if (text.isEmpty()) return null
        if (spec.captchaImagePath.isNotBlank()) {
            jsonValue(text, spec.captchaImagePath)?.let { return scalarText(it).ifBlank { null } }
        }
        if (text.startsWith("http", ignoreCase = true) || text.startsWith("data:image", ignoreCase = true)) {
            return text
        }
        runCatching { JSONObject(text) }.getOrNull()?.let { obj ->
            firstImageLike(obj)?.let { return it }
        }
        return text
    }

    /**
     * 拼一份 Cookie 头：先放本次登录**各步** `Set-Cookie` 给的那些（登录刚签发，最新鲜），
     * 再补 [CookieManager] 里各主机的整域 Cookie（同名不覆盖）。
     *
     * ★ 只做加法：一个字段都不删。网页登录留下的 Cookie 与接口下发的 Cookie 各有用处，
     *   漏掉任何一类都可能让插件带着「看着有、其实残缺」的 Cookie 去请求（就是原版踩过的假登录）。
     * ★ 必须在主线程调用（[CookieManager] 依赖当前线程的 Looper）。
     */
    private fun harvestCookies(plugin: PluginManifest, spec: PluginManifest.LoginSpec, setCookie: String): String {
        val merged = LinkedHashMap<String, String>()
        fun absorb(raw: String?) {
            raw.orEmpty().split(';').forEach { part ->
                val pair = part.trim()
                if (pair.isEmpty()) return@forEach
                val sep = pair.indexOf('=')
                if (sep <= 0) return@forEach
                val name = pair.substring(0, sep).trim()
                val value = pair.substring(sep + 1).trim()
                if (name.isEmpty() || value.isEmpty()) return@forEach
                if (!merged.containsKey(name)) merged[name] = value
            }
        }
        absorb(setCookie)
        val manager = runCatching { CookieManager.getInstance() }.getOrNull()
        if (manager != null) {
            hostsOf(plugin, spec).forEach { host ->
                absorb(runCatching { manager.getCookie("https://$host") }.getOrNull())
            }
        }
        return merged.entries.joinToString("; ") { (name, value) -> "$name=$value" }
    }

    /**
     * 该配置对应的「要抓 Cookie 的主机」：cookieDomains（补 www. 变体）+ 账号步骤 / 短信发码与提交 /
     * 网页登录地址的主机。
     *
     * ★ 结果只保留插件用 `request:<domain>` 声明过的域：抓 Cookie 等于把该域的登录态交给插件，
     *   清单写了某个域不等于宿主就该替它去读（与能力层的域名闸门同一口径）。
     */
    fun hostsOf(plugin: PluginManifest, spec: PluginManifest.LoginSpec): List<String> {
        val out = LinkedHashSet<String>()
        spec.cookieDomains.forEach { raw ->
            val d = normalizeDomain(raw)
            if (d.isNotBlank()) {
                out.add(d)
                if (!d.startsWith("www.")) out.add("www.$d")
            }
        }
        // 登录/发码/提交各步的主机都算「要抓 Cookie 的域」：中间跳转下发登录态的平台
        // 靠这一步把域纳入罐子，再按 request: 白名单过滤
        loginSteps(spec).forEach { step -> hostOf(step.api)?.let { out.add(it) } }
        smsSubmitSteps(spec).forEach { step -> hostOf(step.api)?.let { out.add(it) } }
        if (spec.smsApi.isNotBlank()) hostOf(spec.smsApi)?.let { out.add(it) }
        hostOf(spec.webEntry)?.let { out.add(it) }
        return out.filter { plugin.allowsHost(it) }
    }

    /**
     * 网页登录入口是否可用：地址非空，且主机在插件的 `request:` 白名单里。
     *
     * 界面据此决定是否显示「网页登录」tab（[com.mustard.app.ui.login.GenericLoginScreen] 的
     * `webEntryAllowed`）—— 否则插件可以把 `login.web.url` 指向任意站点，
     * 再用 `web.extract` 把那个页面的内容当凭证取走。
     */
    fun webEntryAllowed(plugin: PluginManifest): Boolean {
        val spec = plugin.login ?: return false
        if (spec.webEntry.isBlank()) return false
        val host = hostOf(spec.webEntry) ?: return false
        return plugin.allowsHost(host)
    }

    /**
     * 域名闸门：`url` 的主机必须是插件用 `request:<domain>` 声明过的，否则返回失败结果。
     *
     * ★ 与 webviewEval / openWeb / download 的能力层同一口径（[PluginManifest.allowsHost]）；
     *   URL 解析不出主机时同样拒绝 ——「校验不了」不等于「允许」。
     * ★ 登录引擎会把用户输入的明文密码发出去，这道闸不放开就等于允许插件外发到任意域。
     */
    private fun denyHost(plugin: PluginManifest, url: String): Outcome? {
        val host = hostOf(url)
        if (host != null && plugin.allowsHost(host)) return null
        val shown = host ?: "?"
        DiagnosticLog.warn("plugin_login", "domain_denied", "plugin=${plugin.id} host=$shown")
        return Outcome(
            false,
            message = errorText(R.string.lg_generic_domain_denied),
            code = "E_DOMAIN"
        )
    }

    /** URL 的主机（解析失败 / 相对地址返回 null） */
    private fun hostOf(raw: String): String? =
        runCatching { java.net.URI(raw.trim()).host }.getOrNull()?.takeIf { it.isNotBlank() }

    // ======================= 多步登录（发请求 → 抽变量 → 判定 → 抓凭证 → 双写） =======================

    /**
     * 生效的账号登录步骤：清单写了 `login.steps` 就按它走；否则把老字段
     * `api` / `method` / `body` / `headers` / `contentType` / `success` 合成**一步**。
     *
     * ★ 老清单（现有插件里的 pan123 / guangya）走的就是这条合成路径：一次请求、同一请求体、
     *   同一判定口径，与改造前没有区别。
     */
    private fun loginSteps(spec: PluginManifest.LoginSpec): List<PluginLoginStep> {
        if (spec.steps.isNotEmpty()) return spec.steps
        if (spec.api.isBlank()) return emptyList()
        return listOf(
            PluginLoginStep(
                api = spec.api,
                method = spec.method,
                body = spec.body,
                headers = spec.headers,
                contentType = spec.contentType,
                successPath = spec.successPath,
                successEquals = spec.successEquals
            )
        )
    }

    /**
     * 生效的短信**提交**步骤。
     *
     * 优先 `sms.submitSteps`（多步提交，如「校验验证码 → 换登录态」）；其次 `sms.submitApi`
     * 合成一步；都没有 → 返回空，提交回落到账号登录步骤（老清单就是直接打 `login.api`）。
     */
    private fun smsSubmitSteps(spec: PluginManifest.LoginSpec): List<PluginLoginStep> {
        if (spec.smsSubmitSteps.isNotEmpty()) return spec.smsSubmitSteps
        if (spec.smsSubmitApi.isBlank()) return emptyList()
        return listOf(
            PluginLoginStep(
                api = spec.smsSubmitApi,
                method = spec.smsSubmitMethod.ifBlank { spec.smsMethod },
                body = spec.smsSubmitBody.ifEmpty { spec.smsBody },
                contentType = spec.smsSubmitContentType.ifBlank { spec.contentType },
                successPath = spec.smsSuccessPath,
                successEquals = spec.smsSuccessEquals
            )
        )
    }

    /** 一次多步登录的中间结果：失败时 [failure] 可直接展示，成功时带最后一步的响应与 Cookie 罐 */
    private class StepRun(
        val failure: Outcome? = null,
        val text: String = "",
        val cookie: String = "",
        val vars: Map<String, String> = emptyMap()
    )

    /**
     * 按 [steps] 顺序发请求，把每步 `extract` 抽到的变量写进 [vars] 供后续步骤使用。
     *
     * - 每一步的 `api` 都过 [denyHost]（渲染后判定：变量拼出来的地址同样要在白名单内）；
     * - 每一步的 `Set-Cookie` 都进罐（中间跳转下发登录态的平台靠这条）；
     * - 某步写了 `success` 就当场判定，不合格立即中止（最后一步的判定即最终成败）。
     */
    private suspend fun runSteps(
        plugin: PluginManifest,
        spec: PluginManifest.LoginSpec,
        steps: List<PluginLoginStep>,
        vars: MutableMap<String, String>,
        captchaField: String,
        captcha: String,
        failText: Int = R.string.lg_generic_login_failed
    ): StepRun {
        val cookies = ArrayList<String>(steps.size)
        var lastText = ""
        steps.forEachIndexed { index, step ->
            // 内置变量每步现算一份：同一请求的 url / body / header 共用（{uuid} 不会一处一个样）
            val builtins = builtinVars()
            val url = renderText(step.api, vars, builtins)
            if (url.isBlank()) {
                return StepRun(failure = Outcome(false, errorText(R.string.lg_generic_login_unsupported)))
            }
            denyHost(plugin, url)?.let { return StepRun(failure = it) }
            val fields = renderMap(step.body, vars, builtins).toMutableMap()
            // 验证码键可能不在 body 模板里（有的平台把它拼在 URL 上，这里统一放进最后一步的请求体）
            if (index == steps.lastIndex && captchaField.isNotBlank() && captcha.isNotBlank()) {
                fields[captchaField] = captcha
            }
            val headers = renderMap(spec.headers + step.headers, vars, builtins)
            val method = safeMethod(plugin, step.method, fields)
            val res = execute(
                url = url,
                method = method,
                contentType = step.contentType.ifBlank { spec.contentType },
                fields = fields,
                headers = headers,
                ua = uaOf(plugin, spec)
            )
            if (res.error != null) {
                // 异常信息里可能带完整 URL：过一遍脱敏再落日志
                DiagnosticLog.error(
                    "plugin_login",
                    "request_failed",
                    code = plugin.id,
                    summary = LogRedactor.line(res.error)
                )
                return StepRun(failure = Outcome(false, errorText(R.string.lg_generic_network_error)))
            }
            if (res.status !in 200..299) {
                return StepRun(failure = Outcome(false, errorText(failText)))
            }
            if (res.setCookie.isNotBlank()) cookies.add(res.setCookie)
            if (step.successPath.isNotBlank() && !judge(res.text, step.successPath, step.successEquals)) {
                return StepRun(failure = Outcome(false, errorText(failText)))
            }
            vars.putAll(extractVars(res.text, step.extract))
            lastText = res.text
        }
        // 后一步签发的同名 Cookie 覆盖前一步 → 倒序拼，最早的排最后（[harvestCookies] 保留先出现的）
        val cookie = cookies.asReversed().joinToString("; ")
        return StepRun(text = lastText, cookie = cookie, vars = vars)
    }

    /**
     * GET / HEAD 只在不带请求体字段时才按原方法发；有字段（密码 / 短信码 / token）一律改 POST。
     *
     * 原因：字段会被拼进查询串，进而落进诊断日志、代理日志、服务端访问日志。需要「GET + 查询串」
     * 的步骤（如蓝奏 `msgs`）把参数直接写在 `api` 里即可。
     */
    private fun safeMethod(plugin: PluginManifest, method: String, fields: Map<String, String>): String {
        val requested = method.uppercase().ifBlank { "POST" }
        if (requested !in GET_LIKE_METHODS || fields.isEmpty()) return requested
        DiagnosticLog.warn("plugin_login", "method_normalized", "plugin=${plugin.id} from=$requested to=POST")
        return "POST"
    }

    /**
     * 收尾：取额外凭证 → 抓 Cookie（含每一步的 `Set-Cookie`）→ 双写。
     *
     * ★ 接口说成功但一个凭证都没拿到时**不报成功**：否则插件侧仍是「未登录」的假状态。
     */
    private suspend fun finish(
        context: Context,
        plugin: PluginManifest,
        spec: PluginManifest.LoginSpec,
        text: String,
        setCookie: String,
        vars: Map<String, String>
    ): Outcome {
        val extra = extractExtra(text, spec, vars)
        // CookieManager 只能在主线程用（后台线程没有 Looper）
        val cookie = withContext(Dispatchers.Main) { harvestCookies(plugin, spec, setCookie) }
        if (cookie.isBlank() && extra.length() == 0) {
            return Outcome(false, errorText(R.string.lg_generic_no_credential))
        }
        persist(context, plugin, cookie, extra)
        DiagnosticLog.event(
            "plugin_login",
            "ok",
            "plugin=${plugin.id} cookie=${cookie.length} extra=${extra.length()}"
        )
        return Outcome(true)
    }

    // ======================= 短信：发码 + 发码变量复用 =======================

    /** 一次发码的结果：[failure] 非空即失败；成功时 [vars] 是 `sms.extract` 抽出来的变量 */
    private class SmsRun(val failure: Outcome? = null, val vars: Map<String, String> = emptyMap())

    /** 打一次发码接口（[PluginManifest.LoginSpec.smsApi]），不落库 */
    private suspend fun requestSmsCode(
        plugin: PluginManifest,
        spec: PluginManifest.LoginSpec,
        account: String
    ): SmsRun {
        // 与 webviewEval / openWeb / download 同一道闸：请求域名必须在插件的 request: 白名单里
        denyHost(plugin, spec.smsApi)?.let { return SmsRun(failure = it) }
        val builtins = builtinVars()
        val vars = mapOf("account" to account, "phone" to account)
        val res = execute(
            url = renderText(spec.smsApi, vars, builtins),
            method = spec.smsMethod,
            contentType = if (spec.smsBody.isEmpty()) PluginLoginBody.FORM else spec.contentType,
            fields = renderMap(spec.smsBody, vars, builtins),
            headers = renderMap(spec.headers, vars, builtins),
            ua = uaOf(plugin, spec)
        )
        if (res.error != null) return SmsRun(failure = Outcome(false, errorText(R.string.lg_generic_network_error)))
        if (res.status !in 200..299) return SmsRun(failure = Outcome(false, errorText(R.string.lg_generic_network_error)))
        if (!judge(res.text, spec.smsSuccessPath, spec.smsSuccessEquals)) {
            return SmsRun(failure = Outcome(false, errorText(R.string.lg_generic_sms_failed)))
        }
        return SmsRun(vars = extractVars(res.text, spec.smsExtract))
    }

    /**
     * 提交短信前备齐发码响应里的变量（creditkey / token 之类）。
     *
     * 优先用「发送验证码」那次的结果（[SMS_VAR_TTL_MS] 内有效），没缓存才补发一次码 ——
     * 重复打发码接口会被服务端判为「发送过频」，所以能复用就不重发。
     */
    private suspend fun smsCodeVars(
        plugin: PluginManifest,
        spec: PluginManifest.LoginSpec,
        account: String
    ): SmsRun {
        if (spec.smsApi.isBlank()) return SmsRun()
        val cached = smsVarCache[smsVarKey(plugin, account)]
        if (cached != null && System.currentTimeMillis() - cached.at <= SMS_VAR_TTL_MS) {
            return SmsRun(vars = cached.vars)
        }
        val sent = requestSmsCode(plugin, spec, account)
        sent.failure?.let { return SmsRun(failure = it) }
        rememberSmsVars(plugin, account, sent.vars)
        return sent
    }

    private fun rememberSmsVars(plugin: PluginManifest, account: String, vars: Map<String, String>) {
        val key = smsVarKey(plugin, account)
        if (vars.isEmpty()) {
            smsVarCache.remove(key)
        } else {
            smsVarCache[key] = SmsVarEntry(vars.toMap(), System.currentTimeMillis())
        }
    }

    private fun smsVarKey(plugin: PluginManifest, account: String): String = "${plugin.id}\u0000$account"

    // ======================= 双写：插件账号表 + 原版账号表 =======================

    /**
     * 落库。
     *
     * ★ 复用「当前生效账号」的主键：同一插件重复登录只更新那一行，不会每次堆出一个新账号
     *   （原版账号页的「日常重登」就是这个语义；插件侧多账号仍由 [PluginAccounts] 自己维护）。
     *
     * ★ [extra] 传 `null` 表示「没有新凭证，只换 Cookie」：此时沿用该账号已有的 extra
     *   （手动填 Cookie 的入口就是这样——不能把令牌型平台上次登录拿到的 token 抹掉）。
     */
    private suspend fun persist(context: Context, plugin: PluginManifest, cookie: String, extra: JSONObject?) {
        val existing = PluginAccounts.active(context, plugin.id)
        val id = existing?.id ?: UUID.randomUUID().toString()
        val effectiveExtra = extra
            ?: runCatching { JSONObject(existing?.extra.orEmpty()) }.getOrDefault(JSONObject())
        val label = accountLabelOf(plugin, effectiveExtra)
        PluginAccounts.upsert(
            context,
            plugin.id,
            PluginAccounts.Account(
                id = id,
                label = label,
                cookie = cookie,
                extra = if (effectiveExtra.length() == 0) "" else effectiveExtra.toString()
            )
        )
        PluginAccounts.setActive(context, plugin.id, id)
        writeOriginalAccount(context, plugin.id, cookie, effectiveExtra)
    }

    /**
     * 账号在卡片里的显示名（落库时算好存进 `label`）。
     *
     * 优先级：`extra.nickname`（登录接口 / 网页抽取到的昵称，最贴近用户自己的账号）→
     * 清单里的 `login.account.label`（插件作者声明的叫法）→「<插件名>账号」。
     *
     * ★ 绝不写入 `video:XHS` / `drive:quark` 这类**备份迁移标记**：那是合库时用来分流平台的
     *   内部前缀，写进 label 会让卡片显示「账号：video:XHS」（用户报的 bug 就是这个）。
     */
    private fun accountLabelOf(plugin: PluginManifest, extra: JSONObject): String {
        val nickname = extra.optString("nickname").trim()
        if (nickname.isNotBlank()) return nickname
        val declared = plugin.login?.accountLabel.orEmpty().trim()
        if (declared.isNotBlank()) return declared
        return AppStrings.get(R.string.lg_generic_account_label_for, plugin.name).ifBlank { plugin.name }
    }

    /**
     * 双写原版账号表：**该插件在原版有对应仓库/表时才写**，没有就只留在 [PluginAccounts]。
     *
     * 口径与原版账号页的「日常重新登录」一致：[resolveAccountSlot] 决定落哪一行（覆盖当前主账号，
     * 没有账号时用平台常量主键并设为主账号），不会因为插件登录而多出一行失效账号。
     *
     * ★ 缺关键凭证时**整条跳过**（例如令牌类平台没映射出 token）：宁可原版账号表里看不到，
     *   也不留一行「有账号、请求全 401」的空壳。
     * ★ 令牌类平台（[DownloadPlatform.PAN123] / [DownloadPlatform.GUANGYA] /
     *   [DownloadPlatform.ILANZOU] / [DownloadPlatform.XUNLEI]）的其余字段从 `extraFrom`（接口登录）
     *   或 `web.extract`（网页登录取页面令牌）映射出的 extra 里取，插件想让原版页也能用，就把这些键一并映射。
     */
    private suspend fun writeOriginalAccount(
        context: Context,
        pluginId: String,
        cookie: String,
        extra: JSONObject
    ) {
        val db = AppDatabase.get(context)
        val now = System.currentTimeMillis()
        val nickname = extra.optString("nickname")

        // 视频平台（B站 / 小红书 / 抖音 …）共用 video_account 一张表，按 platform 列区分
        val videoPlatform = videoPlatformOf(pluginId)
        if (videoPlatform != null) {
            if (cookie.isBlank()) return
            val dao = db.videoAccountDao()
            val slot = resolveAccountSlot(videoPlatform, dao.getActive(videoPlatform), false)
            dao.upsert(
                VideoAccountEntity(
                    id = slot.id,
                    platform = videoPlatform,
                    cookie = cookie,
                    nickname = nickname,
                    updatedAt = now,
                    isPrimary = slot.isPrimary,
                    remark = slot.remark
                )
            )
            return
        }

        when (pluginId) {
            DownloadPlatform.QUARK -> {
                if (cookie.isBlank()) return
                val dao = db.quarkAccountDao()
                val slot = resolveAccountSlot(pluginId, dao.getAccount(), false)
                dao.upsert(
                    QuarkAccountEntity(
                        id = slot.id,
                        cookie = cookie,
                        nickname = nickname,
                        updatedAt = now,
                        isPrimary = slot.isPrimary,
                        remark = slot.remark
                    )
                )
            }

            DownloadPlatform.BAIDU -> {
                if (cookie.isBlank()) return
                val dao = db.baiduAccountDao()
                val slot = resolveAccountSlot(pluginId, dao.getAccount(), false)
                dao.upsert(
                    BaiduAccountEntity(
                        id = slot.id,
                        cookie = cookie,
                        nickname = nickname,
                        updatedAt = now,
                        isPrimary = slot.isPrimary,
                        remark = slot.remark
                    )
                )
            }

            DownloadPlatform.UC -> {
                if (cookie.isBlank()) return
                val dao = db.ucAccountDao()
                val slot = resolveAccountSlot(pluginId, dao.getAccount(), false)
                dao.upsert(
                    UCAccountEntity(
                        id = slot.id,
                        cookie = cookie,
                        nickname = nickname,
                        updatedAt = now,
                        isPrimary = slot.isPrimary,
                        remark = slot.remark
                    )
                )
            }

            DownloadPlatform.C139 -> {
                if (cookie.isBlank()) return
                val dao = db.c139AccountDao()
                val slot = resolveAccountSlot(pluginId, dao.getAccount(), false)
                dao.upsert(
                    C139AccountEntity(
                        id = slot.id,
                        cookie = cookie,
                        nickname = nickname,
                        updatedAt = now,
                        isPrimary = slot.isPrimary,
                        remark = slot.remark
                    )
                )
            }

            DownloadPlatform.LANZOU -> {
                if (cookie.isBlank()) return
                val dao = db.lanzouAccountDao()
                val slot = resolveAccountSlot(pluginId, dao.getAccount(), false)
                dao.upsert(
                    LanzouAccountEntity(
                        id = slot.id,
                        cookie = cookie,
                        nickname = nickname,
                        updatedAt = now,
                        isPrimary = slot.isPrimary,
                        remark = slot.remark
                    )
                )
            }

            DownloadPlatform.PAN115 -> {
                if (cookie.isBlank()) return
                val dao = db.pan115AccountDao()
                val slot = resolveAccountSlot(pluginId, dao.getAccount(), false)
                dao.upsert(
                    Pan115AccountEntity(
                        id = slot.id,
                        cookie = cookie,
                        nickname = nickname,
                        updatedAt = now,
                        isPrimary = slot.isPrimary,
                        remark = slot.remark
                    )
                )
            }

            DownloadPlatform.PAN123 -> {
                val token = tokenOf(extra)
                if (token.isBlank()) return
                val dao = db.pan123AccountDao()
                val slot = resolveAccountSlot(pluginId, dao.getAccount(), false)
                dao.upsert(
                    Pan123AccountEntity(
                        id = slot.id,
                        accessToken = token,
                        account = extra.optString("account"),
                        nickname = nickname,
                        updatedAt = now,
                        isPrimary = slot.isPrimary,
                        remark = slot.remark
                    )
                )
            }

            DownloadPlatform.GUANGYA -> {
                val token = tokenOf(extra)
                if (token.isBlank()) return
                val dao = db.guangyaAccountDao()
                val slot = resolveAccountSlot(pluginId, dao.getAccount(), false)
                dao.upsert(
                    GuangYaAccountEntity(
                        id = slot.id,
                        accessToken = token,
                        refreshToken = extra.optString("refreshToken"),
                        deviceId = extra.optString("deviceId"),
                        deviceSign = extra.optString("deviceSign"),
                        account = extra.optString("account"),
                        nickname = nickname,
                        updatedAt = now,
                        isPrimary = slot.isPrimary,
                        remark = slot.remark
                    )
                )
            }

            DownloadPlatform.ILANZOU -> {
                val token = tokenOf(extra)
                if (token.isBlank()) return
                val dao = db.ilanzouAccountDao()
                val slot = resolveAccountSlot(pluginId, dao.getAccount(), false)
                dao.upsert(
                    ILanzouAccountEntity(
                        id = slot.id,
                        appToken = token,
                        uuid = extra.optString("uuid"),
                        account = extra.optString("account"),
                        password = extra.optString("password"),
                        userId = extra.optString("userId"),
                        nickname = nickname,
                        updatedAt = now,
                        isPrimary = slot.isPrimary,
                        remark = slot.remark
                    )
                )
            }

            // 迅雷原版表只认令牌（不认 Cookie）：令牌由 `login.extraFrom`（接口登录）或
            // `login.web.extract`（网页登录从 localStorage 取）映射出来；拿不到就整条跳过。
            DownloadPlatform.XUNLEI -> {
                val token = tokenOf(extra)
                if (token.isBlank()) return
                val dao = db.xunleiAccountDao()
                val slot = resolveAccountSlot(pluginId, dao.getAccount(), false)
                dao.upsert(
                    XunleiAccountEntity(
                        id = slot.id,
                        accessToken = token,
                        refreshToken = extra.optString("refreshToken"),
                        deviceId = extra.optString("deviceId"),
                        captchaToken = extra.optString("captchaToken"),
                        nickname = nickname,
                        updatedAt = now,
                        isPrimary = slot.isPrimary,
                        remark = slot.remark
                    )
                )
            }

            // 其它插件在原版没有账号表，只写 PluginAccounts。
            else -> Unit
        }
    }

    /** `extraFrom` 映射出来的令牌：`token` / `accessToken` / `appToken` 任一个都认 */
    private fun tokenOf(extra: JSONObject): String =
        extra.optString("token")
            .ifBlank { extra.optString("accessToken") }
            .ifBlank { extra.optString("appToken") }

    /**
     * 插件 id → 视频平台（原版 `video_account` 表按 [VideoPlatform.name] 区分平台）。
     *
     * 只覆盖原版确实有账号表的平台；没列进来的插件（媒体类、网盘类）不会写这张表。
     */
    private fun videoPlatformOf(pluginId: String): String? = when (pluginId) {
        "bilibili" -> VideoPlatform.BILIBILI.name
        "xiaohongshu" -> VideoPlatform.XHS.name
        "douyin" -> VideoPlatform.DOUYIN.name
        "kuaishou" -> VideoPlatform.KUAISHOU.name
        "weibo" -> VideoPlatform.WEIBO.name
        "acfun" -> VideoPlatform.ACFUN.name
        "pixiv" -> VideoPlatform.PIXIV.name
        "instagram" -> VideoPlatform.INSTAGRAM.name
        "xiaoheihe" -> VideoPlatform.XIAOHEIHE.name
        else -> null
    }

    // ======================= 请求执行 =======================

    private data class HttpResult(
        val status: Int = 0,
        val text: String = "",
        val setCookie: String = "",
        val error: String? = null
    )

    private suspend fun execute(
        url: String,
        method: String,
        contentType: String,
        fields: Map<String, String>,
        headers: Map<String, String>,
        ua: String
    ): HttpResult = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext HttpResult(error = "empty url")
        val started = System.currentTimeMillis()
        val verb = method.uppercase().ifBlank { "POST" }
        try {
            val isForm = contentType.equals(PluginLoginBody.FORM, ignoreCase = true)
            var target = url
            val builder = Request.Builder()
                .header("User-Agent", ua)
                .header("Accept", "application/json, text/plain, */*")
            // 不少站点的登录接口按 Referer 做来源校验：默认发同源 Referer，插件可用 headers 覆盖
            val origin = originOf(url)
            if (origin.isNotBlank()) builder.header("Referer", "$origin/")
            headers.forEach { (k, v) -> if (k.isNotBlank()) builder.header(k, v) }

            if (verb == "GET" || verb == "HEAD") {
                if (fields.isNotEmpty()) {
                    target = url + (if (url.contains('?')) "&" else "?") + encodeForm(fields)
                }
                builder.method(verb, null)
            } else {
                val media = if (isForm) {
                    "application/x-www-form-urlencoded; charset=utf-8".toMediaType()
                } else {
                    "application/json; charset=utf-8".toMediaType()
                }
                val payload = if (isForm) {
                    encodeForm(fields)
                } else {
                    val json = JSONObject()
                    fields.forEach { (k, v) -> json.put(k, v) }
                    json.toString()
                }
                builder.method(verb, payload.toRequestBody(media))
            }

            val response = HttpClients.apiClient().newCall(builder.build()).execute()
            val status = response.code
            val setCookie = response.headers("Set-Cookie")
                .mapNotNull { it.substringBefore(';').trim().takeIf { c -> c.contains('=') } }
                .joinToString("; ")
            val text = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
            response.close()
            DiagnosticLog.network(verb, target, status, System.currentTimeMillis() - started)
            HttpResult(status = status, text = text, setCookie = setCookie)
        } catch (e: Exception) {
            // 请求体含密码、响应体含令牌：只记错误类型，不记内容
            DiagnosticLog.network(verb, url, 0, System.currentTimeMillis() - started, error = e.javaClass.simpleName)
            HttpResult(error = e.message ?: e.javaClass.simpleName)
        }
    }

    // ======================= 小工具 =======================

    private fun uaOf(plugin: PluginManifest, spec: PluginManifest.LoginSpec): String =
        spec.ua.takeIf { it.isNotBlank() && it != "desktop" } ?: plugin.ua.ifBlank { DEFAULT_UA }

    private fun errorText(resId: Int): String = AppStrings.get(resId)

    /**
     * 内置变量：每次请求现算一份（同一次请求的 url / body / header 共用，`{uuid}` 不会一处一个样）。
     *
     * - `{timestamp}` 毫秒时间戳；`{timestampS}` 秒时间戳
     * - `{uuid}` 随机 UUID（去横线）；`{random16}` / `{random32}` 随机十六进制串
     * - `{deviceId}` 宿主持久化的设备标识（与 123 云盘 `loginuuid` 同一个值，长期稳定不随重启变化）
     */
    private fun builtinVars(): Map<String, String> {
        val ms = System.currentTimeMillis()
        return mapOf(
            "timestamp" to ms.toString(),
            "timestampS" to (ms / 1000).toString(),
            "uuid" to UUID.randomUUID().toString().replace("-", ""),
            "random16" to randomHex(8),
            "random32" to randomHex(16),
            "deviceId" to Pan123DeviceId.value()
        )
    }

    /** 随机十六进制串：`bytes` 字节 → `bytes * 2` 个字符 */
    private fun randomHex(bytes: Int): String {
        val buf = ByteArray(bytes)
        SecureRandom().nextBytes(buf)
        val out = StringBuilder(bytes * 2)
        buf.forEach { b -> out.append("%02x".format(b.toInt() and 0xff)) }
        return out.toString()
    }

    /** 模板映射的占位符替换（请求体 / 请求头） */
    private fun renderMap(
        template: Map<String, String>,
        vars: Map<String, String>,
        builtins: Map<String, String>
    ): Map<String, String> {
        if (template.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>(template.size)
        template.forEach { (key, raw) -> out[key] = renderText(raw, vars, builtins) }
        return out
    }

    /**
     * 单个字符串的占位符替换：插件变量（`{account}` / `{sid}` …）+ 内置变量。
     *
     * 先插件变量、后内置变量 —— 同名的插件变量优先（某平台把 `timestamp` 抽成了变量，
     * 后续步骤就该用它，而不是现算值）。不含 `{` 的字符串原样返回。
     */
    private fun renderText(raw: String, vars: Map<String, String>, builtins: Map<String, String>): String {
        if (raw.isEmpty() || !raw.contains('{')) return raw
        var value = raw
        vars.forEach { (name, replacement) ->
            if (value.contains("{$name}")) value = value.replace("{$name}", replacement)
        }
        builtins.forEach { (name, replacement) ->
            if (value.contains("{$name}")) value = value.replace("{$name}", replacement)
        }
        return value
    }

    private fun encodeForm(fields: Map<String, String>): String =
        fields.entries.joinToString("&") { (k, v) ->
            URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8")
        }

    private fun originOf(url: String): String = runCatching {
        val u = java.net.URI(url)
        val host = u.host ?: return ""
        val port = if (u.port > 0) ":${u.port}" else ""
        "${u.scheme}://$host$port"
    }.getOrDefault("")

    private fun normalizeDomain(raw: String): String =
        raw.trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .substringBefore('/')
            .removePrefix(".")
            .trim()

    /**
     * 按 `success` 判定：`path` 取不到值 → 失败；`equals` 为空 → 取得到值即成功。
     *
     * 数字比较按标量文本比（`0` 与 `0.0` 等价，避免不同 org.json 实现把整数解析成 Double 时误判）。
     */
    private fun judge(text: String, path: String, equals: String?): Boolean {
        if (path.isBlank()) return true
        val value = jsonValue(text, path) ?: return false
        if (equals == null) return true
        return scalarText(value) == equals.trim()
    }

    /**
     * 从最后一步的响应里按 [PluginManifest.LoginSpec.extraFrom] 提取额外凭证。
     *
     * 值的两种写法：
     * - **JSON 路径**（`data.access_token`）：老写法，从响应取值（可能是数字/布尔，原样存）；
     * - **模板**（含 `{`，如 `{token}` / `Bearer {token}`）：用变量表（含内置变量）渲染成文本，
     *   给「令牌是前面步骤抽出来的、最后一步响应里没有」的平台用。
     */
    private fun extractExtra(text: String, spec: PluginManifest.LoginSpec, vars: Map<String, String>): JSONObject {
        val out = JSONObject()
        var builtins: Map<String, String>? = null
        spec.extraFrom.forEach { (name, source) ->
            if (name.isBlank() || source.isBlank()) return@forEach
            if (source.contains('{')) {
                val values = builtins ?: builtinVars().also { builtins = it }
                val rendered = renderText(source, vars, values)
                if (rendered.isNotBlank()) out.put(name, rendered)
                return@forEach
            }
            val value = jsonValue(text, source) ?: return@forEach
            if (value == JSONObject.NULL) return@forEach
            out.put(name, value)
        }
        return out
    }

    /**
     * 从响应里按步骤声明的 `extract` 抽变量：`{变量名: JSON 路径}`。
     *
     * 抽不到 / 值为 null 时**不写**变量，后续步骤里的 `{变量名}` 会原样留在请求里（一眼能看出漏了），
     * 而不是被替换成空串悄悄发出去。
     */
    private fun extractVars(text: String, extract: Map<String, String>): Map<String, String> {
        if (extract.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        extract.forEach { (name, path) ->
            if (name.isBlank() || path.isBlank()) return@forEach
            val value = jsonValue(text, path) ?: return@forEach
            if (value == JSONObject.NULL) return@forEach
            out[name] = scalarText(value)
        }
        return out
    }

    /**
     * 极简 JSON 路径取值：`code` / `data.token` / `data.list[0].url`。
     *
     * 只支持点号分段与数组下标 —— 够表达 `success.path` 与 `extraFrom`，也避免为了取一个字段引入表达式引擎。
     */
    internal fun jsonValue(text: String, path: String): Any? {
        if (path.isBlank() || text.isBlank()) return null
        val root: Any = runCatching { JSONObject(text) }.getOrNull()
            ?: runCatching { JSONArray(text) }.getOrNull()
            ?: return null
        var node: Any? = root
        for (raw in path.split('.')) {
            if (node == null) return null
            var segment = raw.trim()
            if (segment.isEmpty()) continue
            var index: Int? = null
            val bracket = segment.indexOf('[')
            if (bracket > 0 && segment.endsWith("]")) {
                index = segment.substring(bracket + 1, segment.length - 1).toIntOrNull()
                segment = segment.substring(0, bracket)
            }
            var next: Any? = when (val current = node) {
                is JSONObject -> if (current.has(segment) && !current.isNull(segment)) current.opt(segment) else null
                is JSONArray -> segment.toIntOrNull()?.let { i ->
                    if (i >= 0 && i < current.length()) current.opt(i) else null
                }

                else -> null
            }
            val idx = index
            if (idx != null) {
                val array = next as? JSONArray
                next = if (array != null && idx >= 0 && idx < array.length()) array.opt(idx) else null
            }
            node = next
        }
        return node
    }

    /** 标量转文本：数字去掉多余的 `.0`，null 视为空串 */
    private fun scalarText(value: Any?): String = when (value) {
        null, JSONObject.NULL -> ""
        is Number -> {
            val d = value.toDouble()
            if (d.isFinite() && d == Math.floor(d) && Math.abs(d) < 1e15) d.toLong().toString() else d.toString()
        }

        else -> value.toString()
    }

    /** 在验证码响应里找第一个像图片地址的字符串（没配 `imagePath` 时的兜底） */
    private fun firstImageLike(obj: JSONObject): String? {
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = obj.opt(key) ?: continue
            when (value) {
                is String -> if (value.startsWith("http", true) || value.startsWith("data:image", true)) return value
                is JSONObject -> firstImageLike(value)?.let { return it }
                else -> Unit
            }
        }
        return null
    }
}
