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

package com.mustard.app.data.repository

import android.content.Context
import com.mustard.app.R
import com.mustard.app.data.network.ShareLinkParser
import com.mustard.app.data.network.model.DownloadLink
import com.mustard.app.data.network.model.ShareFile
import com.mustard.app.data.network.model.ShareSession
import com.mustard.app.plugin.PluginHostContract
import com.mustard.app.plugin.PluginManifest
import com.mustard.app.plugin.PluginRuntime
import com.mustard.app.plugin.PluginStore
import com.mustard.app.util.AppStrings
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 网盘插件解析仓库：把 `type=drive` 插件的两个动作包成 [ShareResolveRepository]，
 * 使「装了网盘插件就用插件、没装就回退内置仓库」这条调度能在同一个接口后面完成。
 *
 * 插件契约（实现见 `Mustard-Plugins 里各插件的 ui/index.html`）：
 * - `?action=list&url=<分享链接>&pwd=<提取码，可选>&pdir=<目录 fid，可选>` →
 *   `{ok, drive, shareId, title, files:[{fid,name,size,isDir}]}`
 * - `?action=direct&url=<分享链接>&fid=<文件 fid>&pdir=<所在目录，可选>` →
 *   `{ok, url, headers, filename?, size?, notice?}`
 * - 失败 `{ok:false, error:{code, message}}`
 *
 * 几个刻意的取舍：
 * 1. **登录态归插件**：插件用自己的登录页 + `PluginAccounts` 存 Cookie/token（`mustard.session()`），
 *    与宿主「网盘」页那套账号表互不相干。所以这里不读也不传宿主的 `cookie` 参数 ——
 *    两套账号体系本来就不同步，硬塞会把请求拆成「A 的直链 + B 的 Cookie」。
 * 2. **提取码要跟着走**：契约里 `list` / `direct` 都按链接现换 token，只有 `createSession` 收得到
 *    `pwd`（接口签名如此），因此把「本次分享的提取码」缓存在仓库实例上，后续每次调用补回 `?pwd=`。
 * 3. **分享链接塞进 [ShareSession.stoken]**：插件每一步都要带 `url`，而 `stoken` 在插件链路里
 *    没有第二层含义（那是夸克/UC 的短时 token），把它当「本会话的分享链接」带下去，
 *    别的调用点（`listFiles` / 取链）就能不依赖实例状态地还原出链接。
 * 4. **根目录只请求一次**：`createSession` 的 `list` 已经把根目录内容拿回来了，随后的
 *    `listFiles(根)` 直接命中缓存，避免进详情页立刻重发一次同样的请求。
 * 5. **不支持转存**：插件契约没有「转存到用户自己的网盘」，[ensureTempDir] / [transferFile] 直接
 *    给可读失败原因，而不是伪造一个 fid 让上层去撞更远的错。
 */
class PluginDriveResolveRepository(private val appContext: Context) : ShareResolveRepository {

    /** 本次分享的链接与提取码（list / direct 每次都要带；见类注释第 2、3 条） */
    @Volatile private var lastLink: String = ""

    /** 根目录缓存对应的分享 id + 内容（见类注释第 4 条） */
    @Volatile private var cachedShareId: String = ""
    @Volatile private var cachedRootFiles: List<ShareFile> = emptyList()
    @Volatile private var cachedPwd: String = ""

    // ---------------- 插件选择 ----------------

    /** 能处理该链接的网盘插件；没有就返回 null（调用方据此回退内置仓库） */
    fun pluginFor(link: String?): PluginManifest? {
        val url = link?.trim().orEmpty()
        if (url.isEmpty()) return null
        return PluginStore.all().firstOrNull {
            it.type == PluginManifest.TYPE_DRIVE && it.matches(url)
        }
    }

    /** 该链接是否由已安装的网盘插件接管 */
    fun supports(link: String?): Boolean = pluginFor(link) != null

    // ---------------- ShareResolveRepository ----------------

    /**
     * 建会话：问插件要一次根目录列表（顺带拿到 shareId / title），并把这份列表缓存下来。
     * 插件这一步同时承担了「验证提取码 / 判断是否需要登录」的职责，失败原因按错误码翻译。
     */
    override suspend fun createSession(link: String, pwd: String?, cookie: String): Result<ShareSession> {
        val plugin = pluginFor(link)
            ?: return Result.failure(
                IllegalStateException(
                    "没有能处理该链接的网盘插件：请到「设置 → 插件 → 来源库」安装对应插件"
                )
            )
        val effectivePwd = pwd?.trim().orEmpty()
        lastLink = link

        val payload = call(plugin, listQuery(link, effectivePwd, pdir = ""))
            ?: return Result.failure(IllegalStateException(noResponseText(plugin)))
        if (!payload.optBoolean("ok", false)) {
            return Result.failure(
                IllegalStateException(describe(plugin, payload, R.string.rs_file_list_failed))
            )
        }

        val shareId = payload.optString("shareId").ifBlank {
            // 插件没给 shareId（个别平台只有链接）：退回宿主自己的链接解析结果，仍拿不到就留空
            ShareLinkParser.parse(link)?.shareId.orEmpty()
        }
        val files = convertFiles(payload, pdirFid = "")
        cachedShareId = shareId
        cachedRootFiles = files
        cachedPwd = effectivePwd

        return Result.success(
            ShareSession(
                shareId = shareId,
                // 插件链路里 stoken 没有别的用途，用来带「本会话的分享链接」（见类注释第 3 条）
                stoken = link,
                title = payload.optString("title")
            )
        )
    }

    /**
     * 列目录：根目录直接用 [createSession] 缓存的那一份，子目录带 `?pdir=<目录 fid>` 再问插件。
     */
    override suspend fun listFiles(
        session: ShareSession,
        dirFid: String,
        cookie: String
    ): Result<List<ShareFile>> {
        val link = linkOf(session)
        val plugin = pluginFor(link)
            ?: return Result.failure(IllegalStateException(noPluginText()))
        if (isRootDir(dirFid) && session.shareId == cachedShareId) {
            return Result.success(cachedRootFiles)
        }

        val payload = call(plugin, listQuery(link, pwdOf(session), pdir = if (isRootDir(dirFid)) "" else dirFid))
            ?: return Result.failure(IllegalStateException(noResponseText(plugin)))
        if (!payload.optBoolean("ok", false)) {
            return Result.failure(
                IllegalStateException(describe(plugin, payload, R.string.rs_file_list_failed))
            )
        }

        val files = convertFiles(payload, pdirFid = if (isRootDir(dirFid)) "" else dirFid)
        if (isRootDir(dirFid)) {
            cachedShareId = session.shareId
            cachedRootFiles = files
        }
        return Result.success(files)
    }

    /**
     * 转存到自己网盘：插件契约里没有这个动作（只有 list / direct），直接给可读原因。
     */
    override suspend fun ensureTempDir(cookie: String): Result<String> =
        Result.failure(UnsupportedOperationException(TRANSFER_UNSUPPORTED))

    override suspend fun transferFile(
        session: ShareSession,
        file: ShareFile,
        toDirFid: String,
        cookie: String
    ): Result<String> = Result.failure(UnsupportedOperationException(TRANSFER_UNSUPPORTED))

    /** 按 fid 取直链（个人盘语义）：插件按「分享链接 + fid」现场换直链 */
    override suspend fun getDownloadLink(fid: String, cookie: String): Result<DownloadLink> =
        direct(
            plugin = pluginFor(lastLink),
            link = lastLink,
            pwd = "",
            pdirFid = "",
            fid = fid,
            fallbackName = "",
            fallbackSize = 0L
        )

    /** 分享文件取直链（转存后取链的老语义）：插件一律走 `direct`，不转存 */
    override suspend fun getShareDownloadLink(
        session: ShareSession,
        file: ShareFile,
        cookie: String
    ): Result<DownloadLink> = directFor(session, file)

    /**
     * 免转存取链：插件本来就是「按分享凭证直接换直链」，与 [getShareDownloadLink] 同一条路
     * （多给一个覆写是为了别落回接口默认实现——那条默认实现会再调一次 [getShareDownloadLink]，
     * 虽结论相同，但会让调用链上多一层无意义的间接）。
     */
    override suspend fun getShareDownloadLinkWithoutSave(
        session: ShareSession,
        file: ShareFile,
        cookie: String
    ): Result<DownloadLink> = directFor(session, file)

    // ---------------- 内部实现 ----------------

    private suspend fun directFor(session: ShareSession, file: ShareFile): Result<DownloadLink> {
        val link = linkOf(session)
        return direct(
            plugin = pluginFor(link),
            link = link,
            pwd = pwdOf(session),
            pdirFid = file.pdirFid,
            fid = file.fid,
            fallbackName = file.fname,
            fallbackSize = file.fsize
        )
    }

    private suspend fun direct(
        plugin: PluginManifest?,
        link: String,
        pwd: String,
        pdirFid: String,
        fid: String,
        fallbackName: String,
        fallbackSize: Long
    ): Result<DownloadLink> {
        if (link.isBlank()) return Result.failure(IllegalStateException(noLinkText()))
        if (plugin == null) return Result.failure(IllegalStateException(noPluginText()))

        val query = LinkedHashMap<String, String>()
        query["action"] = "direct"
        query["url"] = link
        query["fid"] = fid
        if (pwd.isNotBlank()) query["pwd"] = pwd
        if (pdirFid.isNotBlank()) query["pdir"] = pdirFid

        val payload = call(plugin, query)
            ?: return Result.failure(IllegalStateException(noResponseText(plugin)))
        if (!payload.optBoolean("ok", false)) {
            return Result.failure(
                IllegalStateException(describe(plugin, payload, R.string.rs_download_link_failed))
            )
        }
        val url = payload.optString("url").trim()
        if (url.isEmpty()) {
            return Result.failure(
                IllegalStateException(describe(plugin, payload, R.string.rs_download_link_failed))
            )
        }
        // 插件返回的 headers 由插件自己决定（115 的 CDN Cookie、UC 的 Referer/Origin、夸克/迅雷的 UA 等）：
        // 宿主把它原样塞进 DownloadLink，下载与在线预览优先用它（见 ResolveViewModel.headersForLink），
        // 只有插件没给时才回退到按平台组装的 buildDownloadHeaders。notice 只是提示，不阻塞下载。
        return Result.success(
            DownloadLink(
                fid = fid,
                filename = payload.optString("filename").ifBlank { fallbackName },
                downloadUrl = url,
                size = payload.optLong("size", 0L).takeIf { it > 0L } ?: fallbackSize,
                headers = headersOf(payload)
            )
        )
    }

    /** 跑一次插件（WebView 必须在主线程创建，回调也在主线程回来，见 [PluginRuntime.run]） */
    private suspend fun call(plugin: PluginManifest, query: Map<String, String>): JSONObject? =
        withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine<JSONObject?> { cont ->
                PluginRuntime.run(
                    host = appContext,
                    plugin = plugin,
                    query = query,
                    timeoutSec = plugin.timeoutSec
                ) { payload ->
                    if (cont.isActive) cont.resume(payload)
                }
            }
        }

    private fun listQuery(link: String, pwd: String, pdir: String): Map<String, String> {
        val query = LinkedHashMap<String, String>()
        query["action"] = "list"
        query["url"] = link
        if (pwd.isNotBlank()) query["pwd"] = pwd
        if (pdir.isNotBlank()) query["pdir"] = pdir
        return query
    }

    /**
     * 插件 `direct` 返回的请求头（契约：`{ok, url, headers:{...}, filename?, size?, notice?}`）。
     *
     * 逐项跳过空值：空串的头对 CDN 校验没有意义，留着反而会盖掉 OkHttp 的默认头。
     * 整份为空（插件没给 / 给了空对象）时返回 null，调用方据此回退到宿主按平台组装的请求头。
     */
    private fun headersOf(payload: JSONObject): Map<String, String>? {
        val obj = payload.optJSONObject("headers") ?: return null
        val out = LinkedHashMap<String, String>()
        obj.keys().forEach { name ->
            val value = obj.optString(name)
            if (name.isNotBlank() && value.isNotBlank()) out[name] = value
        }
        return if (out.isEmpty()) null else out
    }

    /** 插件文件项 → [ShareFile]：fid/name/size/isDir 一一对应，其余字段插件不提供 */
    private fun convertFiles(payload: JSONObject, pdirFid: String): List<ShareFile> {
        val arr = payload.optJSONArray("files") ?: return emptyList()
        val out = ArrayList<ShareFile>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val fid = o.optString("fid")
            if (fid.isBlank()) continue
            out.add(
                ShareFile(
                    fid = fid,
                    fname = o.optString("name"),
                    fsize = o.optLong("size", 0L),
                    isdir = o.optBoolean("isDir", false),
                    // 插件不提供 fid token（它自己按 fid 现换）：留给转存流程的字段填空
                    pdirFid = pdirFid,
                    fidToken = ""
                )
            )
        }
        return out
    }

    /** 各平台根目录 fid 不统一（夸克/UC/123/115/139/迅雷是 "0"，百度/光鸭/蓝奏是空 / "/"） */
    private fun isRootDir(dirFid: String): Boolean {
        val t = dirFid.trim()
        return t.isEmpty() || t == "0" || t == "/"
    }

    private fun linkOf(session: ShareSession): String = session.stoken.ifBlank { lastLink }

    private fun pwdOf(session: ShareSession): String =
        if (session.shareId == cachedShareId) cachedPwd else ""

    // ---------------- 错误码 → 可读文案 ----------------

    /**
     * 插件错误码映射：`NEED_LOGIN` 与内置仓库同一口径（引导去登录该网盘），
     * `BAD_ARGS` 归到「链接认不出」，其余（`NOT_FOUND` / `BLOCKED` / `NO_LINK` / 未知码）
     * 用调用方给的通用文案 + 插件自己的说明。
     */
    private fun describe(plugin: PluginManifest, payload: JSONObject, fallbackRes: Int): String {
        val error = payload.optJSONObject("error")
        val code = error?.optString("code").orEmpty()
        val raw = error?.optString("message").orEmpty()
        val readable = AppStrings.get(fallbackRes)
            .ifBlank { AppStrings.get(R.string.rs_parse_failed) }
            .ifBlank { "插件「${plugin.name}」解析失败" }
        return when (code.uppercase(Locale.ROOT)) {
            "NEED_LOGIN", "NEED_HOST_FP" ->
                AppStrings.get(R.string.rs_login_first, plugin.name).ifBlank { readable }
            "BAD_ARGS" ->
                AppStrings.get(R.string.er_share_link_unrecognized).ifBlank { readable }
            // 宿主缺能力（新插件 + 老宿主）：让用户看到「去更新应用」，而不是一个裸错误码
            "E_UNSUPPORTED_HOST", "UNSUPPORTED_HOST" ->
                PluginHostContract.readableError("E_UNSUPPORTED_HOST")
                    ?: "该插件需要更新版本的应用"
            else -> if (raw.isBlank()) readable else "$readable：$raw"
        }
    }

    private fun noPluginText(): String =
        AppStrings.get(R.string.rs_parse_failed).ifBlank { "解析失败" } +
            "：没有能处理该链接的网盘插件"

    private fun noLinkText(): String =
        AppStrings.get(R.string.rs_resolve_first).ifBlank { "请先解析分享" }

    private fun noResponseText(plugin: PluginManifest): String =
        AppStrings.get(R.string.rs_parse_failed).ifBlank { "解析失败" } +
            "：插件「${plugin.name}」没有返回结果（可重试）"

    private companion object {
        const val TRANSFER_UNSUPPORTED = "该平台插件不支持转存到你自己的网盘（插件只提供直接下载，可在列表里直接点下载）"
    }
}
