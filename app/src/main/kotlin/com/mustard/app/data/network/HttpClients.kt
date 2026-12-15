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

package com.mustard.app.data.network

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * 全局 HTTP 客户端管理：
 * - [apiClient]：平台 API（登录/解析/直链）、HLS 下载、更新检查共用，超时宽松；
 * - [downloadClient]：分片下载专用，大 Dispatcher 保障分片并发（默认实例 maxRequestsPerHost=5 会锁死并发）。
 * - [pluginClient]：插件桥（`window.mustard.request` / `batch`）专用，连接池与上面两个分开，
 *   超时由调用方按每次请求克隆覆盖（见 buildPlugin 注释）。
 * 所有构建都使用系统证书链和 OkHttp 主机名校验，不提供进程内绕过开关。
 */
object HttpClients {

    /** 下载客户端排队 Call 上限：真实并发受 DownloadManager 的在飞上限约束，见 buildDownload 注释 */
    private const val MAX_QUEUED_CALLS = 64

    /** 插件桥客户端的排队 Call 上限（插件请求都是同步 call，不进队列；这里只为不踩默认的 5 条/主机） */
    private const val PLUGIN_MAX_QUEUED_CALLS = 16

    private val lock = Any()

    @Volatile
    private var apiCache: OkHttpClient? = null

    @Volatile
    private var downloadCache: OkHttpClient? = null

    @Volatile
    private var pluginCache: OkHttpClient? = null

    /** 当前生效的 HTTP 代理主机；null 表示直连 */
    @Volatile
    private var proxyHost: String? = null

    /** 当前生效的 HTTP 代理端口；0 表示直连 */
    @Volatile
    private var proxyPort: Int = 0

    /**
     * 配置全局 HTTP 代理。host 为 null 或 port 不在 1-65535 时视为不使用代理（直连）。
     * 调用后清空已构建的客户端缓存，使下次获取时按新代理重建，立即生效。
     * 本对象不持有 Context，仅依赖 java.net 标准库与 OkHttp 内置代理支持。
     */
    fun setProxy(host: String?, port: Int) {
        synchronized(lock) {
            proxyHost = host
            proxyPort = port
            // 使既有客户端失效：下次 apiClient()/downloadClient()/pluginClient() 时重建，代理立即生效
            apiCache = null
            downloadCache = null
            pluginCache = null
        }
    }

    /** 构建代理实例；仅在代理主机与端口均有效时返回非 null，否则返回 null（直连） */
    private fun currentProxy(): Proxy? {
        val host = proxyHost ?: return null
        if (proxyPort !in 1..65535) return null
        return Proxy(Proxy.Type.HTTP, InetSocketAddress(host, proxyPort))
    }

    /** 普通 API 客户端（各平台 API、HLS、更新检查） */
    fun apiClient(): OkHttpClient {
        apiCache?.let { return it }
        synchronized(lock) {
            apiCache?.let { return it }
            return buildApi().also { apiCache = it }
        }
    }

    /** 下载专用客户端：大 Dispatcher + 长超时，不锁死分片并发 */
    fun downloadClient(): OkHttpClient {
        downloadCache?.let { return it }
        synchronized(lock) {
            downloadCache?.let { return it }
            return buildDownload().also { downloadCache = it }
        }
    }

    /**
     * 插件桥专用客户端（`window.mustard.request` / `batch`）。
     *
     * 独立连接池 + 独立 Dispatcher，不与 [apiClient]（平台 API/解析）和 [downloadClient]（分片下载）
     * 抢连接与队列：插件是第三方代码，跑飞了不该拖慢首页解析和下载。
     *
     * ★ 超时口径：这里只定死 `connectTimeout`（15s）；读/写/整次调用的上限由 PluginRuntime 按插件
     *   传的 `timeoutSec` **每次请求**用 `pluginClient().newBuilder()` 覆盖，不在这个共享实例上定。
     */
    fun pluginClient(): OkHttpClient {
        pluginCache?.let { return it }
        synchronized(lock) {
            pluginCache?.let { return it }
            return buildPlugin().also { pluginCache = it }
        }
    }

    /**
     * 释放三个客户端的空闲连接（socket + Conscrypt/HTTP2 缓冲），由 Application.onTrimMemory
     * 在系统内存压力下调用。只影响空闲连接，进行中的请求不受影响；任何异常都不得抛给调用方。
     */
    fun evictIdleConnections() {
        runCatching { apiCache?.connectionPool?.evictAll() }
        runCatching { downloadCache?.connectionPool?.evictAll() }
        runCatching { pluginCache?.connectionPool?.evictAll() }
    }

    private fun buildApi(): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            // 诊断模式：记方法/脱敏 URL/状态码/耗时，非 200/206 才带 body 摘要（关着时首行短路，零开销）
            .addInterceptor(DiagnosticNetworkInterceptor())
            .apply {
                // 配置了有效代理时注入；否则保持默认直连，行为与改动前完全一致
                currentProxy()?.let { proxy -> proxy(proxy) }
            }
            .build()
    }

    private fun buildDownload(): OkHttpClient {
        val dispatcher = Dispatcher().apply {
            // 排队 Call 上限：下载分片走同步 call.execute()，根本不经过这个队列 —— 真实并发由
            // DownloadManager 的 inflightLimiter 与 chunkIoDispatcher 决定（见 Agent.md §5.1.1）
            maxRequests = MAX_QUEUED_CALLS
            maxRequestsPerHost = MAX_QUEUED_CALLS
        }
        return OkHttpClient.Builder()
            .dispatcher(dispatcher)
            // 空闲连接池收紧：默认 64 条 × 5 分钟会常驻 socket + Conscrypt 缓冲，
            // 下载是突发式，1 分钟足够复用
            .connectionPool(
                ConnectionPool(
                    maxIdleConnections = 8,
                    keepAliveDuration = 1,
                    timeUnit = TimeUnit.MINUTES
                )
            )
            // ★ 下载客户端固定只用 HTTP/1.1（2026-10-01）：
            //   OkHttp 的 HTTP/2 客户端对外声明「每流 16MB 接收窗口」（OKHTTP_CLIENT_WINDOW_SIZE，见 Agent.md §5.1.1），
            //   消费端一慢（写盘慢/限速挂起），读线程仍会把数据堆进该流的 readBuffer，几十路叠加即撑满 256MB 堆
            //   —— log/oom 两份崩溃的栈（Http2Stream$FramingSource.receive → SegmentPool.take）正在这里。
            //   HTTP/1.1 没有应用层流窗口，读多少由 TCP 背压决定，堆占用只剩每路 64KB 读缓冲。
            //   代价：分片不再多路复用，每路各占一条连接。若实测总速明显变差，把下面一行改回
            //   listOf(Protocol.HTTP_2, Protocol.HTTP_1_1) 即可；要确认协议是否生效，可在 ChunkDownloader 里临时打印 response.protocol。
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            // 诊断模式：分片请求也记一行（高频，靠 DiagnosticLog 的每秒行数闸门限流）
            .addInterceptor(DiagnosticNetworkInterceptor())
            .apply {
                // 配置了有效代理时注入；否则保持默认直连，行为与改动前完全一致
                currentProxy()?.let { proxy -> proxy(proxy) }
            }
            .build()
    }

    /**
     * 插件桥客户端。
     *
     * ★ 独立连接池 + 独立 Dispatcher：见 [pluginClient] 的注释。空闲连接收紧到 8 条 / 1 分钟
     *   ——插件请求是「一小串、低频、目标域名杂」的形态，跟下载一样是突发式，1 分钟足够复用。
     * ★ 协议先只开 HTTP/1.1，理由与 [buildDownload] 完全相同（OkHttp 的 HTTP/2 客户端对外声明
     *   「每流 16MB 接收窗口」，消费端一慢就把数据堆进该流的 readBuffer）。插件桥一次最多 batch 20 条、
     *   并发 4，响应体通常是小 JSON，但 `as:'base64'` 也能拉验证码图/二进制 blob，统一走 HTTP/1.1，
     *   用 TCP 背压代替应用层流窗口，堆占用只剩每路 64KB 读缓冲。
     *   要放开多路复用就把 protocols 改回 listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)。
     * ★ 超时：只定 connectTimeout，其余由调用方每次请求覆盖（见 [pluginClient] 注释）。
     */
    private fun buildPlugin(): OkHttpClient {
        val dispatcher = Dispatcher().apply {
            // 插件桥的 call 全是同步 execute()，本来就不进这个队列；抬开上限只是别让默认的
            // maxRequestsPerHost=5 在「以后改成 enqueue()」时卡住 batch（并发 4）+ 多插件并存
            maxRequests = PLUGIN_MAX_QUEUED_CALLS
            maxRequestsPerHost = PLUGIN_MAX_QUEUED_CALLS
        }
        return OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(
                ConnectionPool(
                    maxIdleConnections = 8,
                    keepAliveDuration = 1,
                    timeUnit = TimeUnit.MINUTES
                )
            )
            // ★ 只开 HTTP/1.1，理由同 buildDownload 的注释（HTTP/2 每流 16MB 接收窗口的堆风险）
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(15, TimeUnit.SECONDS)
            // 连接层失败自动重试（与 apiClient/downloadClient 同口径）；业务级重试在 PluginRuntime
            .retryOnConnectionFailure(true)
            // 诊断模式：插件请求也记一行（插件排障基本靠它，见 DiagnosticNetworkInterceptor 的收窄条件）
            .addInterceptor(DiagnosticNetworkInterceptor())
            .apply {
                // 配置了有效代理时注入；否则保持默认直连，行为与改动前完全一致
                currentProxy()?.let { proxy -> proxy(proxy) }
            }
            .build()
    }
}
