/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.novel

import java.io.BufferedReader
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Pure, streaming TXT -> EPUB 3 converter. It deliberately has no Android
 * dependencies and is not called by novel scanning/fetching: conversion is
 * independent post-processing of a TXT file that already exists.
 *
 * Memory use is bounded by one input line plus the chapter-title list needed
 * for the OPF/nav (a few thousand short titles for a very long novel), never
 * by the size of the book. Chapter XHTML is written to the ZIP as it is read.
 */
object TxtEpubConverter {

    data class Result(val title: String, val chapters: Int)

    private const val GENERIC_SECTION_CHARS = 200_000

    // Headings must be a whole, reasonably short line. In particular the YX
    // missing-chapter bullets ("  • Chương 9 (...)") cannot match because
    // every pattern is anchored at the start of the trimmed line.
    private val headingPatterns = listOf(
        Regex(
            """^(chương|chuong|chapter|hồi|hoi|tiết|tiet)\s+\d{1,6}\s*(?:[.:：)\-–—]\s*.*|\s+\S.*)?$""",
            RegexOption.IGNORE_CASE,
        ),
        Regex(
            """^(quyển|quyen|phần|phan|tập|tap|volume|vol\.?|part|book)\s+(?:\d{1,6}|[ivxlcdm]{1,8})\s*(?:[.:：)\-–—]\s*.*|\s+\S.*)?$""",
            RegexOption.IGNORE_CASE,
        ),
        Regex("""^第\s*[0-9一二三四五六七八九十百千万两零〇]+\s*[章節节回卷集部].*$"""),
        Regex(
            """^(ngoại truyện|ngoai truyen|phiên ngoại|phien ngoai|lời mở đầu|loi mo dau|mở đầu|mo dau|văn án|van an|giới thiệu|gioi thieu|kết thúc|ket thuc|hậu ký|hau ky|prologue|epilogue|序章|楔子|尾声|番外)(?:\s+\d{1,6})?\s*(?:[.:：)\-–—]\s*.*)?$""",
            RegexOption.IGNORE_CASE,
        ),
    )

    internal fun isChapterHeading(line: String): Boolean {
        val text = line.trim()
        if (text.isEmpty() || text.length > 160) return false
        return headingPatterns.any { it.matches(text) }
    }

    fun convert(
        reader: BufferedReader,
        output: OutputStream,
        fallbackTitle: String,
        onChapter: (Int) -> Unit = {},
    ): Result {
        val lines = PushbackLines(reader)
        var title = fallbackTitle.trim().ifEmpty { "Truyện" }

        // NovelTextCleaner.assembleTxt writes exactly: title, a line of '='
        // at least 3 long, then the body. Only that certain header is
        // consumed as the book title; an ordinary TXT keeps its first line.
        val first = lines.nextNonBlank()
        if (first != null) {
            val second = lines.next()
            if (second != null && second.trim().length >= 3 && second.trim().all { it == '=' }) {
                title = first.trim().removePrefix("\uFEFF").ifEmpty { title }
            } else {
                if (second != null) lines.push(second)
                lines.push(first)
            }
        }

        val titles = ArrayList<String>()
        ZipOutputStream(output, Charsets.UTF_8).use { zip ->
            writeStoredMimetype(zip)
            zip.writeText(
                "META-INF/container.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>
""",
            )
            zip.writeText(
                "OEBPS/style.css",
                "body{line-height:1.6;margin:5%;}h1{font-size:1.4em;line-height:1.3;margin:0 0 1em;}p{margin:0 0 .8em;text-indent:1.5em;}\n",
            )

            var sectionOpen = false
            var sectionGeneric = false
            var sectionChars = 0
            var genericPart = 0
            var sawHeading = false

            fun closeSection() {
                if (!sectionOpen) return
                zip.writeUtf8("</body></html>\n")
                zip.closeEntry()
                sectionOpen = false
            }

            fun openSection(sectionTitle: String, generic: Boolean) {
                closeSection()
                titles.add(sectionTitle)
                sectionGeneric = generic
                sectionChars = 0
                sectionOpen = true
                zip.putNextEntry(ZipEntry(chapterPath(titles.size)))
                zip.writeUtf8(
                    """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml"><head><title>${escapeXml(sectionTitle)}</title><link rel="stylesheet" type="text/css" href="style.css"/></head><body><h1>${escapeXml(sectionTitle)}</h1>
""",
                )
                onChapter(titles.size)
            }

            fun ensureGenericSection() {
                if (!sectionOpen || (sectionGeneric && sectionChars >= GENERIC_SECTION_CHARS)) {
                    genericPart++
                    val name = when {
                        !sawHeading && genericPart == 1 -> "Nội dung"
                        sawHeading -> "Nội dung"
                        else -> "Phần $genericPart"
                    }
                    openSection(name, generic = true)
                }
            }

            while (true) {
                val raw = lines.next() ?: break
                val line = raw.removePrefix("\uFEFF").trim()
                if (line.isEmpty()) continue
                if (isChapterHeading(line)) {
                    sawHeading = true
                    openSection(line, generic = false)
                } else {
                    // Text before the first recognised heading (including a
                    // YX missing-chapter note) stays as front matter, in one
                    // section, instead of becoming fake chapters.
                    if (!sectionOpen && !sawHeading) {
                        openSection("Nội dung", generic = true)
                        genericPart = 1
                    } else {
                        ensureGenericSection()
                    }
                    zip.writeUtf8("<p>${escapeXml(line)}</p>\n")
                    sectionChars += line.length
                }
            }
            if (titles.isEmpty()) openSection("Nội dung", generic = true)
            closeSection()

            val identifier = "urn:uuid:${UUID.randomUUID()}"
            zip.writeText("OEBPS/content.opf", opf(title, titles, identifier))
            zip.writeText("OEBPS/nav.xhtml", nav(title, titles))
            zip.writeText("OEBPS/toc.ncx", ncx(title, titles, identifier))
        }
        return Result(title, titles.size)
    }

    private class PushbackLines(private val reader: BufferedReader) {
        private val pushed = ArrayDeque<String>()
        fun next(): String? = if (pushed.isEmpty()) reader.readLine() else pushed.removeLast()
        fun push(line: String) = pushed.addLast(line)
        fun nextNonBlank(): String? {
            while (true) {
                val line = next() ?: return null
                if (line.isNotBlank()) return line
            }
        }
    }

    private fun chapterPath(index: Int) = "OEBPS/chapter-%06d.xhtml".format(Locale.US, index)
    private fun chapterHref(index: Int) = "chapter-%06d.xhtml".format(Locale.US, index)

    private fun writeStoredMimetype(zip: ZipOutputStream) {
        val bytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
        val entry = ZipEntry("mimetype").apply {
            method = ZipEntry.STORED
            size = bytes.size.toLong()
            compressedSize = bytes.size.toLong()
            crc = CRC32().apply { update(bytes) }.value
        }
        zip.putNextEntry(entry)
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun ZipOutputStream.writeUtf8(text: String) = write(text.toByteArray(Charsets.UTF_8))

    private fun ZipOutputStream.writeText(path: String, text: String) {
        putNextEntry(ZipEntry(path))
        writeUtf8(text)
        closeEntry()
    }

    private fun opf(title: String, titles: List<String>, identifier: String): String {
        val modified = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
        return buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<package xmlns=\"http://www.idpf.org/2007/opf\" unique-identifier=\"bookid\" version=\"3.0\">")
            append("<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">")
            append("<dc:identifier id=\"bookid\">").append(escapeXml(identifier)).append("</dc:identifier>")
            append("<dc:title>").append(escapeXml(title)).append("</dc:title>")
            append("<dc:language>vi</dc:language>")
            append("<meta property=\"dcterms:modified\">").append(modified).append("</meta></metadata><manifest>")
            append("<item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>")
            append("<item id=\"ncx\" href=\"toc.ncx\" media-type=\"application/x-dtbncx+xml\"/>")
            append("<item id=\"css\" href=\"style.css\" media-type=\"text/css\"/>")
            titles.indices.forEach { i ->
                append("<item id=\"c${i + 1}\" href=\"${chapterHref(i + 1)}\" media-type=\"application/xhtml+xml\"/>")
            }
            append("</manifest><spine toc=\"ncx\">")
            titles.indices.forEach { i -> append("<itemref idref=\"c${i + 1}\"/>") }
            append("</spine></package>\n")
        }
    }

    private fun nav(title: String, titles: List<String>): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<html xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:epub=\"http://www.idpf.org/2007/ops\"><head><title>")
        append(escapeXml(title)).append("</title><link rel=\"stylesheet\" type=\"text/css\" href=\"style.css\"/></head>")
        append("<body><nav epub:type=\"toc\"><h1>Mục lục</h1><ol>")
        titles.forEachIndexed { i, chapter ->
            append("<li><a href=\"${chapterHref(i + 1)}\">").append(escapeXml(chapter)).append("</a></li>")
        }
        append("</ol></nav></body></html>\n")
    }

    private fun ncx(title: String, titles: List<String>, identifier: String): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<ncx xmlns=\"http://www.daisy.org/z3986/2005/ncx/\" version=\"2005-1\"><head>")
        append("<meta name=\"dtb:uid\" content=\"").append(escapeXml(identifier)).append("\"/>")
        append("<meta name=\"dtb:depth\" content=\"1\"/><meta name=\"dtb:totalPageCount\" content=\"0\"/>")
        append("<meta name=\"dtb:maxPageNumber\" content=\"0\"/></head><docTitle><text>")
        append(escapeXml(title)).append("</text></docTitle><navMap>")
        titles.forEachIndexed { i, chapter ->
            append("<navPoint id=\"c${i + 1}\" playOrder=\"${i + 1}\"><navLabel><text>")
            append(escapeXml(chapter)).append("</text></navLabel><content src=\"${chapterHref(i + 1)}\"/></navPoint>")
        }
        append("</navMap></ncx>\n")
    }

    internal fun escapeXml(text: String): String = buildString(text.length) {
        for (ch in text) {
            when {
                ch == '&' -> append("&amp;")
                ch == '<' -> append("&lt;")
                ch == '>' -> append("&gt;")
                ch == '"' -> append("&quot;")
                ch == '\'' -> append("&apos;")
                ch == '\t' || ch == '\n' || ch == '\r' -> append(ch)
                ch < ' ' || ch == '\uFFFE' || ch == '\uFFFF' -> Unit
                else -> append(ch)
            }
        }
    }
}
