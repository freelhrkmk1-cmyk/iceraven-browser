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
     *
     * Sites often put two near-identical names in the heading, e.g.
     * "Võ Thần Chúa Tể / Vũ Thần Chúa Tể" — without de-duplication the file
     * would be named with the title twice. A trailing " / " segment is
     * dropped when most of its words already appear in the first segment.
     */
    fun sanitizeFileName(title: String): String {
        val cleaned = dedupeTitle(title)
            .replace(Regex("""[\\/:*?"<>|]"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trim('.', ' ')
            .take(80)
            .ifEmpty { "truyen" }
        return "$cleaned.txt"
    }

    /**
     * Drops a trailing " / " segment of [title] when it is (nearly) the same
     * title again. Repeated while it applies ("A / A / A" → "A").
     */
    fun dedupeTitle(title: String): String {
        var result = title.trim()
        while (true) {
            val idx = result.lastIndexOf(" / ")
            if (idx < 0) {
                break
            }
            val head = result.substring(0, idx).trim()
            val tail = result.substring(idx + 3).trim()
            if (head.isEmpty() || tail.isEmpty() || !isNearDuplicate(head, tail)) {
                break
            }
            result = head
        }
        return result
    }

    /** True when at least half of [tail]'s words already appear in [head]. */
    private fun isNearDuplicate(head: String, tail: String): Boolean {
        val headWords = head.lowercase().split(Regex("""\s+""")).toSet()
        val tailWords = tail.lowercase().split(Regex("""\s+""")).toSet()
        if (headWords.isEmpty() || tailWords.isEmpty()) {
            return false
        }
        val overlap = tailWords.intersect(headWords).size
        return overlap * 2 >= tailWords.size
    }

    /** Human-readable size for the "Đã lưu" message, e.g. "1,2 MB". */
    fun formatSize(bytes: Long): String {
        if (bytes < 1024) {
            return "$bytes B"
        }
        val kb = bytes / 1024.0
        if (kb < 1024) {
            return String.format(java.util.Locale.US, "%.1f KB", kb)
        }
        return String.format(java.util.Locale.US, "%.1f MB", kb / 1024.0)
    }
}
