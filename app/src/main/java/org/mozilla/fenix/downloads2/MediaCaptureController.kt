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
 *    the tab's engine session, sends `yx.scanMedia`. If the port is not connected
 *    (extension was installed after the page loaded), the tab is reloaded once and
 *    the scan is retried. [prepareDirect] skips the scan: the user long-pressed a
 *    media element, so its URL is already known.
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

    // Single-flight request correlation: requests are strictly sequential.
    private var pendingRequestId: String? = null
    private var pendingResult: CompletableDeferred<BridgeResult>? = null

    private val messageHandler = object : YxContentMessageHandler() {
        override fun onYxMessage(type: String, payload: JSONObject, port: Port) {
            val requestId = payload.optString("requestId", "")
            if (requestId.isEmpty() || requestId != pendingRequestId) {
                return
            }
            when (type) {
                "yx.mediaResult" -> {
                    val items = ArrayList<DetectedMedia>()
                    val array = payload.optJSONArray("items")
                    if (array != null) {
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
                    }
                    pendingResult?.complete(
                        BridgeResult.ScanResult(
                            pageUrl = payload.optString("pageUrl", ""),
                            pageTitle = payload.optString("pageTitle", ""),
                            items = items,
                        ),
                    )
                }
                "yx.error" -> {
                    pendingResult?.complete(
                        BridgeResult.Failure(
                            code = payload.optString("code", "unknown"),
                            message = payload.optString("message", ""),
                        ),
                    )
                }
                "yx.pong" -> {
                    // Liveness only; no pending request waits for it.
                }
            }
        }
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
            var result = request(session, JSONObject().put("type", "yx.scanMedia"), SCAN_TIMEOUT_MS)
            if (result is BridgeResult.Failure && result.code == CODE_NO_PORT) {
                // The content script was not injected: the extension was installed after
                // this page loaded. Reload once so the script injects, then retry.
                // A tab that closed meanwhile leaves a dead session behind; a reload
                // there must not crash the scan.
                logger.debug("YX Bridge port not connected, reloading tab once and retrying media scan")
                runCatching { session.reload() }
                    .onFailure { logger.debug("Reload failed while retrying media scan", it) }
                if (waitForPort(session, RELOAD_WAIT_MS)) {
                    result = request(session, JSONObject().put("type", "yx.scanMedia"), SCAN_TIMEOUT_MS)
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
                    _state.value = MediaDownloadState.Error(mapErrorMessage(result))
                }
            }
        }
    }

    /**
     * Long-press entry point: the media URL is already known, so no bridge scan is
     * needed. [tabId] is used only to recover the page URL for yt-dlp fallback
     * (blob: URLs on YouTube / TikTok / Facebook).
     */
    fun prepareDirect(tabId: String?, url: String, title: String) {
        this.tabId = tabId
        pageUrl = tabId?.let { store.state.findTab(it)?.content?.url } ?: ""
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

    /** Builds the quality picker for [media]: direct option, or yt-dlp formats. */
    fun loadFormats(media: DetectedMedia) {
        job = scope.launch {
            _state.value = MediaDownloadState.LoadingFormats(media)
            val formats = try {
                withContext(Dispatchers.IO) { formatsFor(media) }
            } catch (e: YtDlpException) {
                _state.value = MediaDownloadState.Error(e.message ?: context.getString(R.string.media_download_ytdlp_failed))
                return@launch
            } catch (e: Exception) {
                logger.error("Failed to load formats for ${media.url}", e)
                _state.value = MediaDownloadState.Error(
                    context.getString(R.string.media_download_status_error, "lấy định dạng"),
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
        workRequestId?.let { WorkManager.getInstance(context).cancelWorkById(it) }
        YtDlpClient.cancelActive()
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
        job?.cancel()
        workRequestId?.let { WorkManager.getInstance(context).cancelWorkById(it) }
        YtDlpClient.cancelActive()
        currentJob?.let { jobId ->
            File(File(context.cacheDir, MediaDownloadWorker.JOB_DIR_NAME), jobId.jobId).deleteRecursively()
        }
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
        val targetUrl = if (media.url.startsWith("http") && !media.isBlob) media.url else pageUrl
        if (targetUrl.isEmpty()) {
            throw YtDlpException(context.getString(R.string.media_download_ytdlp_failed))
        }
        return YtDlpClient.getFormats(context, targetUrl)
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
     * Sends one request over the bridge and suspends until its reply (or timeout).
     * Requests are strictly sequential: one pending slot is enough.
     */
    private suspend fun request(
        session: EngineSession,
        message: JSONObject,
        timeoutMs: Long,
    ): BridgeResult {
        val requestId = bridge.newRequestId()
        message.put("requestId", requestId)
        val deferred = CompletableDeferred<BridgeResult>()
        pendingRequestId = requestId
        pendingResult = deferred
        if (!bridge.sendContentMessage(message, session)) {
            pendingRequestId = null
            pendingResult = null
            return BridgeResult.Failure(CODE_NO_PORT, "no port connected")
        }
        return try {
            withTimeout(timeoutMs) { deferred.await() }
        } catch (e: TimeoutCancellationException) {
            BridgeResult.Failure(CODE_TIMEOUT, "timed out after ${timeoutMs}ms")
        } finally {
            if (pendingRequestId == requestId) {
                pendingRequestId = null
                pendingResult = null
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
    }
}
