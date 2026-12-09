/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.chinese

import android.content.Context
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** One Hán Việt reading of a single character, as recorded in the dataset. */
data class HanVietReading(
    val char: String,
    val readings: List<String>,
)

/** One dictionary entry from OpenCidian (`entries.jsonl`). */
data class DictionaryEntry(
    val simp: String,
    val trad: String,
    val pinyin: String,
    val pinyinNum: String,
    val hanViet: List<HanVietReading>,
    val viMeanings: List<String>,
    val enMeanings: List<String>,
    val hsk2: Int?,
    val hsk3: Int?,
) {
    /** Hán Việt readings joined per character, e.g. "你 nễ · 好 hảo/hiếu". */
    val hanVietDisplay: String
        get() = hanViet.joinToString(" · ") { reading ->
            "${reading.char} ${reading.readings.joinToString("/")}"
        }
}

/** One character record from OpenCidian (`chars.jsonl`), used when a character has no word entry. */
data class CharInfo(
    val char: String,
    val hanVietReadings: List<String>,
    val pinyinReadings: List<String>,
    val englishGloss: String?,
    val strokeCount: Int?,
    val radical: String?,
)

/** What a lookup returns: the best matching entry and the exact text that matched it. */
data class LookupResult(
    val entry: DictionaryEntry,
    val matchedText: String,
)

/**
 * Offline lookup over the vendored OpenCidian dataset
 * (`app/src/main/assets/opencidian/`, release `data-2026-11-10-dc2df3f`,
 * CC BY-SA 4.0 — see `assets/opencidian/README.md`).
 *
 * Lazy by design: nothing is read at app startup. On the first lookup the
 * 12 MB `entries.jsonl.gz` is decompressed once into the app cache directory
 * and indexed by byte offset, so a lookup reads exactly one line instead of
 * keeping all 125,397 entries in memory. The index maps both the simplified
 * and the traditional form to the same line. `chars.jsonl.gz` (14,534
 * characters) is only parsed if a looked-up character has no word entry.
 *
 * A long-press in GeckoView selects one word (Chinese has no spaces, so the
 * selection is usually a single character or a short run). Lookup therefore
 * tries the whole selection first, then the longest prefix, so a selection
 * that spans a word boundary still finds the word at its start.
 */
class OpenCidianDictionary(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val indexLock = Mutex()

    private var entriesFile: File? = null
    private var entriesIndex: Map<String, Long>? = null
    private var charsIndex: Map<String, CharInfo>? = null

    /**
     * Looks [rawText] up. Returns null when there is no Chinese in the text or
     * when nothing in the dataset matches it.
     */
    suspend fun lookup(rawText: String): LookupResult? = withContext(Dispatchers.IO) {
        val text = rawText.trim()
        if (text.isEmpty() || !containsChinese(text)) return@withContext null

        ensureEntriesIndex()

        // Whole selection first, then longest-prefix: a selection that runs
        // past a word boundary still finds the word at its start.
        val maxLen = minOf(text.length, MAX_WORD_LENGTH)
        for (len in maxLen downTo 1) {
            val candidate = text.substring(0, len)
            val offset = entriesIndex?.get(candidate) ?: continue
            val entry = readEntryAt(offset) ?: continue
            return@withContext LookupResult(entry, candidate)
        }

        // Single-character fallback from the character table.
        if (text.length == 1) {
            ensureCharsIndex()
            val info = charsIndex?.get(text) ?: return@withContext null
            return@withContext LookupResult(info.toEntry(), text)
        }

        null
    }

    /** Whether [text] contains at least one CJK character. */
    fun containsChinese(text: String): Boolean = text.any { it.isCjk() }

    private fun Char.isCjk(): Boolean =
        this in '\u4E00'..'\u9FFF' || // CJK Unified Ideographs
            this in '\u3400'..'\u4DBF' || // CJK Extension A
            this in '\uF900'..'\uFAFF' // CJK Compatibility Ideographs

    /**
     * Decompresses `entries.jsonl.gz` into the cache directory (once per
     * dataset version) and builds the simplified/traditional → byte-offset
     * index by scanning the decompressed file. The scan only extracts the
     * `simp`/`trad` fields with plain string search instead of parsing JSON,
     * so indexing the 62 MB file stays around a second.
     */
    private suspend fun ensureEntriesIndex() {
        if (entriesIndex != null) return
        indexLock.withLock {
            if (entriesIndex != null) return
            val dir = File(appContext.cacheDir, "opencidian").apply { mkdirs() }
            val versionFile = File(dir, "version.txt")
            val entries = File(dir, "entries.jsonl")
            if (!entries.exists() || versionFile.readTextOrNull() != DATASET_VERSION) {
                Log.i(TAG, "Decompressing OpenCidian entries.jsonl.gz ($DATASET_VERSION)")
                appContext.assets.open(ENTRIES_ASSET).use { input ->
                    GZIPInputStream(input).use { gzip ->
                        entries.outputStream().use { output -> gzip.copyTo(output) }
                    }
                }
                versionFile.writeText(DATASET_VERSION)
            }
            val index = HashMap<String, Long>(INDEX_CAPACITY)
            // Buffered sequential scan: read the file in chunks, track each
            // line's start offset, and extract only simp/trad per line.
            entries.inputStream().buffered(BUFFER_SIZE).use { input ->
                val lineBuffer = ByteArrayOutputStream()
                var offset = 0L
                var lineStart = 0L
                var byte = input.read()
                while (byte != -1) {
                    if (byte == '\n'.code) {
                        indexLine(lineBuffer, lineStart, index)
                        lineBuffer.reset()
                        lineStart = offset + 1
                    } else {
                        lineBuffer.write(byte)
                    }
                    offset++
                    byte = input.read()
                }
                if (lineBuffer.size() > 0) {
                    indexLine(lineBuffer, lineStart, index)
                }
            }
            entriesFile = entries
            entriesIndex = index
            Log.i(TAG, "OpenCidian index ready: ${index.size} keys")
        }
    }

    /** Parses `chars.jsonl.gz` fully into memory (14,534 small records). */
    private suspend fun ensureCharsIndex() {
        if (charsIndex != null) return
        indexLock.withLock {
            if (charsIndex != null) return
            val map = HashMap<String, CharInfo>()
            appContext.assets.open(CHARS_ASSET).use { input ->
                GZIPInputStream(input).bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        if (line.isBlank()) return@forEach
                        runCatching { JSONObject(line).toCharInfo() }
                            .onSuccess { info -> map[info.char] = info }
                    }
                }
            }
            charsIndex = map
        }
    }

    private fun indexLine(
        lineBuffer: ByteArrayOutputStream,
        lineStart: Long,
        index: MutableMap<String, Long>,
    ) {
        val line = lineBuffer.toString(Charsets.UTF_8.name())
        val simp = line.jsonStringField("simp")
        val trad = line.jsonStringField("trad")
        if (simp != null) index.putIfAbsent(simp, lineStart)
        if (trad != null && trad != simp) index.putIfAbsent(trad, lineStart)
    }

    private fun readEntryAt(offset: Long): DictionaryEntry? {
        val file = entriesFile ?: return null
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val line = raf.readUtf8LineAt(offset) ?: return null
                JSONObject(line).toDictionaryEntry()
            }
        }.onFailure { Log.w(TAG, "Failed to read entry at $offset", it) }.getOrNull()
    }

    /** Reads one UTF-8 line starting at [offset]; null at end of file. */
    private fun RandomAccessFile.readUtf8LineAt(offset: Long): String? {
        if (offset >= length()) return null
        seek(offset)
        val out = ByteArrayOutputStream()
        var byte = read()
        while (byte != -1 && byte != '\n'.code) {
            out.write(byte)
            byte = read()
        }
        if (out.size() == 0 && byte == -1) return null
        return out.toString(Charsets.UTF_8.name())
    }

    /**
     * Extracts a top-level `"field":"value"` string without parsing JSON.
     * Safe here because `simp`/`trad` hold plain CJK text (no `"` or `\`).
     */
    private fun String.jsonStringField(field: String): String? {
        val key = "\"$field\":\""
        val start = indexOf(key)
        if (start == -1) return null
        val valueStart = start + key.length
        val end = indexOf('"', valueStart)
        if (end == -1) return null
        return substring(valueStart, end)
    }

    private fun File.readTextOrNull(): String? = runCatching { readText() }.getOrNull()

    private fun JSONObject.toDictionaryEntry(): DictionaryEntry {
        val hanViet = ArrayList<HanVietReading>()
        optJSONArray("hanviet")?.let { array ->
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val readings = ArrayList<String>()
                item.optJSONArray("readings")?.let { readingsArray ->
                    for (j in 0 until readingsArray.length()) {
                        readings.add(readingsArray.optString(j))
                    }
                }
                hanViet.add(HanVietReading(item.optString("char"), readings))
            }
        }
        val hsk = optJSONObject("hsk")
        return DictionaryEntry(
            simp = optString("simp"),
            trad = optString("trad"),
            pinyin = optString("pinyin"),
            pinyinNum = optString("pinyinNum"),
            hanViet = hanViet,
            viMeanings = optJSONObject("vi")?.stringList("senses").orEmpty(),
            enMeanings = optJSONObject("en")?.stringList("senses").orEmpty(),
            hsk2 = hsk?.optIntOrNull("hsk2"),
            hsk3 = hsk?.optIntOrNull("hsk3"),
        )
    }

    private fun JSONObject.toCharInfo(): CharInfo {
        val hanViet = optJSONObject("hanviet")
        val pinyin = optJSONObject("pinyin")
        return CharInfo(
            char = optString("char"),
            hanVietReadings = hanViet?.stringList("readings").orEmpty(),
            pinyinReadings = pinyin?.stringList("readings").orEmpty(),
            englishGloss = optJSONObject("en")?.optString("text")?.takeIf { it.isNotEmpty() },
            strokeCount = optJSONObject("strokes")?.optIntOrNull("count"),
            radical = optJSONObject("radical")?.optString("char")?.takeIf { it.isNotEmpty() },
        )
    }

    private fun JSONObject.stringList(field: String): List<String> {
        val result = ArrayList<String>()
        optJSONArray(field)?.let { array ->
            for (i in 0 until array.length()) {
                result.add(array.optString(i))
            }
        }
        return result
    }

    private fun JSONObject.optIntOrNull(field: String): Int? =
        if (has(field) && !isNull(field)) optInt(field) else null

    private fun CharInfo.toEntry(): DictionaryEntry =
        DictionaryEntry(
            simp = char,
            trad = char,
            pinyin = pinyinReadings.joinToString(" / "),
            pinyinNum = "",
            hanViet = if (hanVietReadings.isEmpty()) {
                emptyList()
            } else {
                listOf(HanVietReading(char, hanVietReadings))
            },
            viMeanings = emptyList(),
            enMeanings = listOfNotNull(englishGloss),
            hsk2 = null,
            hsk3 = null,
        )

    companion object {
        private const val TAG = "OpenCidianDictionary"

        /** Pinned dataset version — keep in sync with `assets/opencidian/README.md`. */
        const val DATASET_VERSION = "2026-11-10+dc2df3f"

        private const val ENTRIES_ASSET = "opencidian/entries.jsonl.gz"
        private const val CHARS_ASSET = "opencidian/chars.jsonl.gz"

        /** Longest word the prefix search tries; CC-CEDICT words past this are vanishingly rare. */
        private const val MAX_WORD_LENGTH = 8

        /** 125,397 entries × (simplified + traditional) keys. */
        private const val INDEX_CAPACITY = 260_000

        /** Chunk size for the sequential index scan. */
        private const val BUFFER_SIZE = 65_536
    }
}
