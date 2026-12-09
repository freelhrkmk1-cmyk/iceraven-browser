/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.downloads2

import org.json.JSONArray
import org.json.JSONObject

/** Kind of media found by the `yx.scanMedia` bridge scan. */
enum class MediaKind {
    /** A `<video>` element (or one of its `<source>` children). */
    VIDEO,

    /** An `<audio>` element (or one of its `<source>` children). */
    AUDIO,

    /** A plain link to a media file (`.mp4`, `.mp3`, …). */
    FILE,

    /** A link to an HLS (`.m3u8`) or DASH (`.mpd`) manifest. */
    MANIFEST,
}

/** One downloadable media item found on a page by the content script. */
data class DetectedMedia(
    val kind: MediaKind,
    /** Absolute URL of the media. May be a `blob:` URL (see [isBlob]). */
    val url: String,
    /** Title from the element / link text, may be empty. */
    val title: String,
    /** MIME type guessed from the file extension, or null. */
    val mimeType: String?,
    /** `true` when [url] is a `blob:` URL that cannot be downloaded directly. */
    val isBlob: Boolean,
    /** Duration in seconds when the page element reported one. */
    val durationSeconds: Long?,
)

/** One downloadable format / quality offered to the user in the picker. */
data class MediaFormatOption(
    /** Stable id for the option (used in the job manifest). */
    val id: String,
    /** User-facing label, e.g. "360p (mp4) — khuyên dùng" or "Chỉ âm thanh". */
    val label: String,
    /** Video height in pixels, 0 for audio-only. */
    val height: Int,
    /** Video width in pixels, 0 for audio-only. */
    val width: Int,
    /** Container extension (`mp4`, `webm`, `mp3`, …). */
    val ext: String,
    /** True when this option has no video track. */
    val isAudioOnly: Boolean,
    /** File size in bytes when known, null otherwise. */
    val fileSize: Long?,
    /** Direct http(s) URL for the segmented downloader, null when yt-dlp is needed. */
    val directUrl: String?,
    /** yt-dlp `-f` format selector (e.g. `18`, `137+bestaudio`), null for direct downloads. */
    val ytDlpFormatId: String?,
    /** True when this format is the recommended (lightest clear) choice. */
    val recommended: Boolean,
)

/** How the worker downloads the chosen format. */
enum class MediaDownloadSource {
    /** Plain http(s) file: multi-segment Range download. */
    DIRECT,

    /** Hard link (YouTube / TikTok / Facebook / blob / manifest): yt-dlp. */
    YTDLP,
}

/**
 * Manifest written by [MediaCaptureController] to the job's cache dir and read by
 * [MediaDownloadWorker]. Kept as plain org.json (no new dependency) — the fields below
 * are the whole contract between the two.
 */
data class MediaDownloadJob(
    val jobId: String,
    val pageUrl: String,
    val mediaUrl: String,
    val title: String,
    val fileName: String,
    val source: MediaDownloadSource,
    /** yt-dlp `-f` selector; only set when [source] is [MediaDownloadSource.YTDLP]. */
    val ytDlpFormatId: String?,
    /** Container extension the worker should aim for (`mp4`, `mp3`, …). */
    val ext: String,
    /** When true and the downloaded video is taller than 360p, convert it to 360p H.265. */
    val convertTo360p: Boolean,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("jobId", jobId)
            .put("pageUrl", pageUrl)
            .put("mediaUrl", mediaUrl)
            .put("title", title)
            .put("fileName", fileName)
            .put("source", source.name)
            .put("ytDlpFormatId", ytDlpFormatId ?: JSONObject.NULL)
            .put("ext", ext)
            .put("convertTo360p", convertTo360p)

    companion object {
        fun fromJson(json: JSONObject): MediaDownloadJob? {
            return try {
                MediaDownloadJob(
                    jobId = json.getString("jobId"),
                    pageUrl = json.optString("pageUrl", ""),
                    mediaUrl = json.getString("mediaUrl"),
                    title = json.optString("title", ""),
                    fileName = json.getString("fileName"),
                    source = MediaDownloadSource.valueOf(json.getString("source")),
                    ytDlpFormatId = json.optString("ytDlpFormatId", "").ifEmpty { null },
                    ext = json.optString("ext", "mp4"),
                    convertTo360p = json.optBoolean("convertTo360p", true),
                )
            } catch (e: Exception) {
                null
            }
        }
    }
}

/** Progress / result state of one media download job, observed by the dialog. */
sealed interface MediaDownloadState {
    /** Nothing started yet. */
    data object Idle : MediaDownloadState

    /** The YX Bridge extension is being installed. */
    data object Installing : MediaDownloadState

    /** Waiting for the content script to return the media list. */
    data object Scanning : MediaDownloadState

    /** Scan finished: the dialog lists the media found on the page. */
    data class ScanReady(
        val pageTitle: String,
        val media: List<DetectedMedia>,
    ) : MediaDownloadState

    /** Waiting for the format list (yt-dlp extraction for hard links). */
    data class LoadingFormats(val media: DetectedMedia) : MediaDownloadState

    /** Formats ready: the dialog shows the quality picker. */
    data class FormatsReady(
        val media: DetectedMedia,
        val formats: List<MediaFormatOption>,
    ) : MediaDownloadState

    /** Downloading: [progressPermille] is 0..1000, byte counts are -1 when unknown. */
    data class Downloading(
        val progressPermille: Int,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : MediaDownloadState

    /** Download paused by the user; partial data is kept for resume. */
    data class Paused(
        val progressPermille: Int,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : MediaDownloadState

    /** The worker is converting the file (720p → 360p H.265) or publishing it. */
    data object Finishing : MediaDownloadState

    /** File saved to Downloads. [converted] is false when the 720p→360p step was skipped/failed. */
    data class Done(
        val fileName: String,
        val converted: Boolean,
    ) : MediaDownloadState

    /** The job failed. [message] is already user-facing (Vietnamese). */
    data class Error(val message: String) : MediaDownloadState
}

/** Small JSON helpers shared by the controller and the worker (manifests, segment state). */
internal fun JSONObject.putStringList(key: String, values: List<String>): JSONObject {
    put(key, JSONArray().apply { values.forEach { put(it) } })
    return this
}
