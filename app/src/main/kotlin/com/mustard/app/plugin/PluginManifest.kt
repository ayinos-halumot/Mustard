package com.mustard.app.plugin

import org.json.JSONArray
import org.json.JSONObject

/**
 * 插件清单（`plugin.json`）。
 *
 * 两类插件：
 * - [TYPE_MEDIA] 媒体解析：链接 → 媒体列表
 * - [TYPE_DRIVE] 网盘：分享链接 → 文件列表 / 直链
 *
 * 图标：包根目录的 `icon.png`（512×512，可选）。宿主把它显示在账号列表、
 * 插件列表与解析结果里；缺失时 UI 用首字母色块兜底。
 */
data class PluginManifest(
    val id: String,
    val name: String,
    /**
     * 插件版本：语义化 **`大.次.小`** / **`大.次.小-devN`**（如 `1.12.0-dev3`），含义、比较与旧整数兼容见 [PluginVersion]。
     *
     * 解析统一走 [PluginVersion.normalize]：老清单里的整数 `N` 读成 `1.N.0`，
     * 已装旧版的设备因此与新索引落在同一坐标系，不会漏更新。
     */
    val version: String,
    val spec: String = "1.0",
    /**
     * 插件要求的最低宿主版本（`>=` 判定，见 [PluginHostContract.satisfies]）。
     *
     * **不填 = 不限制**。现存 22 个插件全都写了 `minApp: "2.0.0"`（实测统计），
     * 而宿主当前是 `2.0.0-dev1` —— 所以 `-devN` 这类构建标签不参与比较（详见 [PluginHostContract]），
     * 否则这条闸门一上就把 22 个插件全部挡在门外。
     */
    val minApp: String = "",
    val type: String = TYPE_MEDIA,
    val description: String = "",
    val match: List<String> = emptyList(),
    /**
     * 权限清单，**未声明即拒绝**（见 [has]）。
     *
     * 写法：`request:<domain>` / `session` / `login` / `download` / `webview`（老能力），
     * 以及插件能力层新增的 `kv` / `eval` / `web`（见 [PluginPermissions]）。
     * ★ 解析**不做白名单过滤**：宿主不认识的自定义权限名也原样保留 —— 所以宿主加新能力名时
     *   不需要改这里的解析，老插件（只声明老权限）也不受影响。
     */
    val permissions: List<String> = emptyList(),
    val ua: String = "",
    val timeoutSec: Int = 40,
    val icon: String = "icon.png",
    val login: LoginSpec? = null,
    val settings: List<SettingSpec> = emptyList()
) {
    /** 权限是否声明（未声明即拒绝） */
    fun has(perm: String): Boolean =
        permissions.any { it == perm || it.startsWith("$perm:") }

    /** 请求某个域名是否被允许：`request:*.example.com` / `request:example.com` */
    fun allowsHost(host: String): Boolean {
        val h = host.lowercase()
        return permissions.any { p ->
            if (!p.startsWith("request:")) return@any false
            val pattern = p.removePrefix("request:").lowercase()
            when {
                pattern == "*" -> true
                pattern.startsWith("*.") -> h == pattern.removePrefix("*.") || h.endsWith(pattern.removePrefix("*"))
                else -> h == pattern || h.endsWith(".$pattern")
            }
        }
    }

    /** 链接是否由该插件处理 */
    fun matches(url: String): Boolean = match.any { r ->
        runCatching { Regex(r).containsMatchIn(url) }.getOrDefault(false)
    }

    /**
     * `login` 配置：**登录入口与登录方式全部由插件清单声明**，宿主不写死任何平台。
     *
     * 两段并存（新配置只用第二段，老插件的 `plugin.json` 不需要改）：
     * - **老段**（[url] / [domains] / [ua] / [script]）：只描述「打开哪个网页登录」，
     *   由 [com.mustard.app.plugin.PluginLoginActivity] 的通用 WebView 使用；
     * - **新段**（[api] / [body] / [successPath] …）：配置驱动的账号登录 —— 宿主按它渲染表单、
     *   发请求、判定成功、抓 [cookieDomains] 的 Cookie 与 [extraFrom] 的额外凭证，
     *   插件一行代码都不用写。入口页见 [com.mustard.app.ui.login.GenericLoginScreen]。
     *
     * 各 tab 的显隐规则（[com.mustard.app.ui.login.GenericLoginScreen] 依此渲染）：
     * | tab | 出现条件 |
     * |---|---|
     * | 账号登录 | [mode] 不是 `web` / `cookie`，且 [api] 或 [steps] 非空 |
     * | 短信登录 | [mode] 是 `generic`，且 [smsApi] 非空 |
     * | 网页登录 | [mode] 不是 `cookie`，且 [webEntry] 非空 |
     * | 手动填 Cookie | 恒定显示（最后的兜底入口，不依赖任何配置） |
     */
    data class LoginSpec(
        // ---------------- 老段：网页登录 ----------------
        val url: String = "",
        val domains: List<String> = emptyList(),
        val ua: String = "",
        val fresh: Boolean = false,
        val script: String = "",
        // ---------------- 新段：配置驱动的账号登录 ----------------
        /** 登录形态：`generic`（账号 / 短信 / 网页 / Cookie 四入口）| `web`（只网页+Cookie）| `cookie`（只手动填） */
        val mode: String = PluginLoginMode.GENERIC,
        /** 顶部标题；留空 = 「插件名 + 登录」 */
        val title: String = "",
        /**
         * 插件自带登录页：[mode] 为 [PluginLoginMode.PAGE] 时，插件包内的 HTML 相对路径（如 `login.html`）。
         *
         * ★ 页面由宿主以 `https://mustard.local/<插件id>/<page>` 供货（文件取自
         *   `files/plugins/<插件id>/`），作者用 `mustard.loginDone({ok, cookie?, extra?, message?})` 交回结果。
         * ★ **只对「Mustard 官方库」来源的插件生效**（判定见 [PluginOrigin]）；第三方来源按「不允许」处理，
         *   入口仍走默认登录页。留空 = 用 `login.html`。
         */
        val page: String = "",
        /** 账号输入框标题（如「手机号 / 邮箱」）；留空用通用文案 */
        val accountLabel: String = "",
        /** 账号登录接口（单步登录）。写了 [steps] 时以 [steps] 为准，本字段只作兼容保留 */
        val api: String = "",
        val method: String = "POST",
        /** 请求体模板：值里的 `{account}` / `{password}` / `{captcha}` / `{smsCode}` 由宿主替换 */
        val body: Map<String, String> = emptyMap(),
        /** 额外请求头（可选） */
        val headers: Map<String, String> = emptyMap(),
        /** 请求体编码：`json`（默认）| `form` */
        val contentType: String = PluginLoginBody.JSON,
        /** 成功判定：从响应 JSON 取值用的路径，如 `code` / `data.status`。留空 = HTTP 2xx 即成功 */
        val successPath: String = "",
        /** 成功判定：期望值（`0` / `"OK"` / `true`）。null = 只要求 [successPath] 取得到值 */
        val successEquals: String? = null,
        /** 登录成功后要抓 Cookie 的域（含子域），如 `["pan.quark.cn"]` */
        val cookieDomains: List<String> = emptyList(),
        /**
         * 额外凭证：`{"token": "data.token"}` = 从响应 JSON 按路径取值后写进账号 extra。
         *
         * 值里含 `{…}` 时按模板渲染（如 `{"account": "{account}"}` / `{"token": "Bearer {token}"}`），
         * 变量来自内置变量与 [steps] 的 [PluginLoginStep.extract]。
         */
        val extraFrom: Map<String, String> = emptyMap(),
        /**
         * 多步登录（可选）：非空时按顺序执行，[api] / [method] / [body] / [success] 不再参与。
         *
         * 一步一个请求：每步可从自己的响应里抽变量（[PluginLoginStep.extract]）喂给后面的步骤——
         * 后续步骤的 `api` / `body` / `headers` 里写 `{变量名}` 即可。除插件变量外还支持内置变量
         * `{timestamp}` / `{timestampS}` / `{uuid}` / `{random16}` / `{random32}` / `{deviceId}`
         * （见 [com.mustard.app.plugin.PluginGenericLogin]）。
         *
         * ★ 任一步响应里的 `Set-Cookie` 都会进 Cookie 罐（中间跳转下发登录态的平台靠这条）。
         * ★ 各步自己写了 `success` 的按它判定；最后一步决定最终成败。
         */
        val steps: List<PluginLoginStep> = emptyList(),
        /** 网页登录地址；留空回落到老段 [url] */
        val webUrl: String = "",
        /** 网页登录「登录完成」的页面地址正则（可选）：当前 URL 命中即认为登录完成 */
        val webSuccessUrl: String = "",
        /** 网页登录「登录完成」的必需 Cookie 名（可选）：全部出现才认为登录完成 */
        val webRequiredCookies: List<String> = emptyList(),
        /**
         * 网页登录时从页面里取的额外凭证：`{"token": "localStorage.getItem('token')"}`。
         *
         * 值是**在网页里求值的 JS 表达式**，结果并入账号 `extra`（与 [extraFrom] 的产物同一个池子）。
         * 给「登录态存在 localStorage、Cookie 里没有令牌」的平台用（如把网页登录换成插件登录时补 token）。
         */
        val webExtract: Map<String, String> = emptyMap(),
        /** 账号设置页地址（非空时登录页底部显示「前往设置」入口） */
        val helpUrl: String = "",
        // ---------------- 短信登录 ----------------
        val smsApi: String = "",
        val smsMethod: String = "POST",
        val smsBody: Map<String, String> = emptyMap(),
        /** 短信接口的成功判定；留空沿用 [successPath] / [successEquals] */
        val smsSuccessPath: String = "",
        val smsSuccessEquals: String? = null,
        /** 发码响应里抽出来的变量：`{变量名: 响应 JSON 路径}`，提交时用 `{变量名}` 引用 */
        val smsExtract: Map<String, String> = emptyMap(),
        /** 短信**提交**接口：与发码接口不同时写（迅雷 `sendsms` → `smslogin`） */
        val smsSubmitApi: String = "",
        /** 短信提交方法；留空沿用 [smsMethod] */
        val smsSubmitMethod: String = "",
        /** 短信提交请求体；留空沿用 [smsBody] */
        val smsSubmitBody: Map<String, String> = emptyMap(),
        /** 短信提交的请求体编码；留空沿用 [contentType] */
        val smsSubmitContentType: String = "",
        /** 短信提交拆成多步时写这里（如「校验验证码 → 换登录态」），非空时优先于 [smsSubmitApi] */
        val smsSubmitSteps: List<PluginLoginStep> = emptyList(),
        // ---------------- 图形验证码（可选） ----------------
        /** 验证码接口（GET）；非空时账号表单多一个验证码输入框 */
        val captchaApi: String = "",
        val captchaMethod: String = "GET",
        /** 提交登录时验证码写进 body 的这个键 */
        val captchaField: String = "captcha",
        /** 从验证码响应 JSON 里取图片地址的路径（如 `data.img`）；留空则自动识别 URL / data URI */
        val captchaImagePath: String = ""
    ) {
        /** 账号登录 tab 是否出现 */
        val supportsAccount: Boolean
            get() = mode != PluginLoginMode.WEB && mode != PluginLoginMode.COOKIE &&
                (api.isNotBlank() || steps.any { it.api.isNotBlank() })

        /** 短信登录 tab 是否出现 */
        val supportsSms: Boolean
            get() = mode == PluginLoginMode.GENERIC && smsApi.isNotBlank()

        /** 网页登录 tab 是否出现 */
        val supportsWeb: Boolean
            get() = mode != PluginLoginMode.COOKIE && webEntry.isNotBlank()

        /** 是否配置了图形验证码 */
        val supportsCaptcha: Boolean
            get() = mode != PluginLoginMode.WEB && mode != PluginLoginMode.COOKIE && captchaApi.isNotBlank()

        /** 网页登录地址：新段 [webUrl] 优先，回落到老段 [url] */
        val webEntry: String
            get() = webUrl.ifBlank { url }

        /** 是否有任何「自动」登录入口（账号 / 短信 / 网页）；没有时只剩手动填 Cookie */
        val hasAutoLogin: Boolean
            get() = supportsAccount || supportsSms || supportsWeb
    }

    data class SettingSpec(
        val key: String,
        val label: String,
        val type: String = SettingType.SWITCH,   // switch | select | input | button
        val default: String = "",
        val describe: String = "",
        val secret: Boolean = false,
        val options: List<Pair<String, String>> = emptyList() // value to label
    )

    /** 设置项类型：布尔开关 */
    object SettingType {
        const val SWITCH = "switch"
        const val SELECT = "select"
        const val INPUT = "input"
        const val BUTTON = "button"
    }

    companion object {
        const val TYPE_MEDIA = "media"
        const val TYPE_DRIVE = "drive"

        fun parse(json: String): PluginManifest {
            val o = JSONObject(json)
            val login = o.optJSONObject("login")?.let { l ->
                val success = l.optJSONObject("success")
                val sms = l.optJSONObject("sms")
                // 短信接口没单独写 success 时沿用账号接口的判定（多数平台同源同口径）
                val smsSuccess = sms?.optJSONObject("success") ?: success
                val captcha = l.optJSONObject("captcha")
                val web = l.optJSONObject("web")
                LoginSpec(
                    url = l.optString("url"),
                    domains = l.optJSONArray("domains").toStringList(),
                    ua = l.optString("ua"),
                    fresh = l.optBoolean("fresh", false),
                    script = l.optString("script"),
                    mode = l.optString("mode", PluginLoginMode.GENERIC).trim().lowercase(),
                    title = l.optString("title"),
                    page = l.optString("page", "").trim(),
                    accountLabel = l.optJSONObject("account")?.optString("label").orEmpty(),
                    api = l.optString("api"),
                    method = l.optString("method", "POST").trim().uppercase().ifBlank { "POST" },
                    body = l.optJSONObject("body").toStringMap(),
                    headers = l.optJSONObject("headers").toStringMap(),
                    contentType = l.optString("contentType", PluginLoginBody.JSON).trim().lowercase(),
                    successPath = success?.optString("path").orEmpty(),
                    successEquals = success?.optScalarOrNull("equals"),
                    cookieDomains = l.optJSONArray("cookieDomains").toStringList(),
                    extraFrom = l.optJSONObject("extraFrom").toStringMap(),
                    steps = parseSteps(l.optJSONArray("steps")),
                    webUrl = web?.optString("url").orEmpty(),
                    webSuccessUrl = web?.optString("successUrl").orEmpty(),
                    webRequiredCookies = web?.optJSONArray("requiredCookies").toStringList(),
                    webExtract = web?.optJSONObject("extract").toStringMap(),
                    helpUrl = l.optString("helpUrl"),
                    smsApi = sms?.optString("api").orEmpty(),
                    smsMethod = sms?.optString("method", "POST").orEmpty().trim().uppercase().ifBlank { "POST" },
                    smsBody = sms?.optJSONObject("body").toStringMap(),
                    smsSuccessPath = smsSuccess?.optString("path").orEmpty(),
                    smsSuccessEquals = smsSuccess?.optScalarOrNull("equals"),
                    smsExtract = sms?.optJSONObject("extract").toStringMap(),
                    smsSubmitApi = sms?.optString("submitApi").orEmpty(),
                    smsSubmitMethod = sms?.optString("submitMethod", "").orEmpty().trim().uppercase(),
                    smsSubmitBody = sms?.optJSONObject("submitBody").toStringMap(),
                    smsSubmitContentType = sms?.optString("submitContentType", "").orEmpty().trim().lowercase(),
                    smsSubmitSteps = parseSteps(sms?.optJSONArray("submitSteps")),
                    captchaApi = captcha?.optString("api").orEmpty(),
                    captchaMethod = captcha?.optString("method", "GET").orEmpty().trim().uppercase().ifBlank { "GET" },
                    captchaField = captcha?.optString("field", "captcha").orEmpty().ifBlank { "captcha" },
                    captchaImagePath = captcha?.optString("imagePath").orEmpty()
                )
            }
            val settings = ArrayList<SettingSpec>()
            o.optJSONArray("settings")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    val options = ArrayList<Pair<String, String>>()
                    s.optJSONArray("options")?.let { opts ->
                        for (j in 0 until opts.length()) {
                            val op = opts.optJSONObject(j) ?: continue
                            options.add(op.optString("value") to op.optString("label", op.optString("value")))
                        }
                    }
                    settings.add(
                        SettingSpec(
                            key = s.optString("key"),
                            label = s.optString("label", s.optString("key")),
                            type = s.optString("type", SettingType.SWITCH),
                            default = s.optScalar("default"),
                            describe = s.optString("describe"),
                            secret = s.optBoolean("secret", false),
                            options = options
                        )
                    )
                }
            }
            return PluginManifest(
                id = o.optString("id"),
                name = o.optString("name", o.optString("id")),
                version = PluginVersion.fromJson(o),
                spec = o.optString("spec", "1.0"),
                minApp = o.optString("minApp", "").trim(),
                type = o.optString("type", TYPE_MEDIA),
                description = o.optString("description"),
                match = o.optJSONArray("match").toStringList(),
                permissions = o.optJSONArray("permissions").toStringList(),
                ua = o.optString("ua"),
                timeoutSec = o.optInt("timeoutSec", 40),
                icon = o.optString("icon", "icon.png"),
                login = login,
                settings = settings
            )
        }

        private fun JSONArray?.toStringList(): List<String> {
            if (this == null) return emptyList()
            return (0 until length()).mapNotNull { optString(it).takeIf { s -> s.isNotBlank() } }
        }

        /**
         * 读 `login.steps[]` / `login.sms.submitSteps[]`：一步一个对象。
         *
         * 单步里 `method` 缺省 POST、`contentType` 缺省空（= 沿用 `login.contentType`）；
         * `success` / `extract` 都是可选，没写就是「HTTP 2xx 即通过、不抽变量」。
         */
        private fun parseSteps(arr: JSONArray?): List<PluginLoginStep> {
            if (arr == null) return emptyList()
            val out = ArrayList<PluginLoginStep>(arr.length())
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val success = s.optJSONObject("success")
                out.add(
                    PluginLoginStep(
                        api = s.optString("api"),
                        method = s.optString("method", "POST").trim().uppercase().ifBlank { "POST" },
                        body = s.optJSONObject("body").toStringMap(),
                        headers = s.optJSONObject("headers").toStringMap(),
                        contentType = s.optString("contentType", "").trim().lowercase(),
                        successPath = success?.optString("path").orEmpty(),
                        successEquals = success?.optScalarOrNull("equals"),
                        extract = s.optJSONObject("extract").toStringMap()
                    )
                )
            }
            return out
        }

        /**
         * 读一个标量并转成字符串。
         *
         * `settings[].default` 允许写 `true` / `1080` 这类非字符串字面量（见 plugin.json 示例），
         * 而各家 org.json 实现对 `optString` 的行为不完全一致（有的只认 String），
         * 所以先 `opt` 再自己 toString，保证布尔/数字都能落到字符串上。
         */
        private fun JSONObject.optScalar(name: String, fallback: String = ""): String {
            val v = opt(name) ?: return fallback
            if (v == JSONObject.NULL) return fallback
            return v.toString()
        }

        /** 同 [optScalar]，但缺省时返回 null（`success.equals` 用：null = 只要取得到值就算成功） */
        private fun JSONObject.optScalarOrNull(name: String): String? {
            val v = opt(name) ?: return null
            if (v == JSONObject.NULL) return null
            return v.toString()
        }

        /**
         * 把 `login.body` / `login.extraFrom` / `login.headers` 这类「键 → 字符串」对象读成 Map。
         *
         * 值允许写数字 / 布尔（如 `{"code": 0}`），统一 `toString()` 成字符串，
         * 与 [optScalar] 保持同一口径。
         */
        private fun JSONObject?.toStringMap(): Map<String, String> {
            if (this == null) return emptyMap()
            val out = LinkedHashMap<String, String>()
            val keys = keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = opt(k) ?: continue
                if (v == JSONObject.NULL) continue
                out[k] = v.toString()
            }
            return out
        }
    }
}

/**
 * `login.steps[]` / `login.sms.submitSteps[]` 的一步。
 *
 * 字段口径与 [PluginManifest.LoginSpec] 的老字段一一对应（api / method / body / headers /
 * contentType / success），另加 [extract]：从**本步**响应里抽变量，供后续步骤用 `{变量名}` 引用。
 *
 * @property api 请求地址；可含 `{变量名}` 与内置变量（`{timestamp}` 等）
 * @property method 请求方法。GET / HEAD 只有在渲染后请求体为空时才按原方法发，有字段一律改 POST
 * @property body 请求体模板（JSON 或表单，由 [contentType] 决定）
 * @property headers 本步额外请求头；与 `login.headers` 合并，同名时本步优先
 * @property contentType `json` / `form`；空 = 沿用 `login.contentType`
 * @property successPath 本步成功判定：响应 JSON 路径；留空 = HTTP 2xx 即通过
 * @property successEquals 成功判定期望值；null = 取得到值即可
 * @property extract `{变量名: 响应 JSON 路径}`，抽到的值写进变量表（值可能是数字/布尔，统一转文本）
 */
data class PluginLoginStep(
    val api: String = "",
    val method: String = "POST",
    val body: Map<String, String> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
    val contentType: String = "",
    val successPath: String = "",
    val successEquals: String? = null,
    val extract: Map<String, String> = emptyMap()
)

/**
 * `plugin.json` 的 `login.mode` 取值。
 *
 * - [GENERIC]：账号 / 短信 / 网页 / 手动填 Cookie 四个入口按配置出现（默认）
 * - [WEB]：只「网页登录 + 手动填 Cookie」（平台没有可直连的账号接口时用）
 * - [COOKIE]：只「手动填 Cookie」
 *
 * 手动填 Cookie 在任何 mode 下都保留 —— 它是所有平台最后的兜底入口。
 */
object PluginLoginMode {
    const val GENERIC = "generic"
    const val WEB = "web"
    const val COOKIE = "cookie"

    /**
     * 插件自带登录页：清单里声明 `login.page`，宿主打开 [PluginLoginWebActivity]。
     *
     * ★ 只对「Mustard 官方库」来源的插件开放（见 [PluginOrigin]），第三方来源一律回落默认登录页。
     * ★ 与其它 mode 不同，这个模式**不经过** [com.mustard.app.ui.login.GenericLoginScreen]。
     */
    const val PAGE = "page"
}

/** `plugin.json` 的 `login.contentType` 取值：请求体是 JSON 还是 `application/x-www-form-urlencoded` */
object PluginLoginBody {
    const val JSON = "json"
    const val FORM = "form"
}
