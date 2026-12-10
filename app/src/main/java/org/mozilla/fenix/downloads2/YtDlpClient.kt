/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.downloads2

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.mapper.VideoFormat
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import mozilla.components.support.base.log.logger.Logger
import org.mozilla.fenix.R

/**
 * Thin wrapper around youtubedl-android (junkfood02 fork, `io.github.junkfood02
 * .youtubedl-android`, Maven Central — same `com.yausername.youtubedl_android` API as
 * the original yausername library, actively maintained, used by Seal / YTDLnis).
 *
 * yt-dlp is the MAIN path for hard links (YouTube / TikTok / Facebook): those pages
 * serve blob URLs + DASH/HLS, so plain HTTP cannot download them. It is also the
 * format extractor: `getInfo` returns every available format, from which the
 * quality picker is built.
 *
 * The bundled yt-dlp binary can update itself in-app without a new release:
 * [maybeUpdateYtDlp] pulls the latest STABLE build from GitHub (at most once a
 * week, best-effort — a failed update never blocks a download).
 *
 * All calls are blocking and must run on a background thread. [YoutubeDL] is a
 * process-wide singleton; [ensureInitialized] guards the one-time init.
 */
object YtDlpClient {
    private val logger = Logger("yx-media-ytdlp")

    private val initialized = AtomicBoolean(false)

    /** Process id of the yt-dlp download currently running, if any (for [cancelActive]). */
    @Volatile
    private var activeProcessId: String? = null

    private const val PREFS_NAME = "yx_media_downloads"
    private const val PREF_LAST_UPDATE_MS = "ytdlp_last_update_ms"
    private const val UPDATE_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000

    /**
     * Copies the bundled yt-dlp binary into place. Safe to call repeatedly.
     *
     * MUST NOT throw anything but [YtDlpException]: first-use init extracts the
     * bundled Python runtime, and anything it throws — a missing native binary,
     * a linkage problem under R8, a storage failure — used to escape as a raw
     * exception / Error and crash the app the first time the user tapped
     * "Lấy link". A failed init is a readable error, never a crash.
     *
     * Runs on a background thread (all callers invoke it from IO / worker
     * threads); init does heavy file I/O and must never run on the main thread.
     */
    fun ensureInitialized(context: Context) {
        if (initialized.get()) {
            return
        }
        synchronized(this) {
            if (initialized.get()) {
                return
            }
            try {
                YoutubeDL.getInstance().init(context.applicationContext)
            } catch (e: Throwable) {
                logger.error("yt-dlp init failed", e)
                throw YtDlpException(
                    context.getString(R.string.media_download_ytdlp_init_failed),
                )
            }
            initialized.set(true)
        }
    }

    /**
     * Updates the bundled yt-dlp binary to the latest STABLE release, at most once a
     * week. Best-effort: any failure is logged and ignored — the bundled binary keeps
     * working for most sites, and the next download retries the update.
     */
    fun maybeUpdateYtDlp(context: Context) {
        ensureInitialized(context)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastUpdate = prefs.getLong(PREF_LAST_UPDATE_MS, 0)
        if (System.currentTimeMillis() - lastUpdate < UPDATE_INTERVAL_MS) {
            return
        }
        try {
            val status = YoutubeDL.getInstance().updateYoutubeDL(
                context.applicationContext,
                YoutubeDL.UpdateChannel.STABLE,
            )
            logger.debug("yt-dlp update status: $status")
            prefs.edit().putLong(PREF_LAST_UPDATE_MS, System.currentTimeMillis()).apply()
        } catch (e: Throwable) {
            logger.error("yt-dlp in-app update failed (bundled binary still usable)", e)
        }
    }

    /**
     * Extracts the available formats for [extractUrl] (no download). Returns the picker
     * options, recommended (lightest clear) choice first.
     *
     * [extractUrl] is the URL yt-dlp extracts: a page URL on hosts it supports,
     * or a direct manifest / media URL found by the page scan. It must never be
     * a page URL on a host yt-dlp cannot extract — callers guard that.
     *
     * Throws [YtDlpException] when the site cannot be extracted (unsupported site,
     * login wall, or a YouTube JS challenge the bundled yt-dlp cannot solve — see the
     * known limitations in the Batch B report). The message is always a plain
     * Vietnamese sentence: yt-dlp's raw stderr ("WARNING: [generic] ... ERROR:
     * Unsupported URL: ...") used to be shown verbatim in the dialog.
     */
    fun getFormats(context: Context, extractUrl: String): List<MediaFormatOption> {
        // Every failure mode — init failure, extraction failure, JSON parse
        // failure, and any Error the library raises — becomes a YtDlpException
        // with a readable message. Nothing here may crash the app: this runs
        // from the download dialog's "Lấy link" path.
        try {
            ensureInitialized(context)
            maybeUpdateYtDlp(context)
            val request = YoutubeDLRequest(extractUrl).apply {
                addOption("--no-playlist")
                addOption("--no-update")
            }
            val info = YoutubeDL.getInstance().getInfo(request)
            val formats = info.formats ?: emptyList()
            if (formats.isEmpty()) {
                throw YtDlpException("Link này không có định dạng tải được.")
            }
            return buildOptions(formats, info.title)
        } catch (e: YtDlpException) {
            throw e
        } catch (e: Throwable) {
            logger.error("yt-dlp getFormats failed for $extractUrl", e)
            val raw = e.message ?: ""
            throw YtDlpException(
                if (raw.contains("Unsupported URL") || raw.contains("ERROR:") || raw.contains("WARNING:")) {
                    context.getString(R.string.media_download_ytdlp_failed)
                } else {
                    context.getString(R.string.media_download_no_formats)
                },
            )
        }
    }

    /**
     * Downloads [extractUrl] with the yt-dlp format selector [formatSelector] into
     * [outputDir] as [outputName] (extension is decided by yt-dlp + ffmpeg merge).
     * Calls [onProgress] with 0..1000 permille. Returns the downloaded file, or null
     * when yt-dlp exited non-zero. Supports resume: yt-dlp `--continue` reuses the
     * `.part` file left by a paused / cancelled run in the same [outputDir].
     *
     * Merging separate video+audio streams is done by yt-dlp's bundled ffmpeg as a
     * remux (no re-encode) via `--merge-output-format mp4`.
     */
    fun download(
        context: Context,
        extractUrl: String,
        formatSelector: String,
        outputDir: File,
        outputName: String,
        onProgress: (permille: Int) -> Unit,
    ): File? {
        ensureInitialized(context)
        outputDir.mkdirs()
        val processId = UUID.randomUUID().toString()
        activeProcessId = processId
        return try {
            val request = YoutubeDLRequest(extractUrl).apply {
                addOption("-f", formatSelector)
                addOption("--merge-output-format", "mp4")
                addOption("--no-playlist")
                addOption("--no-update")
                addOption("--continue")
                addOption("-o", File(outputDir, "$outputName.%(ext)s").absolutePath)
            }
            val response = YoutubeDL.getInstance().execute(
                request,
                processId = processId,
                callback = { progress, _, _ ->
                    onProgress(progress.coerceIn(0f, 100f).toInt() * 10)
                },
            )
            if (response.exitCode != 0) {
                logger.error("yt-dlp failed (exit ${response.exitCode}): ${response.err.take(500)}")
                return null
            }
            // yt-dlp names the file <outputName>.<ext>; find it (merge may change ext).
            outputDir.listFiles()
                ?.filter { it.isFile && it.name.startsWith("$outputName.") && !it.name.endsWith(".part") }
                ?.maxByOrNull { it.lastModified() }
        } catch (e: Throwable) {
            logger.error("yt-dlp download failed for $extractUrl", e)
            null
        } finally {
            if (activeProcessId == processId) {
                activeProcessId = null
            }
        }
    }

    /** Kills the yt-dlp process of the currently running download, if any (pause/cancel). */
    fun cancelActive() {
        val processId = activeProcessId ?: return
        try {
            YoutubeDL.getInstance().destroyProcessById(processId)
        } catch (e: Throwable) {
            logger.error("Failed to destroy yt-dlp process $processId", e)
        }
    }

    /**
     * Turns raw yt-dlp formats into picker options.
     *
     * Rules (YX spec): always prefer a light clear 360p; if only 720p exists, the
     * 720p option is offered and the worker auto-converts it to 360p afterwards.
     * Combined (audio+video) formats are offered as-is; video-only formats are
     * offered as `<videoId>+bestaudio` (yt-dlp merges them with ffmpeg, remux);
     * the best audio-only format is offered as "Chỉ âm thanh".
     */
    internal fun buildOptions(formats: List<VideoFormat>, title: String?): List<MediaFormatOption> {
        val byHeight = LinkedHashMap<Int, MediaFormatOption>()

        fun isAudioOnly(f: VideoFormat) =
            (f.vcodec == null || f.vcodec == "none") && f.acodec != null && f.acodec != "none"

        fun isVideoOnly(f: VideoFormat) =
            f.vcodec != null && f.vcodec != "none" && (f.acodec == null || f.acodec == "none")

        fun isCombined(f: VideoFormat) =
            f.vcodec != null && f.vcodec != "none" && f.acodec != null && f.acodec != "none"

        // Best audio-only format (largest known size) for the audio-only option.
        // NOTE: VideoFormat.fileSize / fileSizeApproximate are non-null Long
        // (0 when unknown) — not `filesize` / `filesizeApprox`.
        val bestAudio = formats.filter { isAudioOnly(it) }
            .maxByOrNull { if (it.fileSize > 0) it.fileSize else it.fileSizeApproximate }

        formats.forEach { format ->
            val height = format.height
            if (height <= 0) {
                return@forEach
            }
            val ext = (format.ext ?: "mp4").lowercase()
            val size = if (format.fileSize > 0) format.fileSize else format.fileSizeApproximate
            when {
                isCombined(format) -> {
                    val option = MediaFormatOption(
                        id = "combined-$height",
                        label = labelFor(height, ext, size),
                        height = height,
                        width = format.width,
                        ext = ext,
                        isAudioOnly = false,
                        fileSize = size,
                        directUrl = null,
                        ytDlpFormatId = format.formatId ?: return@forEach,
                        recommended = false,
                    )
                    // Prefer mp4 over webm at the same height; keep the smaller file.
                    val existing = byHeight[height]
                    if (existing == null || (existing.ext != "mp4" && ext == "mp4")) {
                        byHeight[height] = option
                    }
                }
                isVideoOnly(format) -> {
                    val formatId = format.formatId ?: return@forEach
                    val option = MediaFormatOption(
                        id = "video-$height",
                        label = labelFor(height, ext, size) + " + âm thanh",
                        height = height,
                        width = format.width,
                        ext = "mp4",
                        isAudioOnly = false,
                        fileSize = size,
                        directUrl = null,
                        ytDlpFormatId = "$formatId+bestaudio",
                        recommended = false,
                    )
                    // A combined format at this height beats a video-only one.
                    byHeight.putIfAbsent(height, option)
                }
                else -> Unit
            }
        }

        val options = ArrayList(byHeight.values.sortedBy { it.height })
        // Recommended = 360p if present, else the smallest height >= 360 (720p is
        // offered and auto-converted to 360p by the worker), else the smallest.
        val recommendedHeight = options.firstOrNull { it.height == 360 }?.height
            ?: options.firstOrNull { it.height >= 360 }?.height
            ?: options.firstOrNull()?.height
        val marked = options.map { option ->
            val needsConvert = recommendedHeight != null && recommendedHeight > 360 && option.height == recommendedHeight
            option.copy(
                recommended = option.height == recommendedHeight,
                label = when {
                    option.height == 360 -> option.label + " — khuyên dùng"
                    needsConvert -> option.label + " — sẽ tự đổi xuống 360p"
                    else -> option.label
                },
            )
        }
        val result = ArrayList(marked.sortedByDescending { it.recommended })
        if (bestAudio != null) {
            result.add(
                MediaFormatOption(
                    id = "audio-only",
                    label = "Chỉ âm thanh (${(bestAudio.ext ?: "m4a")}, ${formatSize(if (bestAudio.fileSize > 0) bestAudio.fileSize else bestAudio.fileSizeApproximate)})",
                    height = 0,
                    width = 0,
                    ext = bestAudio.ext ?: "m4a",
                    isAudioOnly = true,
                    fileSize = if (bestAudio.fileSize > 0) bestAudio.fileSize else bestAudio.fileSizeApproximate,
                    directUrl = null,
                    ytDlpFormatId = bestAudio.formatId,
                    recommended = false,
                ),
            )
        }
        return result
    }

    private fun labelFor(height: Int, ext: String, size: Long?): String {
        val sizeText = formatSize(size)
        return if (sizeText.isEmpty()) "${height}p ($ext)" else "${height}p ($ext, $sizeText)"
    }

    internal fun formatSize(bytes: Long?): String {
        if (bytes == null || bytes <= 0) {
            return ""
        }
        return when {
            bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
            bytes >= 1024 -> "%d KB".format(bytes / 1024)
            else -> "$bytes B"
        }
    }
}

/** yt-dlp could not extract or download the link. [message] is user-facing. */
class YtDlpException(message: String) : Exception(message)
