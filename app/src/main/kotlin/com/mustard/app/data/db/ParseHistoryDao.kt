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
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ParseHistoryDao {

    /** 最近 [limit] 条解析记录（按时间倒序） */
    @Query("SELECT * FROM parse_history ORDER BY parseTime DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<ParseHistoryEntity>>

    /**
     * 写入一条历史。
     *
     * `link` 上有唯一索引，所以 [OnConflictStrategy.REPLACE] 会把「同一链接」的旧行换掉
     * （等价于「更新时间为一条」）—— 不需要在 ViewModel 里先查再判断，一条语句搞定。
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: ParseHistoryEntity): Long

    /**
     * 这条链接以前**解析成功**过没有（0 / 1）。
     *
     * 只认 `success = 1` 的行：失败留下的记录不算「解析过」，同一条链接先失败、后成功时
     * 仍然按首次成功处理（提示「解析完成」），再次成功才算重复解析。
     *
     * `link` 上有唯一索引，所以这是**一次索引查询**，不会扫表 —— 解析开始前调一次，
     * 决定成功提示用「解析完成」还是「该链接已重复解析」。
     * 同一链接重复解析会用 [upsert] 的 REPLACE 换掉旧行，因此「有一条成功记录」= 「以前解析过」。
     */
    @Query("SELECT COUNT(*) FROM parse_history WHERE link = :link AND success = 1")
    suspend fun countByLink(link: String): Int

    @Query("DELETE FROM parse_history WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM parse_history")
    suspend fun clear()

    /** 只保留最近 [keep] 条，其余（更旧的）删除 */
    @Query(
        "DELETE FROM parse_history WHERE id NOT IN " +
            "(SELECT id FROM parse_history ORDER BY parseTime DESC LIMIT :keep)"
    )
    suspend fun trimTo(keep: Int)
}
