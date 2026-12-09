/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.downloads2

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import mozilla.components.support.base.log.logger.Logger

/**
 * Multi-threaded segmented HTTP downloader (IDM-style).
 *
 * Splits the file into [SEGMENT_COUNT] ranges downloaded in parallel with HTTP
 * `Range` requests (4 segments under 100 MB, 8 above). Each finished segment is
 * recorded in `segments.json` inside [jobDir] before the next one starts, so a
 * paused / cancelled job resumes exactly where it stopped: re-running the
 * download skips finished segments and re-downloads only the missing ones.
 *
 * Servers without `Accept-Ranges: bytes` (or without a known length) fall back to
 * a single-stream download that still resumes from the partial file when the
 * server honours `Range`.
 *
 * Returns the merged file on success, or null on failure (partial segments are
 * kept in [jobDir] for a later resume; callers must not delete the job dir on
 * pause/cancel). Throws [CancellationException] when the caller's coroutine is
 * cancelled — partial segments are still kept.
 */
class SegmentedDownloader(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .build(),
) {
    private val logger = Logger("yx-media-segments")

    /**
     * Downloads [url] into [targetFile] (inside [jobDir]'s parent — the file itself
     * may live anywhere; segment parts + state live in [jobDir]).
     * [onProgress] gets (downloadedBytes, totalBytes) with totalBytes = -1 when unknown.
     */
    suspend fun download(
        url: String,
        targetFile: File,
        jobDir: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): File? = withContext(Dispatchers.IO) {
        jobDir.mkdirs()
        val probe = probeLength(url)
        val total = probe.first
        val supportsRanges = probe.second
        if (total > 0 && supportsRanges) {
            downloadSegmented(url, targetFile, jobDir, total, onProgress)
        } else {
            downloadSingleStream(url, targetFile, jobDir, total, onProgress)
        }
    }

    /** HEAD (falling back to a 1-byte Range GET) → (contentLength, acceptsRanges). */
    private fun probeLength(url: String): Pair<Long, Boolean> {
        // HEAD first: cheap and enough for most CDNs.
        try {
            client.newCall(Request.Builder().url(url).head().build()).execute().use { response ->
                if (response.isSuccessful) {
                    val length = response.header("Content-Length")?.toLongOrNull() ?: -1L
                    val ranges = response.header("Accept-Ranges")?.equals("bytes", ignoreCase = true) == true
                    if (length > 0) {
                        return length to ranges
                    }
                }
            }
        } catch (e: Exception) {
            logger.debug("HEAD probe failed for $url, trying Range probe", e)
        }
        // Range probe: also confirms the server really honours Range.
        return try {
            client.newCall(
                Request.Builder().url(url).header("Range", "bytes=0-0").build(),
            ).execute().use { response ->
                if (response.code == 206) {
                    val total = response.header("Content-Range")
                        ?.substringAfterLast("/")
                        ?.toLongOrNull() ?: -1L
                    total to true
                } else {
                    val length = response.header("Content-Length")?.toLongOrNull() ?: -1L
                    length to false
                }
            }
        } catch (e: Exception) {
            logger.debug("Range probe failed for $url", e)
            -1L to false
        }
    }

    private suspend fun downloadSegmented(
        url: String,
        targetFile: File,
        jobDir: File,
        total: Long,
        onProgress: (Long, Long) -> Unit,
    ): File? = coroutineScope {
        val segmentCount = if (total >= 100L * 1024 * 1024) 8 else 4
        val segmentSize = total / segmentCount
        val stateFile = File(jobDir, SEGMENTS_STATE_FILE)
        val done = readDoneSegments(stateFile).toMutableSet()
        val downloaded = AtomicLong(done.sumOf { segmentLength(it, segmentCount, segmentSize, total) })
        onProgress(downloaded.get(), total)

        val jobs = (0 until segmentCount).map { index ->
            async(Dispatchers.IO) {
                if (index in done) {
                    return@async true
                }
                val start = index * segmentSize
                val end = if (index == segmentCount - 1) total - 1 else (index + 1) * segmentSize - 1
                val partFile = File(jobDir, "$PART_PREFIX$index")
                val ok = downloadRange(url, start, end, partFile) { bytes ->
                    val now = downloaded.addAndGet(bytes)
                    onProgress(now, total)
                }
                if (ok) {
                    synchronized(done) {
                        done.add(index)
                        writeDoneSegments(stateFile, done)
                    }
                }
                ok
            }
        }
        val results = try {
            jobs.awaitAll()
        } catch (e: CancellationException) {
            jobs.forEach { it.cancel() }
            throw e
        }
        if (results.any { !it }) {
            logger.error("Segmented download failed for $url (segments done: ${done.size}/$segmentCount)")
            return@coroutineScope null
        }
        mergeParts(jobDir, segmentCount, targetFile)
    }

    /** Downloads bytes [start]..[end] (inclusive) into [partFile] (resumed if partial). */
    private suspend fun downloadRange(
        url: String,
        start: Long,
        end: Long,
        partFile: File,
        onBytes: (Long) -> Unit,
    ): Boolean {
        val already = if (partFile.exists()) partFile.length() else 0L
        val expected = end - start + 1
        if (already >= expected) {
            return true
        }
        val rangeStart = start + already
        val call = client.newCall(
            Request.Builder().url(url).header("Range", "bytes=$rangeStart-$end").build(),
        )
        // Pause/cancel must stop the blocking socket read promptly: cancelling the
        // call closes the connection, and the read loop checks isActive each chunk.
        coroutineContext.job.invokeOnCompletion { call.cancel() }
        return try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    logger.error("Range request failed: HTTP ${response.code} for $url")
                    return false
                }
                val body = response.body ?: return false
                // The server must honour the range; a 200 means it ignored Range.
                if (response.code == 200 && already > 0) {
                    logger.error("Server ignored Range for $url; refusing to append to partial segment")
                    return false
                }
                RandomAccessFile(partFile, "rw").use { out ->
                    out.seek(already)
                    body.byteStream().use { input ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            if (!coroutineContext.isActive) {
                                throw CancellationException("segment download cancelled")
                            }
                            out.write(buffer, 0, read)
                            onBytes(read.toLong())
                        }
                    }
                }
                partFile.length() >= expected
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (!coroutineContext.isActive) {
                throw CancellationException("segment download cancelled")
            }
            logger.error("Segment download failed for $url ($rangeStart-$end)", e)
            false
        }
    }

    private suspend fun downloadSingleStream(
        url: String,
        targetFile: File,
        jobDir: File,
        total: Long,
        onProgress: (Long, Long) -> Unit,
    ): File? {
        val partFile = File(jobDir, SINGLE_PART_FILE)
        val already = if (partFile.exists()) partFile.length() else 0L
        if (total > 0 && already >= total) {
            return mergeSinglePart(partFile, targetFile)
        }
        val requestBuilder = Request.Builder().url(url)
        if (already > 0) {
            requestBuilder.header("Range", "bytes=$already-")
        }
        val call = client.newCall(requestBuilder.build())
        coroutineContext.job.invokeOnCompletion { call.cancel() }
        return try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    logger.error("Download failed: HTTP ${response.code} for $url")
                    return null
                }
                val body = response.body ?: return null
                // Server ignored Range: restart from scratch rather than corrupting the file.
                val resume = response.code == 206 || already == 0L
                var downloaded = if (resume) already else 0L
                FileOutputStream(partFile, resume).use { out ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            if (!coroutineContext.isActive) {
                                throw CancellationException("download cancelled")
                            }
                            out.write(buffer, 0, read)
                            downloaded += read
                            onProgress(downloaded, total)
                        }
                    }
                }
                mergeSinglePart(partFile, targetFile)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (!coroutineContext.isActive) {
                throw CancellationException("download cancelled")
            }
            logger.error("Single-stream download failed for $url", e)
            null
        }
    }

    private fun mergeSinglePart(partFile: File, targetFile: File): File? {
        return try {
            partFile.copyTo(targetFile, overwrite = true)
            partFile.delete()
            targetFile
        } catch (e: IOException) {
            logger.error("Failed to move downloaded file to $targetFile", e)
            null
        }
    }

    private fun mergeParts(jobDir: File, segmentCount: Int, targetFile: File): File? {
        return try {
            FileOutputStream(targetFile).use { out ->
                val buffer = ByteArray(BUFFER_SIZE)
                for (index in 0 until segmentCount) {
                    val part = File(jobDir, "$PART_PREFIX$index")
                    if (!part.exists()) {
                        logger.error("Missing segment part $index while merging")
                        return null
                    }
                    part.inputStream().use { input ->
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            out.write(buffer, 0, read)
                        }
                    }
                    part.delete()
                }
            }
            File(jobDir, SEGMENTS_STATE_FILE).delete()
            targetFile
        } catch (e: IOException) {
            logger.error("Failed to merge segments into $targetFile", e)
            null
        }
    }

    private fun segmentLength(index: Int, count: Int, segmentSize: Long, total: Long): Long =
        if (index == count - 1) total - index * segmentSize else segmentSize

    private fun readDoneSegments(stateFile: File): Set<Int> {
        return try {
            if (!stateFile.exists()) {
                return emptySet()
            }
            val json = JSONObject(stateFile.readText(Charsets.UTF_8))
            val array = json.optJSONArray("done") ?: return emptySet()
            (0 until array.length()).map { array.optInt(it) }.toSet()
        } catch (e: Exception) {
            emptySet()
        }
    }

    private fun writeDoneSegments(stateFile: File, done: Set<Int>) {
        try {
            val tmp = File(stateFile.parentFile, "${stateFile.name}.tmp")
            tmp.writeText(
                JSONObject().putStringList("done", done.sorted().map { it.toString() }).toString(),
                Charsets.UTF_8,
            )
            tmp.renameTo(stateFile)
        } catch (e: Exception) {
            logger.error("Failed to persist segment state", e)
        }
    }

    companion object {
        private const val SEGMENTS_STATE_FILE = "segments.json"
        private const val PART_PREFIX = "part-"
        private const val SINGLE_PART_FILE = "part-single"
        private const val BUFFER_SIZE = 64 * 1024
    }
}
