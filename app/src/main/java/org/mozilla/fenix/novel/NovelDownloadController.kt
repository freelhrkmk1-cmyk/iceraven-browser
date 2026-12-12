/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.novel

import android.content.Context
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.UUID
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
 * session, so chapters the user can read can be downloaded.
 *
 * Flow:
 * 1. [prepare] — installs the bridge (idempotent), registers the content handler for the
 *    tab's engine session, sends `yx.scan`. Novel requests run in the top frame only
 *    (the content script fans the request out across the frame tree and only the top
 *    frame acts — see YX_BRIDGE_PROTOCOL.md). If the port is not connected, or no reply
 *    comes back at all (stale/dead frame port), the tab is reloaded once and the scan
 *    is retried.
 * 2. The user picks a scope (All / Range / Current) in the dialog.
 * 3. [startDownload] — for All / Range, writes the job manifest and enqueues
 *    [NovelFetchWorker], which fetches the chapters through the bridge's
 *    BACKGROUND page (no tab held, no dialog held) as a foreground-service
 *    WorkManager job with a progress notification — the download keeps running
 *    while the user browses normally, closes the tab, or puts the app in the
 *    background. The controller only observes the worker's progress and, once
 *    it finishes, the assembly worker it enqueued. For Current (one chapter),
 *    the fetch still runs here through the tab, as before.
 * 4. [NovelDownloadWorker] assembles the TXT, writes it to Downloads via
 *    MediaStore, and the controller reports [NovelDownloadState.Done] once the
 *    work finishes and the saved file is verified.
 *
 * Chapters that need login / payment fail with `login_required` and are listed as
 * missing in the final TXT — never silently skipped, never faked.
 *
 * @param context Application context (cache dir, WorkManager, strings).
 * @param engine Engine runtime the bridge extension is installed in.
 * @param store Browser store, used to resolve the tab and its engine session.
 * @param scope Coroutine scope tied to the dialog's lifetime; cancelling it stops
 *   the controller OBSERVING the download — the background job keeps running.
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
    @Volatile private var pendingActivityAt: Long = 0L

    private val messageHandler = object : YxContentMessageHandler() {
        override fun onYxMessage(type: String, payload: JSONObject, port: Port) {
            val requestId = payload.optString("requestId", "")
            if (requestId.isEmpty() || requestId != pendingRequestId) {
                return
            }
            pendingActivityAt = System.currentTimeMillis()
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
    /** Starts the download for [downloadScope].
     *
     * All / Range: the chapters are fetched by [NovelFetchWorker] through the
     * bridge's background page — no tab held, no dialog held. This function
     * only writes the job manifest, enqueues the worker, and observes its
     * progress; closing the dialog (or the app) does not stop the download.
     * Current: one chapter, fetched here through the tab as before.
     */
    fun startDownload(downloadScope: NovelDownloadScope) {
        val ready = _state.value
        if (ready !is NovelDownloadState.ScanReady) {
            return
        }
        job = scope.launch {
            val fileName = NovelTextCleaner.sanitizeFileName(novelTitle)
            when (downloadScope) {
                is NovelDownloadScope.Current -> {
                    startCurrentChapter(fileName)
                }
                is NovelDownloadScope.All -> {
                    startBackgroundDownload(scannedChapters, fileName)
                }
                is NovelDownloadScope.Range -> {
                    val from = downloadScope.from.coerceAtLeast(1)
                    val to = downloadScope.to.coerceAtMost(scannedChapters.size)
                    startBackgroundDownload(scannedChapters.subList(from - 1, to), fileName)
                }
            }
        }
    }

    /** Fetches just the chapter of the page the user is viewing (one chapter,
     * through the tab's content script), then assembles it like any job. */
    private suspend fun startCurrentChapter(fileName: String) {
        val jobId = UUID.randomUUID().toString()
        val jobDir = File(File(context.cacheDir, JOB_DIR_NAME), jobId).apply { mkdirs() }
        val chaptersDir = File(jobDir, CHAPTERS_DIR_NAME).apply { mkdirs() }

        val fetched = ArrayList<Pair<String, String>>()
        val missing = ArrayList<Pair<String, String>>()

        _state.value = NovelDownloadState.Fetching(0, 1)
        val tab = store.state.findTab(tabId ?: return)
        val session = tab?.engineState?.engineSession
        if (session == null) {
            _state.value = NovelDownloadState.Error(context.getString(R.string.novel_download_no_tab))
            return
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

        if (fetched.isEmpty()) {
            _state.value = NovelDownloadState.Error(
                context.getString(
                    R.string.novel_download_status_error,
                    "không tải được chương nào",
                ),
            )
            return
        }

        writeManifest(
            jobDir = jobDir,
            jobId = jobId,
            fileName = fileName,
            chapters = fetched,
            missing = missing,
        )

        val workRequest = OneTimeWorkRequestBuilder<NovelDownloadWorker>()
            .setId(UUID.randomUUID())
            .setInputData(
                Data.Builder()
                    .putString(NovelDownloadWorker.KEY_JOB_ID, jobId)
                    .putString(NovelDownloadWorker.KEY_TITLE, novelTitle)
                    .putString(NovelDownloadWorker.KEY_FILE_NAME, fileName)
                    .build(),
            )
            .addTag(WORK_TAG)
            .addTag(jobTag(jobId))
            .build()
        WorkManager.getInstance(context).enqueue(workRequest)
        _state.value = NovelDownloadState.Assembling
        waitForAssemblyAndVerify(workRequest.id, missing.size, fileName)
    }

    /**
     * Hands [chapters] to the background fetch worker and observes it.
     *
     * Resume: if a previous job for this novel ([fileName]) never finished
     * fetching, its job id and chapter list are reused — the worker skips
     * every chapter whose file already exists and only fetches the rest, so
     * tapping download again continues instead of starting over. (The stored
     * list wins over a fresh scan: the site may have added chapters since,
     * and those wait for the next fresh download.)
     */
    private suspend fun startBackgroundDownload(chapters: List<NovelChapterInfo>, fileName: String) {
        val resumable = findResumableJob(fileName)
        val fetchJob: NovelFetchJob
        if (resumable != null) {
            fetchJob = resumable
            logger.debug("Resuming novel fetch job ${fetchJob.jobId} (${fetchJob.chapters.size} chapters)")
        } else {
            fetchJob = NovelFetchJob(
                jobId = UUID.randomUUID().toString(),
                novelTitle = novelTitle,
                sourceUrl = sourceUrl,
                fileName = fileName,
                chapters = chapters,
            )
            writeFetchJobManifest(fetchJob)
        }

        val fetchWorkId = UUID.randomUUID()
        val fetchRequest = OneTimeWorkRequestBuilder<NovelFetchWorker>()
            .setId(fetchWorkId)
            .setInputData(
                Data.Builder()
                    .putString(NovelFetchWorker.KEY_JOB_ID, fetchJob.jobId)
                    .build(),
            )
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .addTag(WORK_TAG)
            .addTag(jobTag(fetchJob.jobId))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "yx-novel-fetch-${fetchJob.jobId}",
            ExistingWorkPolicy.KEEP,
            fetchRequest,
        )
        _state.value = NovelDownloadState.Fetching(0, fetchJob.chapters.size)

        val fetchInfo = pollWorkInfo(fetchWorkId) { info ->
            val done = info.progress.getInt(NovelFetchWorker.PROGRESS_DONE, 0)
            val total = info.progress.getInt(NovelFetchWorker.PROGRESS_TOTAL, fetchJob.chapters.size)
            _state.value = NovelDownloadState.Fetching(done, total)
        }
        when (fetchInfo?.state) {
            WorkInfo.State.SUCCEEDED -> {
                val assemblyWorkId = fetchInfo.outputData
                    .getString(NovelFetchWorker.OUTPUT_ASSEMBLY_WORK_ID)
                    ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                val missingCount = fetchInfo.outputData.getInt(NovelFetchWorker.OUTPUT_MISSING, 0)
                if (assemblyWorkId == null) {
                    _state.value = NovelDownloadState.Error(
                        context.getString(
                            R.string.novel_download_status_error,
                            "ghép file",
                        ),
                    )
                    return
                }
                _state.value = NovelDownloadState.Assembling
                waitForAssemblyAndVerify(assemblyWorkId, missingCount, fileName)
            }
            WorkInfo.State.CANCELLED -> {
                _state.value = NovelDownloadState.Error(
                    context.getString(R.string.novel_download_cancelled),
                )
            }
            else -> {
                val reason = fetchInfo?.outputData
                    ?.getString(NovelFetchWorker.OUTPUT_FAILURE_MESSAGE)
                    ?.takeIf { it.isNotEmpty() }
                _state.value = NovelDownloadState.Error(
                    reason ?: context.getString(
                        R.string.novel_download_status_error,
                        "tải chương",
                    ),
                )
            }
        }
    }

    /**
     * Polls one WorkManager job until it finishes, calling [onProgress] on
     * every poll so the dialog can show live progress. Returns the final
     * [WorkInfo], or null when the work cannot be queried at all.
     */
    private suspend fun pollWorkInfo(
        workId: UUID,
        onProgress: (WorkInfo) -> Unit = {},
    ): WorkInfo? {
        return withContext(Dispatchers.IO) {
            var info: WorkInfo?
            do {
                delay(WORK_POLL_MS)
                info = try {
                    WorkManager.getInstance(context).getWorkInfoById(workId).get()
                } catch (e: Exception) {
                    logger.error("Failed to query novel download work info", e)
                    null
                }
                info?.let { onProgress(it) }
            } while (info != null && !info.state.isFinished)
            info
        }
    }

    /**
     * Waits for the assembly worker ([workId]) to finish and verifies the
     * saved file before reporting Done.
     *
     * A SUCCEEDED state alone is not proof the file exists: on 2026-12-10
     * the dialog said "Đã lưu" while Downloads was empty. The worker
     * reports the saved file's Uri + verified size in its output Data;
     * re-open that Uri here and only then show Done.
     */
    private suspend fun waitForAssemblyAndVerify(
        workId: UUID,
        missingChapters: Int,
        fileName: String,
    ) {
        val finished = pollWorkInfo(workId)
        if (finished?.state == WorkInfo.State.SUCCEEDED) {
            val outputUri = finished.outputData.getString(NovelDownloadWorker.OUTPUT_URI)
            val outputBytes = finished.outputData.getLong(NovelDownloadWorker.OUTPUT_BYTES, 0)
            val verifiedSize = verifySavedFile(outputUri, outputBytes)
            if (verifiedSize > 0) {
                _state.value = NovelDownloadState.Done(
                    fileName = fileName,
                    missingChapters = missingChapters,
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

    /** Finds a previous job for this novel ([fileName]) that never finished
     * fetching: its job manifest exists but the assembly manifest (written
     * only after fetching completes) does not. Newest first. */
    private fun findResumableJob(fileName: String): NovelFetchJob? {
        val jobsDir = File(context.cacheDir, JOB_DIR_NAME)
        if (!jobsDir.exists()) {
            return null
        }
        return jobsDir.listFiles()
            ?.sortedByDescending { it.lastModified() }
            ?.mapNotNull { dir ->
                runCatching {
                    val fetchManifest = File(dir, NovelFetchWorker.JOB_MANIFEST_FILE_NAME)
                    val assemblyManifest = File(dir, MANIFEST_FILE_NAME)
                    if (!fetchManifest.exists() || assemblyManifest.exists()) {
                        null
                    } else {
                        NovelFetchJob.fromJson(JSONObject(fetchManifest.readText(Charsets.UTF_8)))
                    }
                }.getOrNull()
            }
            ?.firstOrNull { it.fileName == fileName }
    }

    private fun writeFetchJobManifest(fetchJob: NovelFetchJob) {
        val jobDir = File(File(context.cacheDir, JOB_DIR_NAME), fetchJob.jobId).apply { mkdirs() }
        File(jobDir, NovelFetchWorker.JOB_MANIFEST_FILE_NAME)
            .writeText(fetchJob.toJson().toString(), Charsets.UTF_8)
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

    /**
     * Stops this controller observing the download (dialog closed / scope
     * cancelled). A background fetch worker, once enqueued, keeps running
     * on its own — closing the dialog does NOT stop the download; that is
     * the point of the background job. The notification's Hủy action is
     * how the user stops it.
     */
    fun cancel() {
        job?.cancel()
        _state.value = NovelDownloadState.Idle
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
        pendingActivityAt = System.currentTimeMillis()
        if (!bridge.sendContentMessage(message, session)) {
            pendingRequestId = null
            pendingResult = null
            return BridgeResult.Failure(CODE_NO_PORT, "no port connected")
        }
        return try {
            // Inactivity timeout, not a fixed total: yx.scanProgress (and any
            // other reply for this request) proves a slow 61-page scan is
            // still working. A fixed 60 s total timed out, reloaded the tab,
            // and hit the already-overloaded site again.
            while (!deferred.isCompleted) {
                if (System.currentTimeMillis() - pendingActivityAt > timeoutMs) {
                    return BridgeResult.Failure(CODE_TIMEOUT, "no bridge activity for ${timeoutMs}ms")
                }
                delay(PORT_POLL_MS)
            }
            deferred.await()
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
        // 180 s without bridge activity: a paginated scan of a thousand-chapter novel walks every TOC
        // page (parallel batches) before answering — 20 s was too tight for
        // 4000+ chapter novels (MeTruyenChu, 2026-12-10). The dialog shows
        // "Đang quét…" meanwhile; correctness of the total matters more.
        private const val SCAN_TIMEOUT_MS = 180_000L
        private const val CHAPTER_TIMEOUT_MS = 60_000L
        private const val RELOAD_WAIT_MS = 12_000L
        private const val PORT_POLL_MS = 500L
        private const val WORK_POLL_MS = 1_000L

        /** Per-job WorkManager tag: fetch + assembly workers of one download
         * share it, so the notification's Hủy action cancels both at once. */
        fun jobTag(jobId: String): String = "yx-novel-$jobId"
    }
}
