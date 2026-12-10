/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.downloads2

import android.content.Context
import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mozilla.components.browser.state.selector.findTab
import mozilla.components.browser.state.store.BrowserStore
import mozilla.components.concept.engine.EngineSession
import mozilla.components.concept.engine.webextension.Port
import mozilla.components.concept.engine.webextension.WebExtensionRuntime
import mozilla.components.support.base.log.logger.Logger
import org.json.JSONObject
import org.mozilla.fenix.R
import org.mozilla.fenix.yxbridge.YxBridgeController
import org.mozilla.fenix.yxbridge.YxBridgeListener
import org.mozilla.fenix.yxbridge.YxContentMessageHandler

/**
 * Drives one media download for one tab.
 *
 * Created lazily by [MediaDownloadDialogFragment] — nothing here runs at app startup.
 *
 * Flow:
 * 1. [prepare] — installs the bridge (idempotent), registers the content handler for
 *    the tab's engine session, sends `yx.scanMedia`. The request is fanned out
 *    across the frame tree by the content script (the native side can only reach
 *    one frame's port — see YX_BRIDGE_PROTOCOL.md), and replies from every frame
 *    are gathered for a short window and merged (the top frame usually answers
 *    first with an empty list; the player iframe answers a moment later). If the
 *    port is not connected, or no reply comes back at all (stale/dead frame port),
 *    the tab is reloaded once and the scan is retried. [prepareDirect] skips the
 *    scan: the user long-pressed a media element (or tapped the floating download
 *    button), so its URL is already known.
 * 2. The user picks a media item, then [loadFormats] builds the quality picker:
 *    plain http(s) files get a single direct option; blob URLs, manifests and
 *    YouTube / TikTok / Facebook links go through yt-dlp `getInfo`.
 * 3. [startDownload] — writes a manifest and enqueues [MediaDownloadWorker], which
 *    downloads (segmented direct HTTP, or yt-dlp), converts 720p → 360p H.265 when
 *    asked, and publishes the file to Downloads via MediaStore.
 * 4. [pause] cancels the work but keeps partial data (segment state / yt-dlp
 *    `.part` files); [resume] re-enqueues the same job id and the worker resumes.
 *
 * @param context Application context (cache dir, WorkManager, strings).
 * @param engine Engine runtime the bridge extension is installed in.
 * @param store Browser store, used to resolve the tab and its engine session.
 * @param scope Coroutine scope tied to the dialog's lifetime; cancelling it cancels the job.
 */
class MediaCaptureController(
    private val context: Context,
    engine: WebExtensionRuntime,
    private val store: BrowserStore,
    private val scope: CoroutineScope,
) {
    private val logger = Logger("yx-media")

    private val bridge = YxBridgeController(engine)

    private val _state = MutableStateFlow<MediaDownloadState>(MediaDownloadState.Idle)
    /** Progress / result state, observed by the dialog. */
    val state: StateFlow<MediaDownloadState> = _state.asStateFlow()

    private var job: Job? = null
    private var tabId: String? = null
    private var pageUrl: String = ""
    private var pageTitle: String = ""
    private var currentJob: MediaDownloadJob? = null
    private var workRequestId: UUID? = null
    private var pausedByUser = false
    private var lastProgressPermille = 0
    private var lastDownloadedBytes = -1L
    private var lastTotalBytes = -1L

    // Media-scan collection: one scan request can be answered by SEVERAL frames
    // (top frame + every iframe — see the bridge fan-out in yx-bridge-content.js),
    // so replies are gathered for a short window and merged instead of taking
    // the first reply. Requests are strictly sequential: one collector at a time.
    private var pendingScan: ScanCollector? = null

    /**
     * Accumulates `yx.mediaResult` replies for one scan. Frames answer at
     * slightly different times, and the top frame (no video) usually answers
     * first with an empty list — taking the first reply would miss the video
     * in the player iframe. So the first reply only starts a short gather
     * window; when it elapses, the merged items win. An `yx.error` from one
     * frame never aborts the scan while other frames may still answer.
     */
    private inner class ScanCollector(
        val requestId: String,
        val deferred: CompletableDeferred<BridgeResult>,
    ) {
        val itemsByKey = LinkedHashMap<String, DetectedMedia>()
        var pageUrl: String = ""
        var pageTitle: String = ""
        var firstError: BridgeResult.Failure? = null
        var gatherStarted = false

        fun addResult(pageUrl: String, pageTitle: String, items: List<DetectedMedia>, isTop: Boolean) {
            items.forEach { item ->
                val key = "${item.kind}|${item.url}"
                if (!itemsByKey.containsKey(key) && itemsByKey.size < MAX_MERGED_ITEMS) {
                    itemsByKey[key] = item
                }
            }
            // The top frame's URL/title describe the page the user sees.
            if (isTop || this.pageUrl.isEmpty()) {
                if (pageUrl.isNotEmpty()) this.pageUrl = pageUrl
                if (pageTitle.isNotEmpty()) this.pageTitle = pageTitle
            }
        }

        /** Completes the scan: merged items win; an error only surfaces when no frame found media. */
        fun completeMerged() {
            if (pendingScan !== this) return
            // A blob: URL cannot leave the page: on a host yt-dlp cannot
            // extract (anything but YouTube / TikTok / Facebook / Instagram)
            // it is not a downloadable item — offering it only ends in
            // "no direct link" after the user picks it (hoathinh3d.si,
            // 2026-12-10). Drop those here so the scan honestly reports no
            // media (the dialog's empty state) instead of a dead item.
            // Blob items on hard hosts stay: yt-dlp extracts the page for them.
            // Image / tracking-pixel URLs are dropped too (see isJunkMediaUrl):
            // a .gif must never appear as a stream, whichever frame reported it.
            val downloadable = itemsByKey.values.filter { item ->
                !isJunkMediaUrl(item.url) && !(item.isBlob && !isHardHost(pageUrl))
            }
            // yanhh3d.you (2026-12-10): the merged list can hold BOTH the
            // top frame's bare `.m3u8` URL (dead — the CDN answers it with
            // the HTML player page, yt-dlp fails "Unsupported URL") and the
            // player iframe's good `...m3u8/stream` URL. The floating pill
            // goes straight to the good one, but the ⋮-menu dialog could
            // offer the dead bare one first. Drop a manifest URL when
            // another manifest URL in the same list is exactly that URL
            // plus a trailing path (X vs X + "/..."). Only manifest items
            // are considered, so direct .mp4 items are untouched. If the
            // dedupe would empty the list, keep the original list.
            val deduped = downloadable.filterNot { item ->
                item.kind == MediaKind.MANIFEST && downloadable.any { other ->
                    other !== item &&
                        other.kind == MediaKind.MANIFEST &&
                        other.url.length > item.url.length &&
                        other.url.startsWith(item.url) &&
                        other.url[item.url.length] == '/'
                }
            }
            val finalItems = if (deduped.isNotEmpty()) deduped else downloadable
            val result = if (finalItems.isNotEmpty() || firstError == null) {
                BridgeResult.ScanResult(pageUrl = pageUrl, pageTitle = pageTitle, items = finalItems)
            } else {
                firstError!!
            }
            deferred.complete(result)
        }
    }

    private val messageHandler = object : YxContentMessageHandler() {
        override fun onYxMessage(type: String, payload: JSONObject, port: Port) {
            val requestId = payload.optString("requestId", "")
            if (requestId.isEmpty()) {
                return
            }
            when (type) {
                "yx.mediaResult" -> {
                    val collector = pendingScan
                    if (collector == null || requestId != collector.requestId) {
                        return
                    }
                    collector.addResult(
                        pageUrl = payload.optString("pageUrl", ""),
                        pageTitle = payload.optString("pageTitle", ""),
                        items = parseMediaItems(payload),
                        isTop = payload.optBoolean("top", false),
                    )
                    startGatherTimerIfNeeded(collector)
                }
                "yx.error" -> {
                    val collector = pendingScan
                    if (collector == null || requestId != collector.requestId) {
                        return
                    }
                    // One frame failing must not kill the scan: other frames
                    // may still answer. Remember the first error; it only
                    // surfaces if no frame found any media at all.
                    if (collector.firstError == null) {
                        collector.firstError = BridgeResult.Failure(
                            code = payload.optString("code", "unknown"),
                            message = payload.optString("message", ""),
                        )
                    }
                    startGatherTimerIfNeeded(collector)
                }
                "yx.pong" -> {
                    // Liveness only; no pending request waits for it.
                }
            }
        }
    }

    /** Starts the gather window on the first scan reply; later replies only merge into it. */
    private fun startGatherTimerIfNeeded(collector: ScanCollector) {
        if (collector.gatherStarted) {
            return
        }
        collector.gatherStarted = true
        scope.launch {
            delay(GATHER_MS)
            collector.completeMerged()
        }
    }

    /** Parses `yx.mediaResult` items (shared: one frame's reply has the same shape as many). */
    private fun parseMediaItems(payload: JSONObject): List<DetectedMedia> {
        val items = ArrayList<DetectedMedia>()
        val array = payload.optJSONArray("items") ?: return items
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val url = item.optString("url", "")
            if (url.isEmpty()) {
                continue
            }
            val kind = when (item.optString("kind", "file")) {
                "video" -> MediaKind.VIDEO
                "audio" -> MediaKind.AUDIO
                "manifest" -> MediaKind.MANIFEST
                else -> MediaKind.FILE
            }
            items.add(
                DetectedMedia(
                    kind = kind,
                    url = url,
                    title = item.optString("title", ""),
                    mimeType = item.optString("mimeType", "").ifEmpty { null },
                    isBlob = item.optBoolean("isBlob", false),
                    durationSeconds = item.optLong("durationSeconds", -1L)
                        .takeIf { it >= 0 },
                ),
            )
        }
        return items
    }

    /**
     * Listens for this controller's bridge types through the shared router (see
     * [YxBridgeController.registerRoutedHandler]). Stored once so the exact same
     * instance can be removed again when the dialog's scope ends.
     */
    private val routerListener: YxBridgeListener = { type, payload, port ->
        messageHandler.onYxMessage(type, payload, port)
    }

    init {
        // The router holds listeners statically: drop ours when the dialog's
        // scope ends, or dead controllers (and their pending state) would be
        // retained for the rest of the process.
        scope.coroutineContext[Job]?.invokeOnCompletion {
            bridge.unregisterRoutedHandler(ROUTED_TYPES, routerListener)
        }
    }

    /** Starts the media scan for [tabId]'s page. Safe to call once per dialog. */
    fun prepare(tabId: String) {
        this.tabId = tabId
        job = scope.launch {
            _state.value = MediaDownloadState.Installing
            val tab = store.state.findTab(tabId)
            if (tab == null) {
                _state.value = MediaDownloadState.Error(context.getString(R.string.media_download_no_tab))
                return@launch
            }
            val session = tab.engineState.engineSession
            if (session == null || !tab.content.url.startsWith("http")) {
                _state.value = MediaDownloadState.Error(context.getString(R.string.media_download_not_http))
                return@launch
            }
            pageUrl = tab.content.url
            pageTitle = tab.content.title

            val installed = installBridge()
            if (!installed) {
                _state.value = MediaDownloadState.Error(
                    context.getString(R.string.media_download_status_error, "cầu nối trình duyệt"),
                )
                return@launch
            }
            bridge.registerRoutedHandler(session, ROUTED_TYPES, routerListener)

            _state.value = MediaDownloadState.Scanning
            var result = requestScanMedia(session)
            var reloadFailed = false
            if (result is BridgeResult.Failure &&
                (result.code == CODE_NO_PORT || result.code == CODE_TIMEOUT)
            ) {
                // The port was not connected, or the request went to a stale /
                // dead frame port and no reply ever came back (iframe-heavy
                // pages reload their frames often). Either way the content
                // script was not reachable: reload once so the script injects
                // fresh, then retry — exactly like the no-port case.
                // A tab that closed meanwhile leaves a dead session behind; a reload
                // there must not crash the scan.
                logger.debug("YX Bridge media scan failed (${result.code}), reloading tab once and retrying")
                runCatching { session.reload() }
                    .onFailure { logger.debug("Reload failed while retrying media scan", it) }
                if (waitForPort(session, RELOAD_WAIT_MS)) {
                    result = requestScanMedia(session)
                } else {
                    // The reload itself did not bring a port back: say so
                    // plainly instead of repeating the generic timeout line.
                    reloadFailed = true
                }
            }
            when (result) {
                is BridgeResult.ScanResult -> {
                    pageUrl = result.pageUrl.ifEmpty { pageUrl }
                    pageTitle = result.pageTitle.ifEmpty { pageTitle }
                    _state.value = MediaDownloadState.ScanReady(
                        pageTitle = pageTitle,
                        media = result.items,
                    )
                }
                is BridgeResult.Failure -> {
                    _state.value = MediaDownloadState.Error(
                        if (reloadFailed) {
                            context.getString(R.string.media_download_reload_failed)
                        } else {
                            mapErrorMessage(result)
                        },
                    )
                }
            }
        }
    }

    /**
     * Long-press entry point: the media URL is already known, so no bridge scan is
     * needed. [tabId] is used only to recover the page URL for yt-dlp fallback
     * (blob: URLs on YouTube / TikTok / Facebook).
     *
     * Exception: a `blob:` URL on any OTHER host cannot leave the page, and
     * yt-dlp cannot extract that host's page either (it fails with
     * "Unsupported URL") — so scan the page instead, letting the content
     * script recover the real manifest URL (see `findManifestUrlInPage` in
     * yx-bridge-content.js). The scan path reports a plain error when no
     * direct link exists, instead of a yt-dlp failure.
     */
    fun prepareDirect(tabId: String?, url: String, title: String) {
        this.tabId = tabId
        pageUrl = tabId?.let { store.state.findTab(it)?.content?.url } ?: ""
        if (url.startsWith("blob:") && !isHardHost(pageUrl) && tabId != null) {
            logger.debug("Blob media on non-hard host, scanning page for the real URL instead")
            prepare(tabId)
            return
        }
        val media = DetectedMedia(
            kind = kindForUrl(url),
            url = url,
            title = title,
            mimeType = mimeTypeFor(url),
            isBlob = url.startsWith("blob:"),
            durationSeconds = null,
        )
        loadFormats(media)
    }

    /** Shows a plain error in the dialog (used by the dialog's own guards). */
    fun showError(message: String) {
        _state.value = MediaDownloadState.Error(message)
    }

    /** Builds the quality picker for [media]: direct option, or yt-dlp formats. */
    fun loadFormats(media: DetectedMedia) {
        job = scope.launch {
            _state.value = MediaDownloadState.LoadingFormats(media)
            val formats = try {
                withContext(Dispatchers.IO) { formatsFor(media) }
            } catch (e: CancellationException) {
                // Cancelling the load (dialog closed) must propagate as
                // cancellation, not turn into an error state.
                throw e
            } catch (e: YtDlpException) {
                _state.value = MediaDownloadState.Error(e.message ?: context.getString(R.string.media_download_ytdlp_failed))
                return@launch
            } catch (e: Throwable) {
                // Anything the yt-dlp path throws — including Errors the library
                // can raise on first-use init (missing native binaries, linkage
                // problems under R8) — must surface as a readable error, never
                // crash the app. A failed extraction shows an error, never kills.
                logger.error("Failed to load formats for ${media.url}", e)
                _state.value = MediaDownloadState.Error(
                    context.getString(
                        R.string.media_download_status_error,
                        "lấy định dạng (${e.javaClass.simpleName})",
                    ),
                )
                return@launch
            }
            if (formats.isEmpty()) {
                _state.value = MediaDownloadState.Error(context.getString(R.string.media_download_no_formats))
                return@launch
            }
            _state.value = MediaDownloadState.FormatsReady(media = media, formats = formats)
        }
    }

    /** Enqueues the download worker for [media] + [format] and observes its progress. */
    fun startDownload(media: DetectedMedia, format: MediaFormatOption) {
        job = scope.launch {
            val jobId = UUID.randomUUID().toString()
            val jobDir = File(File(context.cacheDir, MediaDownloadWorker.JOB_DIR_NAME), jobId).apply { mkdirs() }
            val needsYtDlp = format.ytDlpFormatId != null
            val ext = format.ext.ifEmpty { "mp4" }
            val baseName = sanitizeFileName(media.title.ifEmpty { pageTitle }.ifEmpty { "video" })
            val fileName = "$baseName.$ext"
            val downloadJob = MediaDownloadJob(
                jobId = jobId,
                pageUrl = pageUrl,
                mediaUrl = format.directUrl ?: media.url,
                title = media.title.ifEmpty { pageTitle },
                fileName = fileName,
                source = if (needsYtDlp) MediaDownloadSource.YTDLP else MediaDownloadSource.DIRECT,
                ytDlpFormatId = format.ytDlpFormatId,
                ext = ext,
                convertTo360p = !format.isAudioOnly,
            )
            currentJob = downloadJob
            File(jobDir, MediaDownloadWorker.MANIFEST_FILE_NAME)
                .writeText(downloadJob.toJson().toString(), Charsets.UTF_8)

            enqueueAndObserve(downloadJob)
        }
    }

    /** Pauses the download: cancels the work, keeps partial data for [resume]. */
    fun pause() {
        pausedByUser = true
        // Cleanup must never throw into the dialog's click handler: a failing
        // WorkManager / yt-dlp cancel is logged, not fatal.
        runCatching { workRequestId?.let { WorkManager.getInstance(context).cancelWorkById(it) } }
            .onFailure { logger.error("Failed to cancel media download work", it) }
        runCatching { YtDlpClient.cancelActive() }
            .onFailure { logger.error("Failed to cancel active yt-dlp process", it) }
        val state = _state.value
        if (state is MediaDownloadState.Downloading) {
            _state.value = MediaDownloadState.Paused(
                progressPermille = state.progressPermille,
                downloadedBytes = state.downloadedBytes,
                totalBytes = state.totalBytes,
            )
        }
    }

    /** Resumes a paused download with the same job id (worker resumes partial data). */
    fun resume() {
        val downloadJob = currentJob ?: return
        pausedByUser = false
        job = scope.launch {
            enqueueAndObserve(downloadJob)
        }
    }

    /** Cancels the in-flight scan / format load / download and abandons the job. */
    fun cancel() {
        // Cleanup must never throw into the dialog's click handler.
        runCatching { job?.cancel() }.onFailure { logger.error("Failed to cancel media job", it) }
        runCatching { workRequestId?.let { WorkManager.getInstance(context).cancelWorkById(it) } }
            .onFailure { logger.error("Failed to cancel media download work", it) }
        runCatching { YtDlpClient.cancelActive() }
            .onFailure { logger.error("Failed to cancel active yt-dlp process", it) }
        runCatching {
            currentJob?.let { jobId ->
                File(File(context.cacheDir, MediaDownloadWorker.JOB_DIR_NAME), jobId.jobId).deleteRecursively()
            }
        }.onFailure { logger.error("Failed to delete abandoned media job dir", it) }
        _state.value = MediaDownloadState.Idle
    }

    private suspend fun enqueueAndObserve(downloadJob: MediaDownloadJob) {
        pausedByUser = false
        val workRequest = OneTimeWorkRequestBuilder<MediaDownloadWorker>()
            .setInputData(
                Data.Builder()
                    .putString(MediaDownloadWorker.KEY_JOB_ID, downloadJob.jobId)
                    .build(),
            )
            .addTag(WORK_TAG)
            .build()
        workRequestId = workRequest.id
        WorkManager.getInstance(context).enqueue(workRequest)
        _state.value = MediaDownloadState.Downloading(
            progressPermille = lastProgressPermille,
            downloadedBytes = lastDownloadedBytes,
            totalBytes = lastTotalBytes,
        )

        // Poll WorkInfo like the novel controller: progress comes from the worker's
        // setProgressAsync, the result from its output Data.
        val finished = withContext(Dispatchers.IO) {
            var info: WorkInfo?
            do {
                delay(WORK_POLL_MS)
                info = try {
                    WorkManager.getInstance(context).getWorkInfoById(workRequest.id).get()
                } catch (e: Exception) {
                    logger.error("Failed to query media download work info", e)
                    null
                }
                info?.let { updateProgressFrom(it) }
            } while (info != null && !info.state.isFinished)
            info
        }
        when {
            pausedByUser -> {
                _state.value = MediaDownloadState.Paused(
                    progressPermille = lastProgressPermille,
                    downloadedBytes = lastDownloadedBytes,
                    totalBytes = lastTotalBytes,
                )
            }
            finished?.state == WorkInfo.State.SUCCEEDED -> {
                val converted = finished.outputData.getBoolean(MediaDownloadWorker.OUTPUT_CONVERTED, false)
                _state.value = MediaDownloadState.Done(
                    fileName = downloadJob.fileName,
                    converted = converted,
                )
                lastProgressPermille = 0
                lastDownloadedBytes = -1L
                lastTotalBytes = -1L
            }
            finished?.state == WorkInfo.State.CANCELLED -> {
                // Cancelled without pause() — treat as paused so the user can resume.
                _state.value = MediaDownloadState.Paused(
                    progressPermille = lastProgressPermille,
                    downloadedBytes = lastDownloadedBytes,
                    totalBytes = lastTotalBytes,
                )
            }
            else -> {
                _state.value = MediaDownloadState.Error(
                    context.getString(R.string.media_download_status_error, "tải video"),
                )
            }
        }
    }

    private fun updateProgressFrom(info: WorkInfo) {
        val progress = info.progress
        lastProgressPermille = progress.getInt(MediaDownloadWorker.PROGRESS_PERMILLE, lastProgressPermille)
        lastDownloadedBytes = progress.getLong(MediaDownloadWorker.PROGRESS_DOWNLOADED, lastDownloadedBytes)
        lastTotalBytes = progress.getLong(MediaDownloadWorker.PROGRESS_TOTAL, lastTotalBytes)
        val state = _state.value
        if (state is MediaDownloadState.Downloading || state is MediaDownloadState.Paused) {
            _state.value = MediaDownloadState.Downloading(
                progressPermille = lastProgressPermille,
                downloadedBytes = lastDownloadedBytes,
                totalBytes = lastTotalBytes,
            )
        }
    }

    /**
     * Decides the download path for [media] and builds the picker options.
     *
     * Direct: plain http(s) file on an ordinary host. yt-dlp: blob: URLs, manifests,
     * and YouTube / TikTok / Facebook / Instagram links (blob + DASH/HLS there).
     */
    private fun formatsFor(media: DetectedMedia): List<MediaFormatOption> {
        if (!needsYtDlp(media)) {
            val rawExt = media.url.substringAfterLast('.', "")
                .substringBefore('?').substringBefore('#').lowercase()
            val ext = when {
                rawExt in VIDEO_EXTENSIONS + AUDIO_EXTENSIONS -> rawExt
                media.kind == MediaKind.AUDIO -> "mp3"
                else -> "mp4"
            }
            return listOf(
                MediaFormatOption(
                    id = "direct",
                    label = context.getString(R.string.media_download_format_direct),
                    height = 0,
                    width = 0,
                    ext = ext,
                    isAudioOnly = media.kind == MediaKind.AUDIO,
                    fileSize = null,
                    directUrl = media.url,
                    ytDlpFormatId = null,
                    recommended = true,
                ),
            )
        }
        val targetUrl = if (media.url.startsWith("http") && !media.isBlob) {
            media.url
        } else if (isHardHost(pageUrl)) {
            // blob: / non-http media on a host yt-dlp actually supports
            // (YouTube / TikTok / Facebook / Instagram): extract the page.
            if (pageUrl.isEmpty()) {
                throw YtDlpException(context.getString(R.string.media_download_ytdlp_failed))
            }
            pageUrl
        } else {
            // blob: / non-http media anywhere else: the page URL is NOT a
            // fallback — yt-dlp's generic extractor fails on it with
            // "Unsupported URL" (hoathinh3d.si, 2026-12-10), and showing
            // that raw stderr to the user is useless. Say plainly that no
            // direct video link could be found on this page.
            throw YtDlpException(context.getString(R.string.media_download_no_direct_link))
        }
        return YtDlpClient.getFormats(context, targetUrl)
    }

    /** True when [url] belongs to a host yt-dlp can extract a page from. */
    private fun isHardHost(url: String): Boolean {
        if (url.isEmpty()) {
            return false
        }
        val host = try {
            android.net.Uri.parse(url).host?.lowercase() ?: ""
        } catch (e: Exception) {
            ""
        }
        return HARD_HOSTS.any { host.contains(it) }
    }

    private fun needsYtDlp(media: DetectedMedia): Boolean {
        if (media.isBlob || media.kind == MediaKind.MANIFEST) {
            return true
        }
        if (!media.url.startsWith("http")) {
            return true
        }
        val host = try {
            android.net.Uri.parse(media.url).host?.lowercase() ?: ""
        } catch (e: Exception) {
            ""
        }
        return HARD_HOSTS.any { host.contains(it) }
    }

    private fun kindForUrl(url: String): MediaKind {
        val lower = url.lowercase()
        return when {
            lower.contains(".m3u8") || lower.contains(".mpd") -> MediaKind.MANIFEST
            VIDEO_EXTENSIONS.any { lower.contains(".$it") } -> MediaKind.VIDEO
            AUDIO_EXTENSIONS.any { lower.contains(".$it") } -> MediaKind.AUDIO
            else -> MediaKind.FILE
        }
    }

    /**
     * Sends `yx.scanMedia` and gathers the replies. Several frames can answer
     * (top frame + every iframe — see the bridge fan-out), so the first reply
     * only starts a short gather window ([GATHER_MS]); when it elapses, the
     * merged items complete the request. If no frame answers at all within
     * [SCAN_TIMEOUT_MS], the scan fails with [CODE_TIMEOUT] (the caller
     * reloads once and retries).
     *
     * Requests are strictly sequential: one scan collector at a time.
     */
    private suspend fun requestScanMedia(
        session: EngineSession,
    ): BridgeResult {
        val requestId = bridge.newRequestId()
        val deferred = CompletableDeferred<BridgeResult>()
        val collector = ScanCollector(requestId, deferred)
        pendingScan = collector
        if (!bridge.sendContentMessage(
                JSONObject().put("type", "yx.scanMedia").put("requestId", requestId),
                session,
            )
        ) {
            pendingScan = null
            return BridgeResult.Failure(CODE_NO_PORT, "no port connected")
        }
        return try {
            withTimeout(SCAN_TIMEOUT_MS + GATHER_MS) { deferred.await() }
        } catch (e: TimeoutCancellationException) {
            BridgeResult.Failure(CODE_TIMEOUT, "timed out after ${SCAN_TIMEOUT_MS}ms")
        } finally {
            if (pendingScan === collector) {
                pendingScan = null
            }
        }
    }

    private suspend fun installBridge(): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        bridge.install(
            onReady = { deferred.complete(true) },
            onError = { deferred.complete(false) },
        )
        return try {
            withTimeout(INSTALL_TIMEOUT_MS) { deferred.await() }
        } catch (e: TimeoutCancellationException) {
            false
        }
    }

    /** Polls until the content script port connects (after a reload), or the timeout elapses. */
    private suspend fun waitForPort(session: EngineSession, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (bridge.isPortConnected(session)) {
                return true
            }
            delay(PORT_POLL_MS)
        }
        return bridge.isPortConnected(session)
    }

    private fun sanitizeFileName(title: String): String {
        return title
            .replace(Regex("""[\\/:*?"<>|]"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trim('.', ' ')
            .take(80)
            .ifEmpty { "video" }
    }

    private fun mapErrorMessage(failure: BridgeResult.Failure): String {
        return when (failure.code) {
            CODE_TIMEOUT, CODE_NO_PORT -> context.getString(R.string.media_download_timeout)
            else -> context.getString(
                R.string.media_download_status_error,
                failure.message.ifEmpty { failure.code },
            )
        }
    }

    private sealed interface BridgeResult {
        data class ScanResult(
            val pageUrl: String,
            val pageTitle: String,
            val items: List<DetectedMedia>,
        ) : BridgeResult

        data class Failure(
            val code: String,
            val message: String,
        ) : BridgeResult
    }

    companion object {
        const val WORK_TAG = "yx-media-download"

        /** Bridge message types this controller listens for (via the shared router). */
        val ROUTED_TYPES: Set<String> = setOf(
            "yx.mediaResult",
            "yx.error",
            "yx.pong",
        )

        private const val CODE_NO_PORT = "no_port"
        private const val CODE_TIMEOUT = "timeout"

        private const val INSTALL_TIMEOUT_MS = 15_000L
        private const val SCAN_TIMEOUT_MS = 20_000L
        private const val RELOAD_WAIT_MS = 12_000L
        private const val PORT_POLL_MS = 500L
        private const val WORK_POLL_MS = 1_000L

        /**
         * Gather window after the first scan reply: frames answer at slightly
         * different times (the top frame usually first, with an empty list),
         * so the scan keeps collecting for this long before completing with
         * the merged items. Short on purpose — the user is waiting on the dialog.
         */
        private const val GATHER_MS = 1_500L

        /** Cap on merged scan items across all frames (keeps the picker list sane). */
        private const val MAX_MERGED_ITEMS = 100

        /** Hosts whose pages always need yt-dlp (blob URLs + DASH/HLS streams). */
        private val HARD_HOSTS = listOf(
            "youtube.com",
            "youtu.be",
            "tiktok.com",
            "facebook.com",
            "fb.watch",
            "instagram.com",
        )

        private val VIDEO_EXTENSIONS = listOf("mp4", "m4v", "webm", "mkv", "mov", "avi", "flv")
        private val AUDIO_EXTENSIONS = listOf("mp3", "m4a", "flac", "wav", "ogg", "opus", "aac")

        /**
         * Image extensions: never a downloadable video item. Safety net for
         * the content-script junk filter (yanhh3d.you, 2026-12-10: JWPlayer's
         * ping.gif telemetry URL was once listed as a stream because it
         * carries the playing manifest URL in a query parameter). The path
         * (before ?query / #fragment) decides — a manifest URL with an
         * image-looking query string stays valid.
         */
        private val IMAGE_EXTENSIONS = Regex("\\.(gif|png|jpe?g|webp|svg|ico|bmp|avif)$", RegexOption.IGNORE_CASE)

        /** True when [url] points at an image / tracking pixel rather than media. */
        private fun isJunkMediaUrl(url: String): Boolean {
            val path = url.substringBefore('?').substringBefore('#')
            return IMAGE_EXTENSIONS.containsMatchIn(path)
        }
    }
}
