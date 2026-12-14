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

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 解析历史（「收藏与历史」页的「历史」分页）。
 *
 * ★ **为什么单独建表，而不是给 `bookmark` 表加 type 字段**：
 * 1. 历史需要 `success / errorCode / errorText` 三个收藏完全用不到的列，塞进 bookmark 表就得给
 *    「不变的部分」也加列；
 * 2. 更要紧的是 bookmark 表上有 4 条既有查询（全部 / 主页快捷方式 / 分类去重 / 增删改），
 *    混存后**每一条都得补 `WHERE type = ...`**，漏一条就会让历史条目漏进收藏列表、分类筛选、
 *    主页快捷方式 —— 改动面从「加一张表」变成「改遍所有既有读路径」，风险反而更大；
 * 3. 独立的表还能天然带「同一链接只留一条 + 只留最近 N 条」的唯一索引与裁剪查询。
 *
 * 所以选**新建 `parse_history` 表**（v24 → v25 迁移只做 CREATE TABLE + CREATE INDEX，不动任何既有表）。
 *
 * [link] 唯一：同一链接重复解析只更新时间与结果，不重复堆积（写入用 REPLACE）。
 */
@Entity(
    tableName = "parse_history",
    indices = [Index(value = ["link"], unique = true)]
)
data class ParseHistoryEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    /** 被解析的链接（视频链接存识别出的规范链接；网盘存分享链接；口令解析成功后存换出的分享链接） */
    val link: String,
    /** 平台枚举名（SharePlatform / VideoPlatform 的 name；识别不出为空串） */
    val platform: String = "",
    /** 解析成功时的标题（网盘分享标题 / 视频作品标题）；失败为空串 */
    val title: String = "",
    /** 最后一次解析的时间（同链接重复解析只更新它） */
    val parseTime: Long = System.currentTimeMillis(),
    /** 结果：true = 成功，false = 失败 */
    val success: Boolean = false,
    /**
     * 失败错误码（成功为空串）。
     *
     * 取值是**已有的枚举/异常名**，不另造一套码表：`VideoParseErrorKind` 的 name
     * （BLOCKED / NOT_FOUND / NETWORK / UNSUPPORTED / UNKNOWN）、异常类名，以及本表 companion
     * 里的两个流程级常量（[CODE_UNRECOGNIZED] / [CODE_PARSE_FAILED]）。
     */
    val errorCode: String = "",
    /** 失败时给用户看的那句话（沿用现有错误码文案，[errorCode] 只是给日志/排查用的短码） */
    val errorText: String = ""
) {
    companion object {
        /** 历史最多保留的条数（超出丢最旧） */
        const val MAX_ENTRIES = 200

        /** 链接三种识别方式全都没命中（网盘 / 视频 / GitHub） */
        const val CODE_UNRECOGNIZED = "UNRECOGNIZED"

        /** 网盘会话建立失败（平台已知，但建会话 / 列表接口报错） */
        const val CODE_PARSE_FAILED = "PARSE_FAILED"
    }
}
