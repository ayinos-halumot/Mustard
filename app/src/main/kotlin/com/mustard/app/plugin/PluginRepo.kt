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
 *   { "id": "quark", "name": "夸克网盘", "version": "1.3.0", "type": "drive",
 *     "minApp": "2.0.0", "sha256": "…", "url": "…/quark-v1.3.0.mustard",
 *     "icon": "…/quark.png" }
 * ]}
 * ```
 *
 * `plugins[].version` 是语义化版本字符串（`大.次.小` 或 `大.次.小-devN`）；旧的整数写法仍能读，
 * 会被归一成 `1.N.0`（见 [PluginVersion]），所以老索引 / 老 `plugin.json` 不需要同时发版。
 */
object PluginRepo {

    data class Entry(
        val id: String,
        val name: String,
        /** 语义化版本 `大.次.小` / `大.次.小-devN`（已归一，见 [PluginVersion]） */
        val version: String,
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

    /**
     * 拉取并解析来源库索引。[includeDev] 默认 false：未明确接受测试版时直接屏蔽 `-devN` 条目，
     * 这样任何调用方都不会误把测试版当成正式版候选。
     */
    fun fetchIndex(indexUrl: String, includeDev: Boolean = false): Result<List<Entry>> = runCatching {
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
                version = PluginVersion.fromJson(o),
                type = o.optString("type", PluginManifest.TYPE_MEDIA),
                minApp = o.optString("minApp", "").trim(),
                sha256 = o.optString("sha256"),
                url = o.optString("url"),
                desc = o.optString("desc"),
                icon = o.optString("icon")
            )
        }.filter {
            it.id.isNotBlank() && it.url.isNotBlank() &&
                (includeDev || !PluginVersion.isDev(it.version))
        }.distinctBy { it.id }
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
        val installedVersion: String,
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
        val includeDev = PluginDevSettings.isAcceptingDev(context)
        val urls = indexUrls(context)
        if (urls.isEmpty()) error("没有启用的来源库")

        var best: Entry? = null
        var bestFrom = ""
        var okCount = 0
        var lastError: Throwable? = null
        urls.forEach { url ->
            fetchIndex(url, includeDev = includeDev).onSuccess { list ->
                okCount++
                val hit = list.firstOrNull { it.id == pluginId } ?: return@onSuccess
                if (best == null || PluginVersion.isNewer(hit.version, best!!.version)) {
                    best = hit
                    bestFrom = url
                }
            }.onFailure { lastError = it }
        }
        // 一个都拉不到才算失败：来源挂了 vs 确实没有新版，用户看到的提示完全不同
        if (okCount == 0) error("来源库不可用（${lastError?.message ?: "网络错误"}）")

        val hit = best
        if (hit == null || PluginVersion.compare(hit.version, installed.version) <= 0) {
            UpdateCheck(entry = null, installedVersion = installed.version)
        } else {
            UpdateCheck(entry = hit, installedVersion = installed.version, sourceUrl = bestFrom)
        }
    }

    // ---------------- 批量检查更新（进入插件页时用） ----------------

    /**
     * 批量检查的结果。
     *
     * - [updates]：有新版的那几个（pluginId → 检查结果，`entry` 不为 null）
     * - [compared]：索引里**确实存在**的已装插件数（有新版 + 已是最新；用来算「已是最新 N 个」）
     * - [okSources]：成功拉到的来源数（0 = 全挂了，调用方按「检查失败」处理）
     */
    data class BulkCheck(
        val updates: Map<String, UpdateCheck>,
        val compared: Int,
        val okSources: Int
    )

    /**
     * **每个来源只拉一次 index.json**，再拿它和本机已装插件逐个比对。
     *
     * ★ 为什么不复用 [checkUpdate]：那个是「一个插件查一遍所有来源」，列表里 20 个插件就是
     *   20 × N 次请求；进页面自动检查必须反过来 —— 先按来源把索引拉全（N 次请求），
     *   之后全是本地 Map 比对，与插件数量无关。
     *
     * @param onlyIds 只看这些插件（不传 = 全部已装插件）
     * @param onlySource 只查这一个来源（来源库卡片「检查并更新」用）
     */
    fun checkUpdatesBulk(
        context: Context,
        onlyIds: Set<String>? = null,
        onlySource: String? = null
    ): Result<BulkCheck> = runCatching {
        val installed = PluginStore.all().filter { onlyIds == null || it.id in onlyIds }
        if (installed.isEmpty()) return@runCatching BulkCheck(emptyMap(), 0, 0)

        val includeDev = PluginDevSettings.isAcceptingDev(context)
        val urls = if (onlySource.isNullOrBlank()) indexUrls(context) else listOf(onlySource)
        if (urls.isEmpty()) error("没有启用的来源库")

        // ↓ 这段循环体是唯一的网络访问：每个 url 只 fetchIndex 一次，结果并进本地索引
        val index = HashMap<String, Entry>()
        val from = HashMap<String, String>()
        var okCount = 0
        var lastError: Throwable? = null
        urls.distinct().forEach { url ->
            fetchIndex(url, includeDev = includeDev).onSuccess { list ->
                okCount++
                list.forEach { e ->
                    val cur = index[e.id]
                    if (cur == null || PluginVersion.isNewer(e.version, cur.version)) {
                        index[e.id] = e
                        from[e.id] = url
                    }
                }
            }.onFailure { lastError = it }
        }
        if (okCount == 0) error("来源库不可用（${lastError?.message ?: "网络错误"}）")

        val updates = LinkedHashMap<String, UpdateCheck>()
        var compared = 0
        installed.forEach { p ->
            val hit = index[p.id] ?: return@forEach
            compared++
            if (PluginVersion.isNewer(hit.version, p.version)) {
                updates[p.id] = UpdateCheck(entry = hit, installedVersion = p.version, sourceUrl = from[hit.id].orEmpty())
            }
        }
        BulkCheck(updates = updates, compared = compared, okSources = okCount)
    }

    /** 要查哪些 index.json：新老两套来源记录取并集（新的只算启用中的），去重 */
    private fun indexUrls(context: Context): List<String> = buildList {
        PluginSources.all(context).forEach { if (it.enabled && it.url.isNotBlank()) add(it.url) }
        sources(context).forEach { if (it.isNotBlank()) add(it) }
    }.distinct()

    // ---------------- 自动检查的节流（6 小时） ----------------

    /** 自动检查更新的时间戳存在这里（键 [KEY_LAST_AT]） */
    private const val UPDATE_PREFS = "plugin_update_check"
    private const val KEY_LAST_AT = "lastAt"

    /** 自动检查的最小间隔：6 小时（进插件页不为看列表而反复打来源库） */
    const val UPDATE_INTERVAL_MS: Long = 6L * 60 * 60 * 1000

    private fun updatePrefs(context: Context) =
        context.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE)

    /** 上次自动检查的时间戳；0 = 从没查过 */
    fun lastUpdateCheckAt(context: Context): Long = updatePrefs(context).getLong(KEY_LAST_AT, 0L)

    fun markUpdateChecked(context: Context, at: Long = System.currentTimeMillis()) {
        updatePrefs(context).edit().putLong(KEY_LAST_AT, at).apply()
    }

    /** 距上次自动检查是否已满 [UPDATE_INTERVAL_MS]（失败也计时，避免网络不好时每进一次页面都重试） */
    fun updateCheckDue(context: Context, now: Long = System.currentTimeMillis()): Boolean =
        now - lastUpdateCheckAt(context) >= UPDATE_INTERVAL_MS

    private fun sha256(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun httpBytes(url: String): ByteArray {
        // 索引/包都走这里：raw.githubusercontent 会给 index.json 发 cache-control: max-age=300，
        // 客户端（或中间层）拿到的是 5 分钟内的旧索引 —— 表现为刚发新版，应用里「检查更新」还报已是最新。
        // 处理：禁缓存 + no-cache 头 + 用时间戳做 cache-buster。
        val busted = if (url.contains("raw.githubusercontent.com") || url.contains("githubusercontent.com")) {
            val sep = if (url.contains("?")) "&" else "?"
            url + sep + "_t=" + System.currentTimeMillis()
        } else url
        val conn = URL(busted).openConnection() as HttpURLConnection
        conn.useCaches = false
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "Mustard/2.1")
        conn.setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0")
        conn.setRequestProperty("Pragma", "no-cache")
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
