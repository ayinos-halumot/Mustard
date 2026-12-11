package com.mustard.app.plugin

import com.mustard.app.data.download.DownloadManager

/**
 * 插件下载通道（`mustard.download`）到宿主下载器的登记处。
 *
 * ★ 为什么需要这一层：[DownloadManager] 是在界面里 `remember { DownloadManager(...) }` 组出来的
 *   （要 Room DAO、设置项、HttpClients…），没有全局单例。插件桥跑在 WebView 的线程里，自己 new
 *   一个下载器会变成「两个下载器抢同一批任务」。所以由主界面组装完之后 [attach] 一次，桥只管取用。
 *
 * ★ 没登记（比如应用还没进主界面）时 [isReady] 为 false，桥会回明确的 `E_NO_HOST` 错误，
 *   不会静默丢掉下载请求。
 */
object PluginDownloads {

    @Volatile
    private var manager: DownloadManager? = null

    val isReady: Boolean get() = manager != null

    /** 主界面组装完下载器后调一次（见 `MainScreen`） */
    fun attach(downloadManager: DownloadManager) {
        manager = downloadManager
    }

    /**
     * 入队并立即开始下载（透传 URL / 文件名 / 请求头），返回宿主任务 id。
     *
     * @throws IllegalStateException 宿主下载器还没登记
     */
    suspend fun enqueue(url: String, filename: String, headers: Map<String, String>): Long {
        val m = manager ?: error("宿主下载器未就绪")
        return m.enqueue(url = url, fileName = filename, headers = headers)
    }
}
