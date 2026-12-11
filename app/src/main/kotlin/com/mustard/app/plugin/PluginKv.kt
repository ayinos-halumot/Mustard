package com.mustard.app.plugin

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 插件 KV 存储：每个插件一份 `files/plugins/<id>/kv.json`。
 *
 * ★ 为什么放在插件目录里：卸载插件时目录整体删掉，KV 自然跟着清；
 *   `PluginStore.install()` 升级安装时会**把 kv.json 搬过去**（见那边的注释），
 *   否则每次更新插件就把用户设置/游标清零了。
 *
 * ★ 约束：
 * - 值必须是可 JSON 序列化的（插件侧由 FACADE 的 `JSON.stringify` 保证；序列化不出来的值
 *   会在桥那层就丢掉，宿主这边再兜一层 `JSONObject.NULL`）；
 * - 单插件上限 [MAX_BYTES]（256KB，按序列化后的 UTF-8 字节算）。**超了就写不进去并报 E_QUOTA，
 *   绝不裁剪已有数据** —— 宁可插件拿到明确错误，也不要它以为自己写成功了；
 * - 写盘用「临时文件 + rename」，进程被杀不会留下半个 JSON；
 * - 同一插件的读写走同一把锁（多账号/多 WebView 并发调用时不互相踩）。
 */
object PluginKv {

    /** 单插件 KV 上限（序列化后的 UTF-8 字节数） */
    const val MAX_BYTES = 256 * 1024

    /** 单个 key 的最大长度 */
    const val MAX_KEY = 256

    /** 存储文件名（在 `files/plugins/<id>/` 下） */
    const val FILE_NAME = "kv.json"

    private const val TMP_NAME = "kv.json.tmp"

    /** 按插件分锁：跨插件的读写互不等待 */
    private val locks = ConcurrentHashMap<String, Any>()

    private fun lockOf(pluginId: String): Any = locks.getOrPut(pluginId) { Any() }

    private fun fileOf(context: Context, pluginId: String) =
        File(File(File(context.filesDir, "plugins"), pluginId), FILE_NAME)

    /**
     * 插件 id 会拼进文件路径：只认字母数字与 `._-`，并显式挡掉 `..`。
     * （插件 id 由清单给出，宿主不假设它一定干净。）
     */
    fun idOk(pluginId: String): Boolean =
        pluginId.isNotEmpty() && pluginId.length <= 64 && !pluginId.contains("..") &&
            pluginId.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }

    // ---------------- 对插件暴露的四个操作 ----------------

    /** 读：`{ok:true, value:<JSON 值>}`；没有这个 key 时 `value` 为 null */
    fun get(context: Context, pluginId: String, key: String): JSONObject =
        locked(context, pluginId) {
            if (key.length > MAX_KEY) return@locked fail("E_ARGS", "key 超过 $MAX_KEY 字符")
            val store = read(context, pluginId)
            if (!store.has(key)) ok().put("value", JSONObject.NULL)
            else ok().put("value", store.opt(key))
        }

    /** 写：`{ok:true, bytes:n}`；超过配额返回 `E_QUOTA`，磁盘写不动返回 `E_IO` */
    fun set(context: Context, pluginId: String, key: String, value: Any?): JSONObject =
        locked(context, pluginId) {
            if (key.isBlank()) return@locked fail("E_ARGS", "缺少 key")
            if (key.length > MAX_KEY) return@locked fail("E_ARGS", "key 超过 $MAX_KEY 字符")
            val store = read(context, pluginId)
            store.put(key, value ?: JSONObject.NULL)
            val text = store.toString()
            val bytes = text.toByteArray(Charsets.UTF_8).size
            if (bytes > MAX_BYTES) {
                return@locked fail(
                    "E_QUOTA",
                    "单插件 KV 上限 ${MAX_BYTES / 1024}KB，本次写入后会到 ${bytes}B（已回滚，旧数据未动）"
                )
            }
            if (!write(context, pluginId, text)) return@locked fail("E_IO", "KV 写入失败（磁盘不可写）")
            ok().put("bytes", bytes)
        }

    /** 删：`{ok:true, removed:true|false}`（本来就没有这个 key 时 removed=false） */
    fun remove(context: Context, pluginId: String, key: String): JSONObject =
        locked(context, pluginId) {
            if (key.isBlank()) return@locked fail("E_ARGS", "缺少 key")
            val store = read(context, pluginId)
            if (!store.has(key)) return@locked ok().put("removed", false)
            store.remove(key)
            if (!write(context, pluginId, store.toString())) return@locked fail("E_IO", "KV 写入失败（磁盘不可写）")
            ok().put("removed", true)
        }

    /** 列 key：`{ok:true, keys:[...]}`（顺序不保证） */
    fun keys(context: Context, pluginId: String): JSONObject =
        locked(context, pluginId) {
            val store = read(context, pluginId)
            val arr = JSONArray()
            store.keys().forEach { k -> arr.put(k) }
            ok().put("keys", arr)
        }

    // ---------------- 内部实现 ----------------

    private fun locked(context: Context, pluginId: String, block: () -> JSONObject): JSONObject {
        if (!idOk(pluginId)) return fail("E_ARGS", "插件 id 不合法：$pluginId")
        return try {
            synchronized(lockOf(pluginId)) { block() }
        } catch (t: Throwable) {
            fail("E_FAIL", t.message ?: "KV 操作失败")
        }
    }

    private fun read(context: Context, pluginId: String): JSONObject {
        val f = fileOf(context, pluginId)
        if (!f.exists() || f.length() == 0L) return recover(context, pluginId) ?: JSONObject()
        val text = runCatching { f.readText() }.getOrNull() ?: return JSONObject()
        return runCatching { JSONObject(text) }.getOrDefault(JSONObject())
    }

    /**
     * 主文件缺失时的自救：`write` 是「先写 .tmp，再 rename 到主文件」，进程恰好在两步之间被杀
     * 会只剩 `.tmp`。这时用它的内容顶上，并顺手 rename 回主文件 —— 不能把用户数据当成「空的」
     * 读出来再整体覆盖回去（那就是静默清空）。
     */
    private fun recover(context: Context, pluginId: String): JSONObject? {
        val f = fileOf(context, pluginId)
        val tmp = File(f.parentFile, TMP_NAME)
        if (!tmp.isFile || tmp.length() == 0L) return null
        val text = runCatching { tmp.readText() }.getOrNull() ?: return null
        val store = runCatching { JSONObject(text) }.getOrNull() ?: return null
        runCatching { tmp.renameTo(f) }
        return store
    }

    private fun write(context: Context, pluginId: String, text: String): Boolean {
        val f = fileOf(context, pluginId)
        return runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, TMP_NAME)
            tmp.writeText(text)
            // ★ 同一分区上 rename(2) 本身就是原子覆盖，直接换上去。
            //   不能「先 delete 再 rename」：两步之间被杀会旧文件已删、新文件还没到位，kv.json 整个消失。
            tmp.renameTo(f)
        }.getOrDefault(false)
    }

    private fun ok(): JSONObject = JSONObject().put("ok", true)

    private fun fail(code: String, message: String): JSONObject =
        JSONObject().put("ok", false)
            .put("error", JSONObject().put("code", code).put("message", message))
}
