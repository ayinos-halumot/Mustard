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
import java.util.UUID

/**
 * 插件通用登录引擎：**只按 `plugin.json` 的 `login` 配置办事**，不认识任何具体平台。
 *
 * 界面在 [com.mustard.app.ui.login.GenericLoginScreen]，本对象负责它背后的四件事：
 *
 * 1. **发请求**：按 [PluginManifest.LoginSpec.api] / [PluginManifest.LoginSpec.method] /
 *    [PluginManifest.LoginSpec.body] 模板组请求（`{account}` / `{password}` / `{smsCode}` / `{captcha}` 占位符），
 *    走项目已有的网络层 [HttpClients.apiClient]（与各平台 API 同一个 OkHttp 实例：共用代理、连接池、UA 口径）。
 * 2. **判成功**：按 [PluginManifest.LoginSpec.successPath] + [PluginManifest.LoginSpec.successEquals]
 *    从响应 JSON 取值比对；没配 `success` 时只要求 HTTP 2xx。
 * 3. **取凭证**：抓 [PluginManifest.LoginSpec.cookieDomains] 的 Cookie（响应 `Set-Cookie` 优先，
 *    再补 [CookieManager] 里这些域的整域 Cookie），并按 [PluginManifest.LoginSpec.extraFrom] 从响应
 *    JSON 里提取额外凭证（token / deviceId 之类）。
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

    // ======================= 对外入口（界面按 tab 调这几个） =======================

    /** 账号密码登录（配置了图形验证码时一并带上 [captcha]） */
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
        return submit(
            context = context,
            plugin = plugin,
            url = spec.api,
            method = spec.method,
            template = spec.body,
            vars = mapOf("account" to account, "password" to password, "captcha" to captcha),
            contentType = spec.contentType,
            headers = spec.headers,
            successPath = spec.successPath,
            successEquals = spec.successEquals,
            captchaField = if (spec.supportsCaptcha) spec.captchaField else "",
            captcha = captcha
        )
    }

    /** 短信登录：提交到账号接口 [PluginManifest.LoginSpec.api]，占位符用 `{account}` + `{smsCode}` */
    suspend fun loginWithSms(
        context: Context,
        plugin: PluginManifest,
        account: String,
        code: String
    ): Outcome {
        val spec = plugin.login ?: return Outcome(false, errorText(R.string.lg_generic_login_failed))
        if (!spec.supportsSms) return Outcome(false, errorText(R.string.lg_generic_login_unsupported))
        if (account.isBlank() || code.isBlank()) return Outcome(false, errorText(R.string.lg_generic_login_failed))
        return submit(
            context = context,
            plugin = plugin,
            url = spec.api,
            method = spec.method,
            template = spec.body,
            vars = mapOf("account" to account, "smsCode" to code),
            contentType = spec.contentType,
            headers = spec.headers,
            successPath = spec.successPath,
            successEquals = spec.successEquals
        )
    }

    /** 发送短信验证码：只看 [PluginManifest.LoginSpec.smsApi] 的响应，不落库 */
    suspend fun sendSms(context: Context, plugin: PluginManifest, account: String): Outcome {
        val spec = plugin.login ?: return Outcome(false, errorText(R.string.lg_generic_network_error))
        if (!spec.supportsSms) return Outcome(false, errorText(R.string.lg_generic_login_unsupported))
        if (account.isBlank()) return Outcome(false, errorText(R.string.lg_generic_login_failed))
        // 与 webviewEval / openWeb / download 同一道闸：请求域名必须在插件的 request: 白名单里
        denyHost(plugin, spec.smsApi)?.let { return it }
        val fields = render(spec.smsBody, mapOf("account" to account, "phone" to account))
        val res = execute(
            url = spec.smsApi,
            method = spec.smsMethod,
            contentType = if (spec.smsBody.isEmpty()) PluginLoginBody.FORM else spec.contentType,
            fields = fields,
            headers = spec.headers,
            ua = uaOf(plugin, spec)
        )
        if (res.error != null) return Outcome(false, errorText(R.string.lg_generic_network_error))
        if (res.status !in 200..299) return Outcome(false, errorText(R.string.lg_generic_network_error))
        val path = spec.smsSuccessPath
        val equals = spec.smsSuccessEquals
        if (!judge(res.text, path, equals)) return Outcome(false, errorText(R.string.lg_generic_sms_failed))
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
     * 拼一份 Cookie 头：先放本次响应 `Set-Cookie` 给的那些（登录刚签发，最新鲜），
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
     * 该配置对应的「要抓 Cookie 的主机」：cookieDomains（补 www. 变体）+ 接口/网页登录地址的主机。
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
        hostOf(spec.api)?.let { out.add(it) }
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

    // ======================= 单次提交（发请求 → 判定 → 抓凭证 → 双写） =======================

    private suspend fun submit(
        context: Context,
        plugin: PluginManifest,
        url: String,
        method: String,
        template: Map<String, String>,
        vars: Map<String, String>,
        contentType: String,
        headers: Map<String, String>,
        successPath: String,
        successEquals: String?,
        captchaField: String = "",
        captcha: String = ""
    ): Outcome {
        if (url.isBlank()) return Outcome(false, errorText(R.string.lg_generic_login_unsupported))
        val spec = plugin.login ?: return Outcome(false, errorText(R.string.lg_generic_login_failed))
        // 登录接口的域名必须是插件声明过的（明文密码只允许发到 request: 白名单内的域）
        denyHost(plugin, url)?.let { return it }
        val fields = render(template, vars).toMutableMap()
        // 验证码键可能不在 body 模板里（有的平台把它拼在 URL 上，这里统一放进请求体）
        if (captchaField.isNotBlank() && captcha.isNotBlank()) fields[captchaField] = captcha

        // ★ 登录请求禁用 GET/HEAD：字段（密码 / 短信码）会被拼进 URL，进而落进诊断日志、代理日志、
        //   服务端访问日志。清单里写了 GET 就归一成 POST（body 模板照旧按 contentType 编码），
        //   并记一条 warn 方便排查「为什么这个插件突然登不上」。
        val safeMethod = if (method.uppercase() in GET_LIKE_METHODS) "POST" else method
        if (safeMethod != method) {
            DiagnosticLog.warn(
                "plugin_login",
                "method_normalized",
                "plugin=${plugin.id} from=${method.uppercase()} to=$safeMethod"
            )
        }

        val res = execute(url, safeMethod, contentType, fields, headers, uaOf(plugin, spec))
        if (res.error != null) {
            // 异常信息里可能带完整 URL（GET 场景会含查询串里的密码）：过一遍脱敏再落日志
            DiagnosticLog.error(
                "plugin_login",
                "request_failed",
                code = plugin.id,
                summary = LogRedactor.line(res.error)
            )
            return Outcome(false, errorText(R.string.lg_generic_network_error))
        }
        if (res.status !in 200..299) return Outcome(false, errorText(R.string.lg_generic_login_failed))
        if (!judge(res.text, successPath, successEquals)) {
            return Outcome(false, errorText(R.string.lg_generic_login_failed))
        }

        // CookieManager 只能在主线程用（后台线程没有 Looper）
        val cookie = withContext(Dispatchers.Main) { harvestCookies(plugin, spec, res.setCookie) }
        val extra = extractExtra(res.text, spec)
        if (cookie.isBlank() && extra.length() == 0) {
            // 接口说成功但一个凭证都没拿到：不报成功，否则插件侧仍是「未登录」的假状态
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
        val label = AppStrings.get(R.string.lg_generic_account_label_for, plugin.name).ifBlank { plugin.name }
        val existing = PluginAccounts.active(context, plugin.id)
        val id = existing?.id ?: UUID.randomUUID().toString()
        val effectiveExtra = extra
            ?: runCatching { JSONObject(existing?.extra.orEmpty()) }.getOrDefault(JSONObject())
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

    /** 模板占位符替换：`{account}` / `{password}` / `{smsCode}` / `{captcha}` */
    private fun render(template: Map<String, String>, vars: Map<String, String>): Map<String, String> {
        if (template.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>(template.size)
        template.forEach { (key, raw) ->
            var value = raw
            vars.forEach { (name, replacement) ->
                if (value.contains("{$name}")) value = value.replace("{$name}", replacement)
            }
            out[key] = value
        }
        return out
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

    /** 从响应 JSON 按 [PluginManifest.LoginSpec.extraFrom] 提取额外凭证 */
    private fun extractExtra(text: String, spec: PluginManifest.LoginSpec): JSONObject {
        val out = JSONObject()
        spec.extraFrom.forEach { (name, path) ->
            val value = jsonValue(text, path) ?: return@forEach
            if (value == JSONObject.NULL) return@forEach
            out.put(name, value)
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
