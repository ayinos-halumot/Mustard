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

package com.mustard.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.mustard.app.R
import com.mustard.app.data.db.BookmarkDao
import com.mustard.app.data.db.BookmarkEntity
import com.mustard.app.data.db.ParseHistoryDao
import com.mustard.app.data.db.ParseHistoryEntity
import com.mustard.app.ui.SnackbarController
import com.mustard.app.util.AppStrings
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * 「收藏与历史」ViewModel：收藏列表（Room Flow → StateFlow）+ 分类合并 + CRUD，外加解析历史。
 *
 * 两块数据来自**两张表**（`bookmark` / `parse_history`），互不影响：
 * 收藏是用户主动存的、能分类能上主页；历史是解析动作自动留的、只保留最近 N 条。
 */
class BookmarkViewModel(
    private val dao: BookmarkDao,
    /** 解析历史 DAO；null = 未接数据库（按空列表处理，界面照常可用） */
    private val historyDao: ParseHistoryDao? = null
) : ViewModel() {

    val bookmarks: StateFlow<List<BookmarkEntity>> = dao.observeAll()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    /** 已添加到主页快捷方式的收藏（主页下方网格） */
    val homeBookmarks: StateFlow<List<BookmarkEntity>> = dao.observeHomePinned()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    /** 分类列表：预置分类 + 数据库中已出现的自定义分类（去重，保持预置在前） */
    val categories: StateFlow<List<String>> = dao.observeCategories()
        .map { db -> (BookmarkEntity.PRESET_CATEGORIES + db).distinct() }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = BookmarkEntity.PRESET_CATEGORIES
        )

    /** 解析历史（最近 [ParseHistoryEntity.MAX_ENTRIES] 条，按时间倒序） */
    val history: StateFlow<List<ParseHistoryEntity>> =
        (historyDao?.observeRecent(ParseHistoryEntity.MAX_ENTRIES) ?: flowOf(emptyList()))
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = emptyList()
            )

    fun addBookmark(
        link: String,
        title: String,
        platform: String,
        pwd: String,
        category: String
    ) {
        val trimmed = link.trim()
        if (trimmed.isBlank()) {
            SnackbarController.show(AppStrings.get(R.string.vm_bookmark_enter_link))
            return
        }
        viewModelScope.launch {
            dao.insert(
                BookmarkEntity(
                    link = trimmed,
                    title = title.trim(),
                    platform = platform,
                    pwd = pwd.trim(),
                    category = category.ifBlank { BookmarkEntity.DEFAULT_CATEGORY }
                )
            )
            SnackbarController.show(AppStrings.get(R.string.vm_bookmark_added))
        }
    }

    fun updateCategory(id: Long, category: String) {
        val cat = category.ifBlank { BookmarkEntity.DEFAULT_CATEGORY }
        viewModelScope.launch {
            dao.updateCategory(id, cat)
            SnackbarController.show(AppStrings.get(R.string.vm_bookmark_moved, cat))
        }
    }

    fun delete(id: Long) {
        viewModelScope.launch {
            dao.delete(id)
            SnackbarController.show(AppStrings.get(R.string.vm_bookmark_deleted))
        }
    }

    /** 删除单条解析记录 */
    fun deleteHistory(id: Long) {
        val history = historyDao ?: return
        viewModelScope.launch {
            history.delete(id)
            SnackbarController.show(AppStrings.get(R.string.rs_history_deleted))
        }
    }

    /** 清空全部解析记录（调用方负责二次确认） */
    fun clearHistory() {
        val history = historyDao ?: return
        viewModelScope.launch {
            history.clear()
            SnackbarController.show(AppStrings.get(R.string.rs_history_cleared))
        }
    }

    /** 添加 / 移除主页快捷方式 */
    fun setHomePinned(id: Long, pinned: Boolean) {
        viewModelScope.launch {
            dao.updateHomePinned(id, pinned)
            SnackbarController.show(
                if (pinned) {
                    AppStrings.get(R.string.vm_bookmark_pinned)
                } else {
                    AppStrings.get(R.string.vm_bookmark_unpinned)
                }
            )
        }
    }

    /** 自定义主页快捷方式色块文字（空串 = 自动取标题前几个字） */
    fun setHomeLabel(id: Long, label: String) {
        viewModelScope.launch {
            dao.updateHomeLabel(id, label.trim())
            SnackbarController.show(
                if (label.isBlank()) {
                    AppStrings.get(R.string.vm_bookmark_label_auto)
                } else {
                    AppStrings.get(R.string.vm_bookmark_label_updated)
                }
            )
        }
    }

    class Factory(
        private val dao: BookmarkDao,
        private val historyDao: ParseHistoryDao? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(BookmarkViewModel::class.java))
            return BookmarkViewModel(dao, historyDao) as T
        }
    }
}
