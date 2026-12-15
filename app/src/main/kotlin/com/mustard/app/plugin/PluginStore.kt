package com.mustard.app.plugin

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

/**
 * 插件仓库（本地）：安装 / 卸载 / 列举 / 图标。
 *
 * 目录布局：`files/plugins/<id>/`，包内 `plugin.json`、`ui/`、`icon.png` 原样解开。
 * 安装时先解到临时目录校验清单，再原子替换，避免半装状态。
 */
object PluginStore {

    private const val MAX_FILE = 512 * 1024
    private const val MAX_TOTAL = 4 * 1024 * 1024
    private const val MAX_FILES = 40

    @Volatile
    private var root: File? = null

    /**
     * 应用上下文：只为**版本闸门**取宿主 versionName 用（[hostVersion]）。
     *
     * 之所以存在这里而不是给 `install()` 加 Context 参数：`install(bytes)` 的调用点有四处
     * （文件选择器 / 来源库 / assets 内置包 / 测试），改签名会全部牵连；而 versionName 是常量，
     * 进程内取一次就够。
     */
    @Volatile
    private var appContext: android.content.Context? = null

    private val cache = LinkedHashMap<String, PluginManifest>()

    fun init(context: Context) {
        appContext = context.applicationContext
        root = File(context.filesDir, "plugins").apply { mkdirs() }
        reload()
    }

    /** 宿主版本号（`versionName`）；[init] 之前调用返回空串（此时不做版本闸门，见 [install]） */
    fun hostVersion(): String =
        appContext?.let { PluginHostContract.appVersion(it) }.orEmpty()

    fun reload() {
        cache.clear()
        val dir = root ?: return
        dir.listFiles()?.forEach { d ->
            if (!d.isDirectory) return@forEach
            if (d.name.endsWith(".bak")) return@forEach
            val mf = File(d, "plugin.json")
            if (!mf.exists()) return@forEach
            runCatching { PluginManifest.parse(mf.readText()) }
                .onSuccess { cache[it.id] = it }
        }
    }

    fun all(): List<PluginManifest> = cache.values.sortedBy { it.name }

    fun get(id: String): PluginManifest? = cache[id]

    /** 图标文件：包内 icon.png（没有就返回 null，UI 用首字母色块兜底） */
    fun iconOf(id: String): File? {
        val m = cache[id] ?: return null
        val f = File(File(root, id), m.icon.ifBlank { "icon.png" })
        return if (f.exists() && f.length() > 0) f else null
    }

    /** 找到能处理该链接的插件：先精确匹配 media，再 drive */
    fun findFor(url: String): PluginManifest? =
        all().firstOrNull { it.type == PluginManifest.TYPE_MEDIA && it.matches(url) }
            ?: all().firstOrNull { it.type == PluginManifest.TYPE_DRIVE && it.matches(url) }

    fun install(bytes: ByteArray): Result<PluginManifest> = runCatching {
        val base = root ?: error("插件目录未初始化")
        val staging = File(base, ".staging").apply {
            deleteRecursively()
            mkdirs()
        }

        var fileCount = 0
        var total = 0L
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name
                require(!name.contains("..")) { "插件包含非法路径" }
                val out = File(staging, name)
                if (entry.isDirectory) {
                    out.mkdirs()
                    continue
                }
                fileCount++
                require(fileCount <= MAX_FILES) { "文件数超过上限 $MAX_FILES" }
                out.parentFile?.mkdirs()
                out.outputStream().use { os ->
                    val buf = ByteArray(8 * 1024)
                    var written = 0L
                    while (true) {
                        val n = zip.read(buf)
                        if (n <= 0) break
                        written += n
                        total += n
                        require(written <= MAX_FILE) { "单文件超过 512KB：$name" }
                        require(total <= MAX_TOTAL) { "插件包超过 4MB" }
                        os.write(buf, 0, n)
                    }
                }
                zip.closeEntry()
            }
        }

        val mf = File(staging, "plugin.json")
        require(mf.exists()) { "缺少 plugin.json" }
        val manifest = PluginManifest.parse(mf.readText())
        require(manifest.id.isNotBlank()) { "plugin.json 缺少 id" }

        // ★ 版本闸门：`plugin.json` 的 minApp 不满足就直接拒绝安装（`minApp` 不填 = 不限制）。
        //   装到一半再发现插件跑不起来，比装不上更难解释 —— 所以这一步在最前面（还没动旧目录）。
        //   [appContext] 为空（init 之前）时不做判定，避免把「拿不到版本号」误判成「版本太低」。
        val hostVer = hostVersion()
        if (hostVer.isNotBlank()) {
            require(PluginHostContract.satisfies(manifest.minApp, hostVer)) {
                PluginHostContract.installRefusal(manifest.minApp, hostVer, manifest.name)
            }
        }

        val target = File(base, manifest.id)
        val backup = File(base, manifest.id + ".bak")
        // ★ 升级安装要保住插件自己的 KV（`kv.json` 不在包里、由宿主维护）：
        //   直接把旧目录 rename 成 .bak 再删掉，会把用户设置/游标/登录辅助数据一起清空。
        val carriedKv = if (target.exists()) {
            File(target, PluginKv.FILE_NAME).takeIf { it.exists() }?.let { f ->
                runCatching { f.readBytes() }.getOrNull()
            }
        } else {
            null
        }
        val hadTarget = target.exists()
        if (hadTarget) {
            backup.deleteRecursively()
            target.renameTo(backup)
        }
        if (!staging.renameTo(target)) {
            // ★ 换目录失败必须把备份改名回来：否则旧版本停在 `<id>.bak`，而 reload() 跳过 .bak，
            //   插件在列表里直接「消失」（用户看到的是装更新把插件装没了）。
            // 只回滚本次真的备份过的那份，不碰历史遗留的 .bak。
            if (hadTarget && backup.exists()) backup.renameTo(target)
            error("安装失败：无法写入插件目录")
        }
        backup.deleteRecursively()
        if (carriedKv != null) {
            runCatching { File(target, PluginKv.FILE_NAME).writeBytes(carriedKv) }
        }

        cache[manifest.id] = manifest
        // 分享链接的系统直开开关按已安装插件生成：新装插件默认开，立刻把 manifest alias 打开。
        refreshLinkOpenComponents()
        manifest
    }

    /**
     * 只读取包内最终的 `plugin.json` 并解析清单，不落盘、不安装。
     *
     * 供「从文件安装」在真正写入前判断是否 `-devN`，以便测试版开关关闭时先弹确认框。
     * 与 [install] 一样按 zip 条目顺序取最后一个根目录 `plugin.json`，避免重复条目造成预览与安装不一致。
     * 读取失败直接返回失败，调用方据此停止安装（未知清单不放行）。
     */
    fun inspect(bytes: ByteArray): Result<PluginManifest> = runCatching {
        var text: String? = null
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory || entry.name != "plugin.json") continue
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val n = zip.read(buf)
                    if (n <= 0) break
                    total += n
                    require(total <= MAX_FILE) { "plugin.json 超过 512KB" }
                    out.write(buf, 0, n)
                }
                text = out.toByteArray().toString(Charsets.UTF_8)
            }
        }
        PluginManifest.parse(requireNotNull(text) { "缺少 plugin.json" })
    }

    /**
     * 安装 APK 内置的插件包（assets 目录 plugins 下的 .mustard 文件）。
     * 只在「同名插件尚未安装」时装，避免覆盖用户从来源库更新过的版本。
     * @return 本次新装的插件 id 列表
     */
    fun installBundled(context: android.content.Context): List<String> {
        val names = runCatching { context.assets.list("plugins")?.toList() }.getOrNull() ?: return emptyList()
        val installed = cache.keys.toMutableSet()
        val added = ArrayList<String>()
        names.filter { it.endsWith(".mustard") }.sorted().forEach { name ->
            val bytes = runCatching { context.assets.open("plugins/" + name).use { it.readBytes() } }.getOrNull()
                ?: return@forEach
            val mf = runCatching { install(bytes).getOrThrow() }.getOrNull() ?: return@forEach
            if (mf.id !in installed) added.add(mf.id)
        }
        return added
    }

    fun uninstall(id: String): Boolean {
        val base = root ?: return false
        cache.remove(id)
        // 来源记录跟着插件走：重装后来源重新判定，避免旧来源「继承」给新包
        appContext?.let { PluginOrigin.forget(it, id) }
        val removed = File(base, id).deleteRecursively()
        // 卸载后马上关掉该插件对应的 alias，否则清单项还停在上次启用状态。
        refreshLinkOpenComponents()
        return removed
    }

    /** 插件安装 / 卸载后立即对齐链接唤起组件；初始化之前静默跳过，绝不影响插件操作。 */
    private fun refreshLinkOpenComponents() {
        val ctx = appContext ?: return
        runCatching { com.mustard.app.util.LinkOpener.syncAll(ctx) }
    }

    /**
     * 记录「这个插件是从哪个 index.json 装来的」——自带登录页的来源白名单要用（见 [PluginOrigin]）。
     *
     * 安装入口有好几个（来源库 / 文件选择器 / assets 内置包），但只有来源库那条路知道 index.json 地址，
     * 所以由 [PluginRepo.install] 在安装成功后调进来；没有 context（尚未 [init]）时什么也不做。
     */
    internal fun recordOrigin(pluginId: String, sourceUrl: String) {
        val ctx = appContext ?: return
        PluginOrigin.record(ctx, pluginId, sourceUrl)
    }

    // ---------------- 已装插件的自定义顺序（拖拽排序） ----------------

    /**
     * 顺序单独存一个 SharedPreferences（`plugin_order`，键 `ids`，值是 JSON 数组字符串）。
     *
     * 之所以不按插件分散存：顺序是「列表」的属性，和单个插件的设置无关；
     * 放一处也便于一次性读全、一次写回。格式示例：`["qq","bilibili","quark"]`。
     */
    private fun orderPrefs(context: Context) =
        context.getSharedPreferences("plugin_order", Context.MODE_PRIVATE)

    /** 读出持久化的 id 顺序；没排过则返回空列表（此时按名称排） */
    fun order(context: Context): List<String> {
        val raw = orderPrefs(context).getString("ids", null) ?: return emptyList()
        val arr = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optString(i).takeIf { it.isNotBlank() }
        }
    }

    /** 保存 id 顺序；只留仍然装着（且不重复）的 id，卸载过的自动掉队 */
    fun saveOrder(context: Context, ids: List<String>) {
        val alive = ids.distinct().filter { cache.containsKey(it) }
        val arr = org.json.JSONArray()
        alive.forEach { arr.put(it) }
        orderPrefs(context).edit().putString("ids", arr.toString()).apply()
    }

    /**
     * 已装插件，按用户的拖拽顺序返回。
     *
     * 排序规则：先按保存的顺序放已存在的 id，剩下没被排过的（新装的）按名称追加到末尾。
     * 只给「已安装」列表用；[all] 仍按名称排，供 `findFor` 这类与顺序无关的地方使用。
     */
    fun allOrdered(context: Context): List<PluginManifest> {
        val saved = order(context)
        val out = ArrayList<PluginManifest>(cache.size)
        val taken = HashSet<String>(cache.size)
        saved.forEach { id ->
            val m = cache[id] ?: return@forEach
            if (taken.add(id)) out.add(m)
        }
        cache.values
            .filter { it.id !in taken }
            .sortedBy { it.name }
            .forEach { out.add(it) }
        return out
    }

    // ---------------- 插件设置（宿主代为存储） ----------------

    private fun prefs(context: Context, id: String) =
        context.getSharedPreferences("plugin_settings_$id", Context.MODE_PRIVATE)

    fun setting(context: Context, pluginId: String, key: String): String? =
        prefs(context, pluginId).getString(key, null)

    fun putSetting(context: Context, pluginId: String, key: String, value: String) {
        prefs(context, pluginId).edit().putString(key, value).apply()
    }

    // ---------------- 登录态（Cookie 会话，JSON 字符串） ----------------

    private fun sessionPrefs(context: Context) =
        context.getSharedPreferences("plugin_sessions", Context.MODE_PRIVATE)

    fun session(context: Context, pluginId: String): JSONObject {
        val raw = sessionPrefs(context).getString(pluginId, null) ?: return JSONObject()
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    fun putSession(context: Context, pluginId: String, obj: JSONObject) {
        sessionPrefs(context).edit().putString(pluginId, obj.toString()).apply()
    }

    fun clearSession(context: Context, pluginId: String) {
        sessionPrefs(context).edit().remove(pluginId).apply()
    }

    fun exportSessions(context: Context): Map<String, String> {
        val out = HashMap<String, String>()
        sessionPrefs(context).all.forEach { (k, v) -> if (v is String) out[k] = v }
        return out
    }

    fun importSessions(context: Context, sessions: Map<String, String>): Int {
        val e = sessionPrefs(context).edit()
        sessions.forEach { (k, v) -> e.putString(k, v) }
        e.apply()
        return sessions.size
    }
}
