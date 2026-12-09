/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.novel

import android.content.Context
import androidx.core.content.edit

/**
 * The user-editable list of ad keywords used by [NovelTextCleaner].
 *
 * Any line in a downloaded chapter that contains one of these keywords (case-insensitive)
 * is dropped from the TXT output. Stored as one keyword per line in a dedicated
 * SharedPreferences file so it never touches the shared app preferences.
 *
 * The defaults cover the ad / navigation lines that commonly slip into chapter text on
 * Chinese and Vietnamese novel sites. The user can add keywords when ads slip through
 * (Settings → "Từ khoá quảng cáo (tải truyện)") or remove ones that over-filter.
 */
class NovelAdKeywordsRepository(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** The effective keyword list: the user's list when set, otherwise [DEFAULT_KEYWORDS]. */
    fun getKeywords(): List<String> {
        val raw = prefs.getString(KEY_AD_KEYWORDS, null) ?: return DEFAULT_KEYWORDS
        return raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
            .ifEmpty { DEFAULT_KEYWORDS }
    }

    /** Replaces the list. Blank lines are dropped; an empty list resets to the defaults. */
    fun setKeywords(keywords: List<String>) {
        val cleaned = keywords.map { it.trim() }.filter { it.isNotEmpty() }
        prefs.edit {
            if (cleaned.isEmpty()) {
                remove(KEY_AD_KEYWORDS)
            } else {
                putString(KEY_AD_KEYWORDS, cleaned.joinToString("\n"))
            }
        }
    }

    /** Forgets the user's list, going back to [DEFAULT_KEYWORDS]. */
    fun resetToDefaults() {
        prefs.edit { remove(KEY_AD_KEYWORDS) }
    }

    companion object {
        const val PREFS_NAME = "yx_novel_prefs"
        const val KEY_AD_KEYWORDS = "ad_keywords"

        /** Default ad / navigation lines seen on Chinese + Vietnamese novel sites. */
        val DEFAULT_KEYWORDS: List<String> = listOf(
            // Site branding / ads (Chinese).
            // NOTE: no bare ".com" here — it used to drop any story line that
            // merely mentioned ".com" (e.g. a character naming a website).
            // Real URLs are already dropped by NovelTextCleaner's urlPattern,
            // and "www." below still catches bare site plugs.
            "笔趣阁",
            "www.",
            "请记住",
            "最快更新",
            "无弹窗",
            "无广告",
            "喜欢本书",
            "请收藏",
            "投推荐票",
            "求收藏",
            "求订阅",
            "求月票",
            "本书首发",
            "请访问",
            "最新章节",
            "手机版",
            "本章未完",
            "点击下一页",
            "点击下一頁",
            // Navigation lines.
            "上一章",
            "下一章",
            "返回目录",
            "章节目录",
            "章節目錄",
            // Author notes / tips that are not story text.
            "PS：",
            "Ps：",
            "ps:",
            "感谢打赏",
            // Vietnamese sites.
            "TruyenFull",
            "truyenfull",
            "truyenyy",
            "Quảng cáo",
            "Mục lục",
            "Chương trước",
            "Chương sau",
            "Đọc truyện",
            "Truyện được dịch",
        )
    }
}
