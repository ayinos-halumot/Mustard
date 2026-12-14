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

package com.mustard.app.data.download

import com.mustard.app.data.db.DownloadTaskDao

/**
 * 一次「重复文件」命中的结果（单文件下载前的确认框用它填内容）。
 *
 * @param count 库里同一判据的任务条数（= 这个文件已下载过几次）
 * @param lastCreateTime 最近一次记录的时间（毫秒）；取不到为 0
 * @param fileName 现在要下的这一份文件名（不是库里的旧名字）
 * @param totalSize 现在要下的这一份大小（字节）；未知为 -1/0
 */
data class DuplicateHit(
    val count: Int,
    val lastCreateTime: Long,
    val fileName: String,
    val totalSize: Long
)

/**
 * 一个待下载项（批量过闸用）：主判据看 [url]，兜底判据看 [fileName] + [size]。
 *
 * @param size 已知大小（字节）；-1/0 = 未知，此时兜底判据不参与判断
 */
data class DownloadCandidate(
    val url: String,
    val fileName: String,
    val size: Long
)

/**
 * 重复下载判据（**只查数据库，不扫文件系统**）。
 *
 * 双判据：
 * - 主判据：`download_task.url` 完全相同 —— 同一入口重复点两次；
 * - 兜底判据：`fileName` + `totalSize` 同时相同 —— 直链带时效签名时 URL 每次都变，
 *   但文件名与大小不变，据此仍能认出「同一个文件」。
 *
 * ★ 为什么**不**看 savePath 是否存在：任务记录里的 savePath 可能指向被用户删掉的文件、
 *   也可能是 MediaStore uri / 引擎目录里的路径，判断成本高且会误判；用户要的是「这个文件下过没」，
 *   历史任务记录本身就是答案。所以这里只查库。
 */
class DownloadDuplicateFinder(private val dao: DownloadTaskDao) {

    /**
     * 单文件判据：命中返回 [DuplicateHit]（命中次数 + 最近一次时间），未命中返回 null。
     *
     * 先按 URL 查，URL 没命中再按「文件名 + 大小」兜底；大小未知时兜底判据跳过
     * （未知大小时 fileName 相同也可能只是同名不同文件，误报比漏报更烦人）。
     */
    suspend fun find(url: String, fileName: String, size: Long): DuplicateHit? {
        val byUrl = if (url.isNotBlank()) {
            runCatching { dao.countByUrl(url) }.getOrDefault(0)
        } else {
            0
        }
        if (byUrl > 0) {
            val last = runCatching { dao.lastCreateTimeByUrl(url) }.getOrNull() ?: 0L
            return DuplicateHit(byUrl, last, fileName, size)
        }
        if (size <= 0L || fileName.isBlank()) return null
        val byFile = runCatching { dao.countByFile(fileName, size) }.getOrDefault(0)
        if (byFile <= 0) return null
        val last = runCatching { dao.lastCreateTimeByFile(fileName, size) }.getOrNull() ?: 0L
        return DuplicateHit(byFile, last, fileName, size)
    }

    /**
     * 批量判据：返回 **命中项在 [items] 里的下标**（0 起）。
     *
     * 两级判断与单文件一致：先整批按 URL 查，剩下的再按「文件名 + 大小」查。
     * 分块是因为 SQLite 单条语句的绑定变量上限是 999（见 [CHUNK]）。
     */
    suspend fun findIndexes(items: List<DownloadCandidate>): Set<Int> {
        if (items.isEmpty()) return emptySet()
        val hits = LinkedHashSet<Int>()
        // 主判据：url 完全相同
        val indexed = items.withIndex()
        indexed.filter { it.value.url.isNotBlank() }.chunked(CHUNK).forEach { group ->
            val urls = group.map { it.value.url }.distinct()
            if (urls.isEmpty()) return@forEach
            val existing = runCatching { dao.findExistingUrls(urls) }
                .getOrDefault(emptyList())
                .toSet()
            if (existing.isEmpty()) return@forEach
            group.forEach { (index, item) ->
                if (item.url in existing) hits.add(index)
            }
        }
        // 兜底判据：fileName + totalSize 同时相同（只查还差得上的那些；大小未知的跳过）
        indexed
            .filter { it.index !in hits && it.value.size > 0L && it.value.fileName.isNotBlank() }
            .chunked(CHUNK)
            .forEach { group ->
                val names = group.map { it.value.fileName }.distinct()
                val sizes = group.map { it.value.size }.distinct()
                if (names.isEmpty() || sizes.isEmpty()) return@forEach
                // IN + IN 返回的是候选集，这里必须再按 (名称, 大小) 精确比对
                val existing = runCatching { dao.findExistingFileSizes(names, sizes) }
                    .getOrDefault(emptyList())
                    .map { it.fileName to it.totalSize }
                    .toSet()
                if (existing.isEmpty()) return@forEach
                group.forEach { (index, item) ->
                    if ((item.fileName to item.size) in existing) hits.add(index)
                }
            }
        return hits
    }

    companion object {
        /** 单条 SQL 的绑定变量预算：SQLite 编译期上限 999，留足余量 */
        private const val CHUNK = 400
    }
}
