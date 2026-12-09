package com.mustard.app.plugin

import android.content.Context
import org.json.JSONObject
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

    private val cache = LinkedHashMap<String, PluginManifest>()

    fun init(context: Context) {
        root = File(context.filesDir, "plugins").apply { mkdirs() }
        reload()
    }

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

        val target = File(base, manifest.id)
        val backup = File(base, manifest.id + ".bak")
        if (target.exists()) {
            backup.deleteRecursively()
            target.renameTo(backup)
        }
        require(staging.renameTo(target)) { "安装失败：无法写入插件目录" }
        backup.deleteRecursively()

        cache[manifest.id] = manifest
        manifest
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
        return File(base, id).deleteRecursively()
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
