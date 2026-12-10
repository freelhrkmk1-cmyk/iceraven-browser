/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.novel

/** One chapter found by the content script's scan. */
data class NovelChapterInfo(
    /** Chapter title as shown on the site (e.g. "第123章 …"). */
    val title: String,
    /** Absolute http(s) URL of the chapter page. */
    val url: String,
)

/** What the user asked to download. */
sealed interface NovelDownloadScope {
    /** All chapters found by the scan, in site order. */
    data object All : NovelDownloadScope

    /** Chapters [from]..[to], 1-based, inclusive, in site order. */
    data class Range(val from: Int, val to: Int) : NovelDownloadScope

    /** Only the chapter of the page the user is currently viewing. */
    data object Current : NovelDownloadScope
}

/** Progress / result state of one novel download job, observed by the dialog. */
sealed interface NovelDownloadState {
    /** Nothing started yet. */
    data object Idle : NovelDownloadState

    /** The YX Bridge extension is being installed. */
    data object Installing : NovelDownloadState

    /** Waiting for the content script to return the chapter list.
     * [page]/[totalPages] are 0 until a long JS-paginated scan reports real
     * progress ("Đang quét trang 12/62…"); a plain scan stays at 0/0. */
    data class Scanning(val page: Int = 0, val totalPages: Int = 0) : NovelDownloadState

    /** Scan finished: the dialog can offer All / Range / Current. */
    data class ScanReady(
        val novelTitle: String,
        val chapters: List<NovelChapterInfo>,
    ) : NovelDownloadState

    /** Fetching chapter [done] of [total] through the content script. */
    data class Fetching(val done: Int, val total: Int) : NovelDownloadState

    /** All chapters fetched; the WorkManager job is assembling the TXT file. */
    data object Assembling : NovelDownloadState

    /** TXT file written to Downloads and verified present and non-empty. */
    data class Done(
        val fileName: String,
        val missingChapters: Int,
        /** Verified size in bytes of the saved file (0 when unknown). */
        val fileSizeBytes: Long = 0,
    ) : NovelDownloadState

    /** The job failed. [message] is already user-facing (Vietnamese). */
    data class Error(val message: String) : NovelDownloadState
}

/**
 * Manifest written by [NovelDownloadController] to the job's cache dir and read by
 * [NovelDownloadWorker]. Kept as plain org.json (no new dependency) — the fields below
 * are the whole contract between the two.
 */
data class NovelJobManifest(
    val jobId: String,
    val novelTitle: String,
    val sourceUrl: String,
    val fileName: String,
    /** Chapter files, in reading order: (chapter title, file name inside the job dir). */
    val chapters: List<Pair<String, String>>,
    /** Chapters that could not be fetched: (chapter title, reason code from the bridge). */
    val missing: List<Pair<String, String>>,
)

/**
 * Job file written by [NovelDownloadController] BEFORE fetching starts and read by
 * [NovelFetchWorker]. It is the whole contract between the dialog and the background
 * job: the novel, the chapters to fetch (in site order, for the scope the user
 * picked), and the output file name.
 *
 * Resume: the worker writes one chapter file per fetched chapter
 * (`chapters/<index>.txt`, `%04d.txt`, written atomically via temp + rename) and
 * never deletes them until the assembly worker finishes. A chapter file therefore
 * means "this chapter is done": if the worker is killed and re-enqueued — same
 * job id, same manifest — it skips every chapter whose file already exists and
 * only fetches the rest. A failed chapter leaves no file, so it is re-attempted
 * on resume (and recorded as missing again if it still fails). No separate
 * progress file is needed: the job dir IS the progress.
 *
 * The file lives in the job dir (`cacheDir/novel/<jobId>/job-manifest.json`).
 * The final `manifest.json` (read by [NovelDownloadWorker]) is written by the
 * fetch worker only after every chapter has either been fetched or recorded
 * as missing.
 */
data class NovelFetchJob(
    val jobId: String,
    val novelTitle: String,
    val sourceUrl: String,
    val fileName: String,
    /** Chapters to fetch, in site order: (chapter title, chapter URL). */
    val chapters: List<NovelChapterInfo>,
) {
    fun toJson(): org.json.JSONObject {
        return org.json.JSONObject()
            .put("jobId", jobId)
            .put("title", novelTitle)
            .put("sourceUrl", sourceUrl)
            .put("fileName", fileName)
            .put(
                "chapters",
                org.json.JSONArray().apply {
                    chapters.forEach { chapter ->
                        put(
                            org.json.JSONObject()
                                .put("title", chapter.title)
                                .put("url", chapter.url),
                        )
                    }
                },
            )
    }

    companion object {
        fun fromJson(json: org.json.JSONObject): NovelFetchJob? {
            return try {
                val chapters = ArrayList<NovelChapterInfo>()
                json.optJSONArray("chapters")?.let { array ->
                    for (i in 0 until array.length()) {
                        val item = array.optJSONObject(i) ?: continue
                        val url = item.optString("url", "")
                        if (url.isNotEmpty()) {
                            chapters.add(
                                NovelChapterInfo(
                                    title = item.optString("title", ""),
                                    url = url,
                                ),
                            )
                        }
                    }
                }
                NovelFetchJob(
                    jobId = json.optString("jobId", ""),
                    novelTitle = json.optString("title", ""),
                    sourceUrl = json.optString("sourceUrl", ""),
                    fileName = json.optString("fileName", ""),
                    chapters = chapters,
                ).takeIf { it.jobId.isNotEmpty() && it.fileName.isNotEmpty() }
            } catch (e: Exception) {
                null
            }
        }
    }
}
