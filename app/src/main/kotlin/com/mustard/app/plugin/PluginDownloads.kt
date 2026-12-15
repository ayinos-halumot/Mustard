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
 *
 * ★ 参数是**逐字对齐** [DownloadManager.enqueue] 的（不是猜的字段名）：
 *   `url` / `fileName` / `headers` / `size` / `platform` / `fallbackUrl` / `mergeAudioUrl` /
 *   `mergeAudioHeaders` / `motionUrl` / `audioOnly`。
 *   没有透传的两个：
 *   - `altSources: List<DownloadSource>`：宿主私有类型（多账号分片源），插件侧没有稳定的表达方式；
 *   - `onComplete: suspend () -> Unit`：跨 JS 桥没法把 Kotlin lambda 交进来，且它必须是最后一个参数。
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
     * 入队并立即开始下载。
     *
     * 老调用点（只传 url / filename / headers）行为不变：其余参数都有缺省值，
     * 与直接调 `enqueue` 时的缺省值一致（`size=-1` 表示需要探测、空串表示「没有」）。
     *
     * @param size              已知文件大小（字节）；-1 = 未知，让下载器自己探测
     * @param platform          平台标识（决定分片线程数）；插件桥未传或传空串时回落为当前插件 id
     * @param fallbackUrl       主 URL 不可达时的回退直连
     * @param mergeAudioUrl     需要合轨的音轨直链（B 站类 DASH 音视频分离）
     * @param mergeAudioHeaders 音轨请求头
     * @param motionUrl         动图（Live Photo）资源直链
     * @param audioOnly         只保留音轨（产物 .m4a，文件名需插件自己给对）
     * @throws IllegalStateException 宿主下载器还没登记
     */
    suspend fun enqueue(
        url: String,
        filename: String,
        headers: Map<String, String>,
        size: Long = -1L,
        mergeAudioUrl: String = "",
        mergeAudioHeaders: Map<String, String> = emptyMap(),
        audioOnly: Boolean = false,
        motionUrl: String = "",
        platform: String = "",
        fallbackUrl: String = ""
    ): Long {
        val m = manager ?: error("宿主下载器未就绪")
        return m.enqueue(
            url = url,
            fileName = filename,
            headers = headers,
            size = size,
            platform = platform,
            fallbackUrl = fallbackUrl,
            mergeAudioUrl = mergeAudioUrl,
            mergeAudioHeaders = mergeAudioHeaders,
            motionUrl = motionUrl,
            audioOnly = audioOnly
        )
    }
}
