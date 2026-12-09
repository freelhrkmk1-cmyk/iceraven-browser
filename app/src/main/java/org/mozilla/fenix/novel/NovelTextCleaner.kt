/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.novel

/** Pure text helpers for the novel TXT output. No Android dependencies — unit-testable. */
object NovelTextCleaner {

    private val urlPattern = Regex("""https?://\S+|www\.\S+""", RegexOption.IGNORE_CASE)

    /**
     * Removes ad / navigation lines from one chapter's raw text.
     *
     * A line is dropped when it is blank, contains a URL, or contains any of [keywords]
     * (case-insensitive substring match). Surviving lines are trimmed and joined with blank
     * lines between paragraphs; runs of blank lines collapse to one.
     */
    fun cleanChapter(rawText: String, keywords: List<String>): String {
        val lowerKeywords = keywords.map { it.lowercase() }
        val kept = ArrayList<String>()
        for (rawLine in rawText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) {
                continue
            }
            if (urlPattern.containsMatchIn(line)) {
                continue
            }
            val lower = line.lowercase()
            if (lowerKeywords.any { it.isNotEmpty() && lower.contains(it) }) {
                continue
            }
            kept.add(line)
        }
        return kept.joinToString("\n\n")
    }

    /** Assembles the final TXT: title header, then one section per chapter. */
    fun assembleTxt(
        novelTitle: String,
        chapters: List<Pair<String, String>>,
        missing: List<Pair<String, String>>,
    ): String = buildString {
        appendLine(novelTitle)
        appendLine("=".repeat(novelTitle.length.coerceAtLeast(3)))
        appendLine()
        if (missing.isNotEmpty()) {
            appendLine("— Không tải được ${missing.size} chương (cần đăng nhập / trả phí hoặc lỗi mạng):")
            for ((title, reason) in missing) {
                appendLine("  • $title ($reason)")
            }
            appendLine()
        }
        for ((title, text) in chapters) {
            appendLine(title)
            appendLine()
            appendLine(text)
            appendLine()
            appendLine()
        }
    }

    /**
     * Makes a safe file name from the novel title: strips characters illegal on Android /
     * Windows, collapses whitespace, caps length, and appends ".txt".
     */
    fun sanitizeFileName(title: String): String {
        val cleaned = title
            .replace(Regex("""[\\/:*?"<>|]"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trim('.', ' ')
            .take(80)
            .ifEmpty { "truyen" }
        return "$cleaned.txt"
    }
}
