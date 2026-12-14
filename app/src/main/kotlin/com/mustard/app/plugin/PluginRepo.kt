package com.mustard.app.plugin

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 插件来源库（远程 index.json）+ 安装。
 *
 * index.json 结构：
 * ```json
 * { "version": 1, "plugins": [
 *   { "id": "quark", "name": "夸克网盘", "version": 1, "type": "drive",
 *     "minApp": "2.0.0", "sha256": "…", "url": "…/quark-v1.mustard",
 *     "icon": "…/quark.png" }
 * ]}
 * ```
 */
object PluginRepo {

    data class Entry(
        val id: String,
        val name: String,
        val version: Int,
        val type: String,
        /** 索引里声明的最低宿主版本；**不填 = 不限制**（`>=` 判定见 [PluginHostContract.satisfies]） */
        val minApp: String = "",
        val sha256: String,
        val url: String,
        val desc: String = "",
        val icon: String = ""
    )

    /**
     * 默认来源：**优先 raw.githubusercontent**（无 CDN 缓存，插件发版立即生效），
     * jsDelivr 作为镜像回退（国内可达但缓存最长 12 小时，会出现「库里已是 v4、客户端仍看到 v1」）。
     * 镜像映射见 [mirrorOf]：两边互为备用。
     */
    const val DEFAULT_INDEX =
        "https://raw.githubusercontent.com/ayinos-halumot/Mustard-Plugins/main/dist/index.json"

    @Volatile
    var lastWarning: String = ""
        private set

    // ---------------- 来源管理 ----------------

    private fun prefs(context: Context) =
        context.getSharedPreferences("plugin_sources", Context.MODE_PRIVATE)

    fun sources(context: Context): List<String> {
        val raw = prefs(context).getString("list", null)
        if (raw.isNullOrBlank()) {
            prefs(context).edit().putString("list", JSONArray().put(DEFAULT_INDEX).toString()).apply()
            return listOf(DEFAULT_INDEX)
        }
        val list = runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
        }.getOrDefault(emptyList())
        // 迁移：老版本默认写入的是 jsDelivr（有 12h 缓存，会出现「库已发新版、客户端仍是旧版」）。
        // 这里把它换成无缓存的 raw 地址，用户不用手动改来源。
        val legacy = "https://cdn.jsdelivr.net/gh/ayinos-halumot/Mustard-Plugins@main/dist/index.json"
        if (list.any { it == legacy } && list.none { it == DEFAULT_INDEX }) {
            val migrated = list.map { if (it == legacy) DEFAULT_INDEX else it }
            prefs(context).edit().putString("list", JSONArray(migrated).toString()).apply()
            return migrated
        }
        return list
    }

    fun addSource(context: Context, url: String) {
        val list = sources(context).toMutableList()
        if (list.none { it == url }) list.add(url)
        prefs(context).edit().putString("list", JSONArray(list).toString()).apply()
    }

    fun removeSource(context: Context, url: String) {
        val list = sources(context).filterNot { it == url }
        prefs(context).edit().putString("list", JSONArray(list).toString()).apply()
    }

    // ---------------- 拉取与安装 ----------------

    fun fetchIndex(indexUrl: String): Result<List<Entry>> = runCatching {
        val text = try {
            httpText(indexUrl)
        } catch (e: Exception) {
            val alt = mirrorOf(indexUrl) ?: throw e
            httpText(alt)
        }
        val arr = JSONObject(text).optJSONArray("plugins") ?: JSONArray()
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            Entry(
                id = o.optString("id"),
                name = o.optString("name", o.optString("id")),
                version = o.optInt("version", 1),
                type = o.optString("type", PluginManifest.TYPE_MEDIA),
                minApp = o.optString("minApp", "").trim(),
                sha256 = o.optString("sha256"),
                url = o.optString("url"),
                desc = o.optString("desc"),
                icon = o.optString("icon")
            )
        }.filter { it.id.isNotBlank() && it.url.isNotBlank() }.distinctBy { it.id }
    }

    /**
     * 安装：先按索引地址下载并校验 sha256；不符就换镜像重下；
     * 两个地址都对不上（多为 CDN 缓存了旧 index）时**仍然安装**，只给提示。
     *
     * @param indexUrl 这个条目来自哪个 index.json（默认官方库）。安装成功后会记进 [PluginOrigin]，
     *   供「插件自带登录页」判定来源 —— 来源库列表里的每个地址都会传自己的 URL。
     */
    fun install(entry: Entry, indexUrl: String = DEFAULT_INDEX): Result<PluginManifest> = runCatching {
        lastWarning = ""
        // 版本闸门（索引侧）：index.json 里声明的 minApp 先挡一道，别白下载一个装不上的包。
        //   包里 plugin.json 的 minApp 由 PluginStore.install 再挡一次（两处都要，索引可能过期）。
        val hostVer = PluginStore.hostVersion()
        if (hostVer.isNotBlank()) {
            require(PluginHostContract.satisfies(entry.minApp, hostVer)) {
                PluginHostContract.installRefusal(entry.minApp, hostVer, entry.name)
            }
        }
        val candidates = listOfNotNull(entry.url, mirrorOf(entry.url)).distinct()
        require(candidates.isNotEmpty()) { "没有可用的下载地址" }

        /** 装完顺手记来源：来源库地址是「自带登录页」白名单的唯一依据 */
        fun installed(manifest: PluginManifest): PluginManifest {
            PluginStore.recordOrigin(manifest.id, indexUrl)
            return manifest
        }

        var mismatch = false
        var first: ByteArray? = null
        for (u in candidates) {
            val bytes = httpBytes(u)
            if (first == null) first = bytes
            if (entry.sha256.isBlank()) return@runCatching installed(PluginStore.install(bytes).getOrThrow())
            if (sha256(bytes).equals(entry.sha256, true)) {
                return@runCatching installed(PluginStore.install(bytes).getOrThrow())
            }
            mismatch = true
        }
        val cached = first ?: error("没有拿到安装包")
        val manifest = installed(PluginStore.install(cached).getOrThrow())
        if (mismatch) lastWarning = "索引缓存与安装包不一致（已按安装包装好，建议稍后刷新来源）"
        manifest
    }

    fun mirrorOf(url: String): String? = when {
        url.contains("cdn.jsdelivr.net/gh/") -> url.replace(
            "https://cdn.jsdelivr.net/gh/", "https://raw.githubusercontent.com/"
        ).replace("@main/", "/main/")
        url.contains("raw.githubusercontent.com/") ->
            url.replace("https://raw.githubusercontent.com/", "https://cdn.jsdelivr.net/gh/")
                .replace("/main/", "@main/")
        else -> null
    }

    // ---------------- 检查更新 ----------------

    /**
     * 「检查更新」的结果，三态靠 `entry` 是不是 null 区分：
     * - `entry != null` → 有新版（[sourceUrl] 是它来自哪个 index.json，安装时要传给 [install] 记来源）
     * - `entry == null` → 已是最新
     * - 外层 [Result] 失败 → 一个来源都没拉到 / 插件没装；`message` 直接给用户看
     */
    data class UpdateCheck(
        val entry: Entry?,
        val installedVersion: Int,
        val sourceUrl: String = ""
    )

    /**
     * 去来源库查某个已装插件有没有新版本。
     *
     * 来源取两处并集：新的 [PluginSources]（卡片里能开关、能命名的那些，只算启用中的）和旧的
     * [PluginRepo.sources] 字符串列表 —— 两套记录历史上并存，任一处有就能查到。
     * 同一个 id 出现在多个库里时取版本号最大的那条。
     */
    fun checkUpdate(context: Context, pluginId: String): Result<UpdateCheck> = runCatching {
        val installed = PluginStore.get(pluginId) ?: error("插件未安装")
        val urls = buildList {
            PluginSources.all(context).forEach { if (it.enabled && it.url.isNotBlank()) add(it.url) }
            sources(context).forEach { if (it.isNotBlank()) add(it) }
        }.distinct()
        if (urls.isEmpty()) error("没有启用的来源库")

        var best: Entry? = null
        var bestFrom = ""
        var okCount = 0
        var lastError: Throwable? = null
        urls.forEach { url ->
            fetchIndex(url).onSuccess { list ->
                okCount++
                val hit = list.firstOrNull { it.id == pluginId } ?: return@onSuccess
                if (best == null || hit.version > best!!.version) {
                    best = hit
                    bestFrom = url
                }
            }.onFailure { lastError = it }
        }
        // 一个都拉不到才算失败：来源挂了 vs 确实没有新版，用户看到的提示完全不同
        if (okCount == 0) error("来源库不可用（${lastError?.message ?: "网络错误"}）")

        val hit = best
        if (hit == null || hit.version <= installed.version) {
            UpdateCheck(entry = null, installedVersion = installed.version)
        } else {
            UpdateCheck(entry = hit, installedVersion = installed.version, sourceUrl = bestFrom)
        }
    }

    private fun sha256(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun httpBytes(url: String): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "Mustard/2.0")
        return try {
            require(conn.responseCode in 200..299) { "HTTP ${conn.responseCode}" }
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun httpText(url: String): String = httpBytes(url).toString(Charsets.UTF_8)
}
