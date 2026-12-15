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

package com.mustard.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface DownloadTaskDao {

    @Query("SELECT * FROM download_task ORDER BY createTime DESC")
    fun observeAll(): Flow<List<DownloadTaskEntity>>

    @Insert
    suspend fun insert(task: DownloadTaskEntity): Long

    @Query("SELECT * FROM download_task WHERE id = :id")
    suspend fun get(id: Long): DownloadTaskEntity?

    /** 同一批次的全部任务：进程重启后按 batchId 从库里恢复批次进度/终态聚合 */
    @Query("SELECT * FROM download_task WHERE batchId = :batchId")
    suspend fun listByBatch(batchId: String): List<DownloadTaskEntity>

    @Query("UPDATE download_task SET status = :status, downloadedSize = :downloadedSize, totalSize = :totalSize WHERE id = :id")
    suspend fun updateProgress(id: Long, status: Int, downloadedSize: Long, totalSize: Long)

    @Query("UPDATE download_task SET chunkCount = :chunkCount, plannedTotalSize = :totalSize WHERE id = :id")
    suspend fun updatePlan(id: Long, chunkCount: Int, totalSize: Long)

    @Query("UPDATE download_task SET requestHeadersJson = :encryptedHeaders WHERE id = :id")
    suspend fun updateRequestHeaders(id: Long, encryptedHeaders: String)

    @Query("UPDATE download_task SET status = 2 WHERE status = 1 OR status = 0")
    suspend fun markInterruptedAsPaused()

    @Query("UPDATE download_task SET status = :status WHERE id = :id")
    suspend fun updateStatus(id: Long, status: Int)

    @Query("UPDATE download_task SET errorMsg = :errorMsg WHERE id = :id")
    suspend fun updateError(id: Long, errorMsg: String)

    @Query("UPDATE download_task SET status = :status, savePath = :savePath, avgSpeed = :avgSpeed WHERE id = :id")
    suspend fun complete(id: Long, status: Int, savePath: String, avgSpeed: Long = 0L)

    @Query("DELETE FROM download_task WHERE id = :id")
    suspend fun delete(id: Long)

    /** 记下这条任务对应的 Gopeed 引擎任务 ID（走引擎下载时才写） */
    @Query("UPDATE download_task SET engineTaskId = :engineTaskId WHERE id = :id")
    suspend fun updateEngineTaskId(id: Long, engineTaskId: String)

    /** 磁力任务完成时把占位显示名换成真正的种子名（种子名要等引擎解析出元数据才有） */
    @Query("UPDATE download_task SET fileName = :name WHERE id = :id")
    suspend fun updateFileName(id: Long, name: String)

    // ---------- 重复下载判据（只查库，不碰文件系统）----------
    //
    // 主判据 = url 完全相同；兜底判据 = fileName + totalSize 同时相同。
    // 2026-12-14 用户定稿：**只统计已完成（status = 3）**，未完成/失败/取消都不算「下载过」，
    // 否则一次失败的尝试就会让下次下载被误提醒。
    // 为什么要有兜底：网盘/媒体平台的直链普遍带时效签名，同一个文件每次取链 URL 都不一样，
    // 只认 URL 会把「同一文件再下一次」当成全新文件。

    /** 主判据：这个 URL 在库里有多少条任务（= 已下载过几次） */
    @Query("SELECT COUNT(*) FROM download_task WHERE url = :url AND status = 3")
    suspend fun countByUrl(url: String): Int

    /** 兜底判据：文件名 + 总大小同时相同的任务条数 */
    @Query("SELECT COUNT(*) FROM download_task WHERE fileName = :fileName AND totalSize = :totalSize AND status = 3")
    suspend fun countByFile(fileName: String, totalSize: Long): Int

    /** 主判据最近一次记录的时间（毫秒）；没有记录时返回 null */
    @Query("SELECT MAX(createTime) FROM download_task WHERE url = :url AND status = 3")
    suspend fun lastCreateTimeByUrl(url: String): Long?

    /** 兜底判据最近一次记录的时间（毫秒）；没有记录时返回 null */
    @Query("SELECT MAX(createTime) FROM download_task WHERE fileName = :fileName AND totalSize = :totalSize AND status = 3")
    suspend fun lastCreateTimeByFile(fileName: String, totalSize: Long): Long?

    /** 批量主判据：这批 url 里已经出现在库中的那些 */
    @Query("SELECT DISTINCT url FROM download_task WHERE url IN (:urls) AND status = 3")
    suspend fun findExistingUrls(urls: List<String>): List<String>

    /**
     * 批量兜底判据：这批文件名/大小里已经在库中的「文件名 + 总大小」组合。
     *
     * IN 与 IN 之间是笛卡尔式的「任一名字 × 任一大小」，返回的是**候选集**，
     * 调用方必须再按 (fileName,totalSize) 精确比对（见 `DownloadDuplicateFinder`）。
     */
    @Query(
        "SELECT DISTINCT fileName, totalSize FROM download_task " +
            "WHERE fileName IN (:fileNames) AND totalSize IN (:sizes) AND status = 3"
    )
    suspend fun findExistingFileSizes(fileNames: List<String>, sizes: List<Long>): List<FileSizeKey>

    /** 还在引擎里跑、需要同步进度的任务（已完成/失败的不再同步） */
    @Query(
        "SELECT * FROM download_task WHERE engineTaskId != '' " +
            "AND status != 3 AND status != 4"
    )
    suspend fun listSyncableEngineTasks(): List<DownloadTaskEntity>
}

/** [DownloadTaskDao.findExistingFileSizes] 的投影：库里已经出现过的「文件名 + 总大小」组合 */
data class FileSizeKey(
    val fileName: String,
    val totalSize: Long
)
