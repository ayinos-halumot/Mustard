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

package com.mustard.app.util

import com.mustard.app.R
import com.mustard.app.data.network.video.VideoMedia

/**
 * 解析结果的「一句话统计」与 notice 分类 —— 解析成功提示的**唯一出处**。
 *
 * 为什么集中在这里：解析页的成功提示以前是「解析完成：N 个媒体」+ 原样弹 `result.notice`，
 * 用户看到的是「3 个媒体」外加一堆「DASH 合轨失败已回退 720P」这类内部术语。现在：
 * ① 界面上**只留一条统计句**，按画质分档（原画 / 具体分辨率 / 降档）；
 * ② 同一条链接再解析一次，第一行换成「该链接已重复解析，按最新内容抓取」，第二行还是统计句；
 * ③ `notice` 一律不弹：技术类（降级 / 回退 / 内部重试 / 接口回退）只写诊断日志，
 *    「已经是原画」类（如「N 张图已换取去水印原图」）直接丢弃，连日志都不写。
 *
 * 本类只做**判断与拼句**，不碰界面也不碰日志：界面由 `ResolveViewModel` 调 `SnackbarController`，
 * 日志由那边调 `DiagnosticLog`。文案全部走 [AppStrings]（值在 `strings_resolve.xml`）。
 */
object QualityStats {

    /**
     * 画质的档位。
     *
     * `key` 用于日志与排序（不翻译），`label` 才给用户看。
     */
    sealed interface Tier {
        /** 稳定键（不翻译）：`original` / `720P` 这类分辨率 / `degraded` */
        val key: String

        /** 原画（quality 文本里出现 `原画` / `原图`） */
        data object Original : Tier {
            override val key: String get() = "original"
        }

        /**
         * 具体分辨率。
         *
         * @param pixels 短边像素（`1920×1080` 与 `1080×1920` 都是 1080，`4K` 记 2160），只用于排序
         * @param label 展示用标签（`1080P` / `4K`）
         */
        data class Pixels(val pixels: Int, val label: String) : Tier {
            override val key: String get() = label
        }

        /** 降档，又取不到具体分辨率（`默认档`、`hd`、空串都算这一档） */
        data object Degraded : Tier {
            override val key: String get() = "degraded"
        }
    }

    /** 一条 notice 该不该上界面 */
    enum class NoticeAction {
        /** 丢弃：不弹、也不写日志（纯「已经是原画」类） */
        DROP,

        /** 只写日志：技术上降级 / 回退 / 内部重试类，以及一时归不了类的其它 notice（保守） */
        LOG
    }

    /**
     * 「已经是原画」类关键词：这些 notice 只是告知结果已是最优，没有任何可执行信息。
     *
     * 只在**不含** [TECH_WORDS] 时才算丢弃 —— 见 [noticeAction]。
     */
    private val ORIGINAL_WORDS = listOf("原图", "原画", "去水印")

    /**
     * 「技术类」关键词：命中任何一个就只写日志，不弹界面。
     *
     * 小写比较，所以 `DASH` / `dash`、`HLS` / `hls`、`isHls` 都归一身。
     */
    private val TECH_WORDS = listOf(
        "dash", "合轨", "wbi", "pcdn", "探测", "ttwid", "playurl", "端点",
        "降级", "回退", "预算", "未登录", "码率", "签名", "hls", "ishls"
    )

    /** `1080P` / `720p` / `1080P60` / `1080P+` 里的分辨率（后面不能再跟字母，避免吃掉 `720pixel` 这种） */
    private val RESOLUTION_PX = Regex("""(\d{3,4})\s*[pP](?![a-zA-Z])""")

    /** `1920×1080` / `1080x1920` / `1920*1080` 这类宽高写法 */
    private val RESOLUTION_WH = Regex("""(\d{3,4})\s*[x×*X]\s*(\d{3,4})""")

    /** `4K`（前面不能贴数字，否则 `14K` 也会命中） */
    private val RESOLUTION_4K = Regex("""(?<![0-9])4\s*[kK]""")

    // ---------- 分类 ----------

    /** 一条媒体属于哪一档 */
    fun classify(media: VideoMedia): Tier = classifyQuality(media.quality)

    /**
     * 按 quality 文本判档，规则（顺序即优先级）：
     *
     * 1. 空串 → [Tier.Degraded]（没写清晰度不算「原画」，也不编一个分辨率出来）
     * 2. 含 `原画` / `原图` → [Tier.Original]（`原画（含音轨）`、`原图` 都在这里）
     * 3. 含 `4K` → `4K`
     * 4. 含 `1920×1080` 这类宽高 → 取**短边**（`1080×1920` 也是 `1080P`）
     * 5. 含 `1080P` / `720p` 这类 → 归一成大写 `NNNP`（`1080P60` / `1080P+` → `1080P`）
     * 6. 其它（`默认档`、`hd`、`高清`、`画质 80`、`动图`）→ [Tier.Degraded]
     */
    fun classifyQuality(quality: String): Tier {
        val text = quality.trim()
        if (text.isEmpty()) return Tier.Degraded
        if (ORIGINAL_WORDS.any { text.contains(it) }) return Tier.Original
        if (RESOLUTION_4K.containsMatchIn(text)) return Tier.Pixels(2160, "4K")
        RESOLUTION_WH.find(text)?.let { m ->
            val a = m.groupValues[1].toIntOrNull() ?: 0
            val b = m.groupValues[2].toIntOrNull() ?: 0
            val short = minOf(a, b)
            if (short > 0) return Tier.Pixels(short, "${short}P")
        }
        RESOLUTION_PX.find(text)?.let { m ->
            m.groupValues[1].toIntOrNull()?.let { px -> return Tier.Pixels(px, "${px}P") }
        }
        return Tier.Degraded
    }

    /** 档位的展示文案（原画 / 720P / 降档） */
    fun label(tier: Tier): String = when (tier) {
        Tier.Original -> AppStrings.get(R.string.rs_summary_tier_original)
        is Tier.Pixels -> tier.label
        Tier.Degraded -> AppStrings.get(R.string.rs_summary_tier_degraded)
    }

    // ---------- 统计句 ----------

    /**
     * 视频结果的统计句：`3 个媒体（原画 2、720P 1）`。
     *
     * 全部原画时用 `3 个媒体（全部原画）`；没有任何可分辨档位时退化成 `3 个媒体`。
     * 分档按「原画 → 分辨率从高到低 → 降档」排，不按解析顺序，同一条链接每次看到的顺序一致。
     */
    fun summarize(medias: List<VideoMedia>): String {
        if (medias.isEmpty()) return AppStrings.get(R.string.rs_summary_media, 0)
        val counts = LinkedHashMap<Tier, Int>()
        for (media in medias) {
            val tier = classify(media)
            counts[tier] = (counts[tier] ?: 0) + 1
        }
        if (counts.size == 1 && counts.containsKey(Tier.Original)) {
            return AppStrings.get(R.string.rs_summary_media_all_original, medias.size)
        }
        val ordered = counts.entries.sortedWith(
            compareBy<Map.Entry<Tier, Int>>({ rankOf(it.key) }, { -pixelsOf(it.key) })
        )
        val join = AppStrings.get(R.string.rs_summary_tier_join)
        val items = ordered.joinToString(join) { e ->
            AppStrings.get(R.string.rs_summary_tier_item, label(e.key), e.value)
        }
        return AppStrings.get(R.string.rs_summary_media_detail, medias.size, items)
    }

    /**
     * 网盘目录的统计句：`12 个文件（3 个文件夹）`。
     *
     * [files] 是列表总条数（文件夹也算一条，与 `3 个媒体（原画 2、720P 1）` 的口径一致），
     * [folders] 是其中 `isdir` 的条数；没有文件夹时退化成 `12 个文件`。
     */
    fun summarize(files: Int, folders: Int): String =
        if (files > 0 && folders > 0) {
            AppStrings.get(R.string.rs_summary_files_detail, files, folders)
        } else {
            AppStrings.get(R.string.rs_summary_files, files)
        }

    /**
     * 成功提示的完整文案（界面上就是这一条）：
     * - 首次：`解析完成 · 3 个媒体（原画 2、720P 1）`
     * - 重复：`该链接已重复解析，按最新内容抓取` + 换行 + 统计句（一条提示两行）
     *
     * [summary] 为空（取不到文案，如单测里没装配 [AppStrings]）时返回空串，调用方据此不弹。
     */
    fun doneText(summary: String, repeated: Boolean): String {
        val body = summary.trim()
        if (body.isEmpty()) return ""
        return if (repeated) {
            AppStrings.get(R.string.rs_summary_repeat, body)
        } else {
            AppStrings.get(R.string.rs_summary_done, body)
        }
    }

    // ---------- notice 分类 ----------

    /**
     * 这条 notice 该丢弃还是只写日志。规则（顺序即优先级）：
     *
     * 1. 空串 → [NoticeAction.DROP]（本来就不用显示）
     * 2. 含任一 [TECH_WORDS] → [NoticeAction.LOG]（技术类：降级 / 回退 / 内部重试 / 接口回退）
     * 3. 含 `原图` / `原画` / `去水印` 且不含技术词 → [NoticeAction.DROP]（纯「已经是原画」）
     * 4. 其它 → [NoticeAction.LOG]（保守：宁可在日志里多一行，也别把没归类的信息丢干净）
     *
     * 「含技术词」优先于「含原画词」：`3 张图已去水印原图，另 1 张降级回退` 里既有原画词又有降级，
     * 这种要留在日志里。
     */
    fun noticeAction(notice: String): NoticeAction {
        val text = notice.trim()
        if (text.isEmpty()) return NoticeAction.DROP
        val lower = text.lowercase()
        if (TECH_WORDS.any { lower.contains(it) }) return NoticeAction.LOG
        if (ORIGINAL_WORDS.any { text.contains(it) }) return NoticeAction.DROP
        return NoticeAction.LOG
    }

    // ---------- 排序辅助 ----------

    /** 排序权重：原画 0，分辨率 1，降档 2 */
    private fun rankOf(tier: Tier): Int = when (tier) {
        Tier.Original -> 0
        is Tier.Pixels -> 1
        Tier.Degraded -> 2
    }

    /** 分辨率档的像素（非分辨率档给 0），配合负号做降序 */
    private fun pixelsOf(tier: Tier): Int = when (tier) {
        is Tier.Pixels -> tier.pixels
        else -> 0
    }
}
