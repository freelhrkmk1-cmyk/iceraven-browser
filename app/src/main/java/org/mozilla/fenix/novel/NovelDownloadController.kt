/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.novel

import android.content.Context
import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeout
import mozilla.components.browser.state.selector.findTab
import mozilla.components.browser.state.store.BrowserStore
import mozilla.components.concept.engine.EngineSession
import mozilla.components.concept.engine.webextension.Port
import mozilla.components.concept.engine.webextension.WebExtensionRuntime
import mozilla.components.support.base.log.logger.Logger
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.fenix.R
import org.mozilla.fenix.yxbridge.YxBridgeController
import org.mozilla.fenix.yxbridge.YxBridgeListener
import org.mozilla.fenix.yxbridge.YxContentMessageHandler

/**
 * Drives one novel TXT download for one tab.
 *
 * Created lazily by [NovelDownloadDialogFragment] — nothing here runs at app startup.
 * All page reads go through the YX Bridge content script, inside the user's logged-in
 * session, so chapters the user can read can be downloaded. Fetching happens here,
 * sequentially, one chapter at a time; the heavy file work (ad filtering, TXT assembly,
 * writing to Downloads) happens in [NovelDownloadWorker] via WorkManager, so it
 * survives the user leaving the dialog.
 *
 * Flow:
 * 1. [prepare] — installs the bridge (idempotent), registers the content handler for the
 *    tab's engine session, sends `yx.scan`. Novel requests run in the top frame only
 *    (the content script fans the request out across the frame tree and only the top
 *    frame acts — see YX_BRIDGE_PROTOCOL.md). If the port is not connected, or no reply
 *    comes back at all (stale/dead frame port), the tab is reloaded once and the scan
 *    is retried.
 * 2. The user picks a scope (All / Range / Current) in the dialog.
 * 3. [startDownload] — fetches the chapters through the content script, streaming each
 *    chapter's text to a file in the job's cache dir as it arrives (bounded memory),
 *    then writes a manifest and enqueues [NovelDownloadWorker].
 * 4. The worker assembles the TXT, writes it to Downloads via MediaStore, and the
 *    controller reports [NovelDownloadState.Done] once the work finishes.
 *
 * Chapters that need login / payment fail with `login_required` and are listed as
 * missing in the final TXT — never silently skipped, never faked.
 *
 * @param context Application context (cache dir, WorkManager, strings).
 * @param engine Engine runtime the bridge extension is installed in.
 * @param store Browser store, used to resolve the tab and its engine session.
 * @param scope Coroutine scope tied to the dialog's lifetime; cancelling it cancels the job.
 */
class NovelDownloadController(
    private val context: Context,
    engine: WebExtensionRuntime,
    private val store: BrowserStore,
    private val scope: CoroutineScope,
) {
    private val logger = Logger("yx-novel")

    private val bridge = YxBridgeController(engine)

    private val _state = MutableStateFlow<NovelDownloadState>(NovelDownloadState.Idle)
    /** Progress / result state, observed by the dialog. */
    val state: StateFlow<NovelDownloadState> = _state.asStateFlow()

    private var job: Job? = null
    private var tabId: String? = null
    private var novelTitle: String = ""
    private var sourceUrl: String = ""
    private var scannedChapters: List<NovelChapterInfo> = emptyList()

    // Single-flight request correlation: requests are strictly sequential, so one
    // pending slot is enough. Chunked chapter text accumulates here.
    private var pendingRequestId: String? = null
    private var pendingResult: CompletableDeferred<BridgeResult>? = null
    private var pendingChunks: Array<String?>? = null
    private var pendingChunkTotal: Int = 0

    private val messageHandler = object : YxContentMessageHandler() {
        override fun onYxMessage(type: String, payload: JSONObject, port: Port) {
            val requestId = payload.optString("requestId", "")
            if (requestId.isEmpty() || requestId != pendingRequestId) {
                return
            }
            when (type) {
                "yx.scanProgress" -> {
                    // Progress of a long JS-paginated scan (not a reply):
                    // the same requestId as the pending yx.scan. Only
                    // meaningful while the scan is still running.
                    val page = payload.optInt("page", 0)
                    val total = payload.optInt("totalPages", 0)
                    if (page > 0) {
                        _state.value = NovelDownloadState.Scanning(page, total)
                    }
                }
                "yx.scanResult" -> {
                    // Defense in depth: novel scans run in the top frame only
                    // (the content script gates them), so a scanResult from a
                    // child frame is stale noise — ignore it.
                    if (!payload.optBoolean("top", true)) {
                        return
                    }
                    val chapters = ArrayList<NovelChapterInfo>()
                    val array = payload.optJSONArray("chapters")
                    if (array != null) {
                        for (i in 0 until array.length()) {
                            val item = array.optJSONObject(i) ?: continue
                            val url = item.optString("url", "")
                            val title = item.optString("title", "")
                            if (url.isNotEmpty()) {
                                chapters.add(NovelChapterInfo(title = title, url = url))
                            }
                        }
                    }
                    pendingResult?.complete(
                        BridgeResult.ScanResult(
                            title = payload.optString("title", ""),
                            url = payload.optString("url", ""),
                            chapters = chapters,
                        ),
                    )
                }
                "yx.chapterChunk" -> {
                    val total = payload.optInt("total", 0)
                    val index = payload.optInt("index", -1)
                    if (pendingChunks == null && total > 0) {
                        pendingChunks = arrayOfNulls(total)
                        pendingChunkTotal = total
                    }
                    if (index in 0 until (pendingChunks?.size ?: 0)) {
                        pendingChunks?.set(index, payload.optString("text", ""))
                    }
                }
                "yx.chapterEnd" -> {
                    val text = StringBuilder()
                    pendingChunks?.forEach { chunk -> text.append(chunk ?: "") }
                    pendingChunks = null
                    pendingResult?.complete(
                        BridgeResult.ChapterResult(
                            title = payload.optString("title", ""),
                            text = text.toString(),
                        ),
                    )
                }
                "yx.error" -> {
                    pendingChunks = null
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

    /** Starts the scan for [tabId]'s chapter list. Safe to call once per dialog. */
    fun prepare(tabId: String) {
        this.tabId = tabId
        job = scope.launch {
            _state.value = NovelDownloadState.Installing
            val tab = store.state.findTab(tabId)
            if (tab == null) {
                _state.value = NovelDownloadState.Error(context.getString(R.string.novel_download_no_tab))
                return@launch
            }
            val session = tab.engineState.engineSession
            if (session == null) {
                _state.value = NovelDownloadState.Error(context.getString(R.string.novel_download_not_http))
                return@launch
            }
            sourceUrl = tab.content.url
            if (!tab.content.url.startsWith("http")) {
                _state.value = NovelDownloadState.Error(context.getString(R.string.novel_download_not_http))
                return@launch
            }

            val installed = installBridge()
            if (!installed) {
                _state.value = NovelDownloadState.Error(
                    context.getString(R.string.novel_download_status_error, "cầu nối trình duyệt"),
                )
                return@launch
            }
            bridge.registerRoutedHandler(session, ROUTED_TYPES, routerListener)

            _state.value = NovelDownloadState.Scanning()
            var result = request(session, JSONObject().put("type", "yx.scan"), SCAN_TIMEOUT_MS)
            var reloadFailed = false
            if (result is BridgeResult.Failure &&
                (result.code == CODE_NO_PORT || result.code == CODE_TIMEOUT)
            ) {
                // Same gap as the media scan had: a timeout means the request
                // went to a stale/dead frame port and no reply ever came back,
                // not just "no port". Reload once so the script injects fresh,
                // then retry — exactly like the no-port case.
                // A tab that closed meanwhile leaves a dead session behind; a reload
                // there must not crash the scan.
                logger.debug("YX Bridge scan failed (${result.code}), reloading tab once and retrying scan")
                runCatching { session.reload() }
                    .onFailure { logger.debug("Reload failed while retrying scan", it) }
                if (waitForPort(session, RELOAD_WAIT_MS)) {
                    result = request(session, JSONObject().put("type", "yx.scan"), SCAN_TIMEOUT_MS)
                } else {
                    reloadFailed = true
                }
            }
            when (result) {
                is BridgeResult.ScanResult -> {
                    novelTitle = result.title.ifEmpty { tab.content.title }
                    scannedChapters = result.chapters
                    _state.value = NovelDownloadState.ScanReady(
                        novelTitle = novelTitle,
                        chapters = scannedChapters,
                    )
                }
                is BridgeResult.Failure -> {
                    _state.value = NovelDownloadState.Error(
                        if (reloadFailed) {
                            context.getString(R.string.novel_download_reload_failed)
                        } else {
                            mapErrorMessage(result)
                        },
                    )
                }
                is BridgeResult.ChapterResult -> {
                    _state.value = NovelDownloadState.Error(
                        context.getString(R.string.novel_download_status_error, "quét chương"),
                    )
                }
            }
        }
    }

    /** Fetches the chapters for [downloadScope] and enqueues the assembly worker. */
    fun startDownload(downloadScope: NovelDownloadScope) {
        val ready = _state.value
        if (ready !is NovelDownloadState.ScanReady) {
            return
        }
        job = scope.launch {
            val jobId = java.util.UUID.randomUUID().toString()
            val jobDir = File(File(context.cacheDir, JOB_DIR_NAME), jobId).apply { mkdirs() }
            val chaptersDir = File(jobDir, CHAPTERS_DIR_NAME).apply { mkdirs() }

            val fetched = ArrayList<Pair<String, String>>()
            val missing = ArrayList<Pair<String, String>>()
            val fileName = NovelTextCleaner.sanitizeFileName(novelTitle)

            when (downloadScope) {
                is NovelDownloadScope.Current -> {
                    _state.value = NovelDownloadState.Fetching(0, 1)
                    val tab = store.state.findTab(tabId ?: return@launch)
                    val session = tab?.engineState?.engineSession
                    if (session == null) {
                        _state.value = NovelDownloadState.Error(context.getString(R.string.novel_download_no_tab))
                        return@launch
                    }
                    when (val result = request(session, JSONObject().put("type", "yx.extractCurrent"), CHAPTER_TIMEOUT_MS)) {
                        is BridgeResult.ChapterResult -> {
                            val file = writeChapterFile(chaptersDir, 0, result.text)
                            fetched.add(result.title.ifEmpty { novelTitle } to file.name)
                        }
                        is BridgeResult.Failure -> {
                            missing.add(novelTitle to result.code)
                        }
                        else -> Unit
                    }
                    _state.value = NovelDownloadState.Fetching(1, 1)
                }
                is NovelDownloadScope.All -> {
                    fetchChapters(
                        chapters = scannedChapters,
                        chaptersDir = chaptersDir,
                        fetched = fetched,
                        missing = missing,
                    )
                }
                is NovelDownloadScope.Range -> {
                    val from = downloadScope.from.coerceAtLeast(1)
                    val to = downloadScope.to.coerceAtMost(scannedChapters.size)
                    fetchChapters(
                        chapters = scannedChapters.subList(from - 1, to),
                        chaptersDir = chaptersDir,
                        fetched = fetched,
                        missing = missing,
                    )
                }
            }

            if (fetched.isEmpty()) {
                _state.value = NovelDownloadState.Error(
                    context.getString(
                        R.string.novel_download_status_error,
                        "không tải được chương nào",
                    ),
                )
                return@launch
            }

            writeManifest(
                jobDir = jobDir,
                jobId = jobId,
                fileName = fileName,
                chapters = fetched,
                missing = missing,
            )

            val workRequest = OneTimeWorkRequestBuilder<NovelDownloadWorker>()
                .setInputData(
                    Data.Builder()
                        .putString(NovelDownloadWorker.KEY_JOB_ID, jobId)
                        .putString(NovelDownloadWorker.KEY_TITLE, novelTitle)
                        .putString(NovelDownloadWorker.KEY_FILE_NAME, fileName)
                        .build(),
                )
                .addTag(WORK_TAG)
                .build()
            WorkManager.getInstance(context).enqueue(workRequest)
            _state.value = NovelDownloadState.Assembling

            // Wait for the worker to finish so the dialog can show the result.
            // A SUCCEEDED state alone is not proof the file exists: on
            // 2026-12-10 the dialog said "Đã lưu" while Downloads was empty.
            // The worker reports the saved file's Uri + verified size in its
            // output Data; re-open that Uri here and only then show Done.
            val finished = withContext(Dispatchers.IO) {
                var info: WorkInfo?
                do {
                    delay(WORK_POLL_MS)
                    info = try {
                        WorkManager.getInstance(context).getWorkInfoById(workRequest.id).get()
                    } catch (e: Exception) {
                        logger.error("Failed to query novel download work info", e)
                        null
                    }
                } while (info != null && !info.state.isFinished)
                info
            }
            if (finished?.state == WorkInfo.State.SUCCEEDED) {
                val outputUri = finished.outputData.getString(NovelDownloadWorker.OUTPUT_URI)
                val outputBytes = finished.outputData.getLong(NovelDownloadWorker.OUTPUT_BYTES, 0)
                val verifiedSize = verifySavedFile(outputUri, outputBytes)
                if (verifiedSize > 0) {
                    _state.value = NovelDownloadState.Done(
                        fileName = fileName,
                        missingChapters = missing.size,
                        fileSizeBytes = verifiedSize,
                    )
                } else {
                    logger.error("Novel worker succeeded but the saved file did not verify (uri=$outputUri, bytes=$outputBytes)")
                    _state.value = NovelDownloadState.Error(
                        context.getString(
                            R.string.novel_download_error_save_failed,
                            "ghi xong nhưng không thấy file",
                        ),
                    )
                }
            } else {
                val reason = finished?.outputData
                    ?.getString(NovelDownloadWorker.OUTPUT_FAILURE_MESSAGE)
                    ?.takeIf { it.isNotEmpty() }
                _state.value = NovelDownloadState.Error(
                    reason ?: context.getString(
                        R.string.novel_download_status_error,
                        "ghép file",
                    ),
                )
            }
        }
    }

    /**
     * Re-opens the file the worker claims it saved and returns its size in
     * bytes, or -1 when it cannot be opened or is empty. [expectedBytes] is
     * only a cross-check (a mismatch is logged, the file still counts when
     * it is non-empty).
     */
    private fun verifySavedFile(uriString: String?, expectedBytes: Long): Long {
        if (uriString.isNullOrEmpty()) {
            return -1L
        }
        return try {
            context.contentResolver.openFileDescriptor(android.net.Uri.parse(uriString), "r")?.use {
                val size = it.statSize
                if (size > 0) {
                    if (expectedBytes > 0 && size != expectedBytes) {
                        logger.debug("Saved novel TXT size differs from worker report: $size vs $expectedBytes")
                    }
                    size
                } else {
                    -1L
                }
            } ?: -1L
        } catch (e: Exception) {
            logger.error("Failed to verify saved novel TXT at $uriString", e)
            -1L
        }
    }

    /** Cancels the in-flight scan / fetch. The worker, once enqueued, finishes on its own. */
    fun cancel() {
        job?.cancel()
        _state.value = NovelDownloadState.Idle
    }

    private suspend fun fetchChapters(
        chapters: List<NovelChapterInfo>,
        chaptersDir: File,
        fetched: MutableList<Pair<String, String>>,
        missing: MutableList<Pair<String, String>>,
    ) {
        val tab = store.state.findTab(tabId ?: return)
        val session = tab?.engineState?.engineSession ?: return
        val total = chapters.size
        chapters.forEachIndexed { index, chapter ->
            _state.value = NovelDownloadState.Fetching(index, total)
            val message = JSONObject()
                .put("type", "yx.fetchChapter")
                .put("url", chapter.url)
            when (val result = request(session, message, CHAPTER_TIMEOUT_MS)) {
                is BridgeResult.ChapterResult -> {
                    val file = writeChapterFile(chaptersDir, index, result.text)
                    fetched.add((result.title.ifEmpty { chapter.title }) to file.name)
                }
                is BridgeResult.Failure -> {
                    missing.add(chapter.title to result.code)
                    logger.debug("Chapter failed: ${chapter.url} (${result.code})")
                }
                else -> Unit
            }
            _state.value = NovelDownloadState.Fetching(index + 1, total)
            delay(BETWEEN_CHAPTERS_MS)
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
        pendingChunks = null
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
                pendingChunks = null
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

    private fun writeChapterFile(chaptersDir: File, index: Int, text: String): File {
        val file = File(chaptersDir, "%04d.txt".format(index))
        OutputStreamWriter(FileOutputStream(file), Charsets.UTF_8).use { it.write(text) }
        return file
    }

    private fun writeManifest(
        jobDir: File,
        jobId: String,
        fileName: String,
        chapters: List<Pair<String, String>>,
        missing: List<Pair<String, String>>,
    ) {
        val manifest = JSONObject()
            .put("jobId", jobId)
            .put("title", novelTitle)
            .put("sourceUrl", sourceUrl)
            .put("fileName", fileName)
            .put(
                "chapters",
                JSONArray().apply {
                    chapters.forEach { (title, file) ->
                        put(JSONObject().put("title", title).put("file", "$CHAPTERS_DIR_NAME/$file"))
                    }
                },
            )
            .put(
                "missing",
                JSONArray().apply {
                    missing.forEach { (title, reason) ->
                        put(JSONObject().put("title", title).put("reason", reason))
                    }
                },
            )
        File(jobDir, MANIFEST_FILE_NAME).writeText(manifest.toString(), Charsets.UTF_8)
    }

    private fun mapErrorMessage(failure: BridgeResult.Failure): String {
        return when (failure.code) {
            "login_required" -> context.getString(R.string.novel_download_login_required)
            CODE_TIMEOUT, CODE_NO_PORT -> context.getString(R.string.novel_download_timeout)
            else -> context.getString(
                R.string.novel_download_status_error,
                failure.message.ifEmpty { failure.code },
            )
        }
    }

    private sealed interface BridgeResult {
        data class ScanResult(
            val title: String,
            val url: String,
            val chapters: List<NovelChapterInfo>,
        ) : BridgeResult

        data class ChapterResult(
            val title: String,
            val text: String,
        ) : BridgeResult

        data class Failure(
            val code: String,
            val message: String,
        ) : BridgeResult
    }

    companion object {
        const val JOB_DIR_NAME = "novel"
        const val CHAPTERS_DIR_NAME = "chapters"
        const val MANIFEST_FILE_NAME = "manifest.json"
        const val WORK_TAG = "yx-novel-download"

        /** Bridge message types this controller listens for (via the shared router). */
        val ROUTED_TYPES: Set<String> = setOf(
            "yx.scanResult",
            "yx.scanProgress",
            "yx.chapterChunk",
            "yx.chapterEnd",
            "yx.error",
            "yx.pong",
        )

        private const val CODE_NO_PORT = "no_port"
        private const val CODE_TIMEOUT = "timeout"

        private const val INSTALL_TIMEOUT_MS = 15_000L
        // 60 s: a paginated scan of a thousand-chapter novel walks every TOC
        // page (parallel batches) before answering — 20 s was too tight for
        // 4000+ chapter novels (MeTruyenChu, 2026-12-10). The dialog shows
        // "Đang quét…" meanwhile; correctness of the total matters more.
        private const val SCAN_TIMEOUT_MS = 60_000L
        private const val CHAPTER_TIMEOUT_MS = 60_000L
        private const val RELOAD_WAIT_MS = 12_000L
        private const val PORT_POLL_MS = 500L
        private const val BETWEEN_CHAPTERS_MS = 300L
        private const val WORK_POLL_MS = 1_000L
    }
}
