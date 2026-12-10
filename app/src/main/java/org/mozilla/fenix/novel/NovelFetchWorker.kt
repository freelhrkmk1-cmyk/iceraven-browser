/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.novel

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.pm.ServiceInfo
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mozilla.components.support.base.log.logger.Logger
import org.json.JSONObject
import org.mozilla.fenix.R
import org.mozilla.fenix.ext.components
import org.mozilla.fenix.yxbridge.YxBridgeController
import org.mozilla.fenix.yxbridge.YxBridgeListener

/**
 * Background worker that fetches a novel's chapters through the YX Bridge
 * BACKGROUND page — no tab, no dialog, no open page involved.
 *
 * Input ([androidx.work.Data], keys below): the job id. Everything else comes
 * from the job's cache dir (`cacheDir/novel/<jobId>/job-manifest.json`, written
 * by [NovelDownloadController]): the novel title, the output file name, and
 * the chapter list in site order.
 *
 * Why the background page, not the tab (read before changing this): chapter
 * fetching needs the browser's logged-in session (`fetch(..., {credentials:
 * "include"})`). A native worker (OkHttp) cannot reach Gecko's cookie jar,
 * and `document.cookie` misses HttpOnly session cookies — so the fetch must
 * stay inside the extension. But it must NOT stay in the tab's content
 * script: the download has to keep running while the user browses normally,
 * closes the tab, or puts the app in the background (Li, 2026-12-10:
 * "trong lúc tải truyện, tướng công phải dùng trình duyệt bình thường
 * được"). The background page fetches in the same session with no tab at
 * all; this worker drives it over its native port
 * ([YxBridgeController.sendBackgroundMessage]) and writes one file per
 * chapter as results arrive.
 *
 * Runs as a foreground service ([setForeground], progress notification with
 * a Hủy action), so the system keeps the process alive while the download
 * runs — the user can leave the app, lock the screen, or swipe the app
 * away from recents and the download continues. (A force-stop kills it
 * like any app's work; reopening the novel and tapping download resumes
 * from the chapters already fetched.)
 *
 * Resume: one chapter file per fetched chapter, written atomically (temp +
 * rename), never deleted until the assembly worker finishes. A chapter
 * file means "done": a re-enqueued worker skips every chapter whose file
 * already exists and only fetches the rest. A failed chapter leaves no
 * file, so it is re-attempted on resume. When every chapter is either
 * fetched or recorded as missing, the worker writes the final
 * `manifest.json` (the [NovelDownloadWorker] contract) and enqueues the
 * assembly worker itself — the dialog may be long gone by then.
 *
 * Chapters that need login / payment fail with `login_required` and are
 * listed as missing in the final TXT — never silently skipped, never
 * faked. A chapter that fails only because the background port is gone
 * (bridge died mid-run) aborts the whole job instead of being recorded
 * as missing: the job stays resumable and the chapter is re-attempted
 * on resume.
 */
class NovelFetchWorker(
    context: Context,
    workerParameters: WorkerParameters,
) : CoroutineWorker(context, workerParameters) {

    private val logger = Logger("yx-novel-fetch")

    private lateinit var bridge: YxBridgeController

    /** In-flight chapter fetches, by requestId. The background page answers
     * each chapter on its own requestId; several run at once (see
     * [PARALLEL_FETCHES]), so one pending slot is not enough. */
    private data class PendingFetch(
        val deferred: CompletableDeferred<BridgeResult>,
        var chunks: Array<String?>? = null,
        var chunkTotal: Int = 0,
    )

    private val pending = ConcurrentHashMap<String, PendingFetch>()

    private val routerListener: YxBridgeListener = { type, payload, _ ->
        val requestId = payload.optString("requestId", "")
        when (type) {
            "yx.chapterChunk" -> {
                val entry = pending[requestId]
                if (entry != null) {
                    synchronized(entry) {
                        val total = payload.optInt("total", 0)
                        val index = payload.optInt("index", -1)
                        if (entry.chunks == null && total > 0) {
                            entry.chunks = arrayOfNulls(total)
                            entry.chunkTotal = total
                        }
                        if (index in 0 until (entry.chunks?.size ?: 0)) {
                            entry.chunks?.set(index, payload.optString("text", ""))
                        }
                    }
                }
            }
            "yx.chapterEnd" -> {
                val entry = pending[requestId]
                if (entry != null) {
                    val text = StringBuilder()
                    synchronized(entry) {
                        entry.chunks?.forEach { chunk -> text.append(chunk ?: "") }
                    }
                    entry.deferred.complete(
                        BridgeResult.ChapterResult(
                            title = payload.optString("title", ""),
                            text = text.toString(),
                        ),
                    )
                }
            }
            "yx.error" -> {
                pending[requestId]?.deferred?.complete(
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

    override suspend fun doWork(): Result {
        val jobId = inputData.getString(KEY_JOB_ID) ?: return Result.failure()
        val job = readFetchJob(jobId)
            ?: return Result.failure().also {
                logger.error("Novel fetch job manifest missing for $jobId")
            }
        return try {
            setForeground(createForegroundInfo(job, 0, job.chapters.size))
            setupBridge()
            val outcome = runFetch(job)
            when (outcome) {
                is FetchOutcome.Done -> {
                    writeAssemblyManifest(job, outcome.fetched, outcome.missing)
                    val assemblyWorkId = UUID.randomUUID()
                    enqueueAssemblyWorker(job, assemblyWorkId)
                    Result.success(
                        Data.Builder()
                            .putString(OUTPUT_ASSEMBLY_WORK_ID, assemblyWorkId.toString())
                            .putInt(OUTPUT_FETCHED, outcome.fetched.size)
                            .putInt(OUTPUT_MISSING, outcome.missing.size)
                            .build(),
                    )
                }
                is FetchOutcome.NoBridge -> {
                    notifyPaused(
                        job.fileName,
                        applicationContext.getString(R.string.novel_download_error_bg_bridge),
                    )
                    Result.failure(
                        Data.Builder()
                            .putString(OUTPUT_FAILURE_MESSAGE, outcome.message)
                            .build(),
                    )
                }
            }
        } catch (e: CancellationException) {
            // Cancelled by the user (Hủy action): keep partial data for resume,
            // do not clean up, do not post a failure notification.
            logger.debug("Novel fetch $jobId cancelled; partial data kept for resume")
            throw e
        } catch (e: Throwable) {
            logger.error("Novel fetch $jobId failed", e)
            runCatching {
                notifyPaused(
                    job.fileName,
                    applicationContext.getString(R.string.novel_download_status_error, "tải chương"),
                )
            }
            Result.failure(
                Data.Builder()
                    .putString(
                        OUTPUT_FAILURE_MESSAGE,
                        applicationContext.getString(R.string.novel_download_status_error, "tải chương"),
                    )
                    .build(),
            )
        } finally {
            // The router holds listeners statically: drop ours, or a dead
            // worker (and its pending state) would be retained forever.
            // Unregistering only touches the router's map — safe on any thread.
            if (::bridge.isInitialized) {
                bridge.unregisterBackgroundRoutedHandler(ROUTED_TYPES, routerListener)
            }
            // Do NOT delete the job dir: chapter files are the resume state.
        }
    }

    /** Installs the bridge (idempotent) and registers the background handler.
     * Runs on the main thread: creating the engine (GeckoRuntime) belongs
     * there, like the rest of Fenix startup. */
    private suspend fun setupBridge() {
        withContext(Dispatchers.Main) {
            val engine = applicationContext.components.core.engine
            bridge = YxBridgeController(engine)
            bridge.registerBackgroundRoutedHandler(ROUTED_TYPES, routerListener)
            val installed = installBridge()
            if (!installed) {
                logger.error("YX Bridge install failed before novel fetch")
                throw NoBridgeException("bridge install failed")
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

    /** Waits for the background page's port (it says `yx.bgReady` on connect
     * and every 15 s after), or throws [NoBridgeException]. */
    private suspend fun waitForBackgroundPort() {
        val deadline = System.currentTimeMillis() + BG_PORT_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (bridge.isBackgroundPortConnected()) {
                return
            }
            delay(PORT_POLL_MS)
        }
        if (!bridge.isBackgroundPortConnected()) {
            throw NoBridgeException("no background port after ${BG_PORT_WAIT_MS}ms")
        }
    }

    private sealed interface FetchOutcome {
        data class Done(
            val fetched: List<Pair<String, String>>,
            val missing: List<Pair<String, String>>,
        ) : FetchOutcome

        data class NoBridge(val message: String) : FetchOutcome
    }

    private suspend fun runFetch(job: NovelFetchJob): FetchOutcome {
        val jobDir = jobDir(job.jobId)
        val chaptersDir = File(jobDir, NovelDownloadController.CHAPTERS_DIR_NAME).apply { mkdirs() }
        try {
            waitForBackgroundPort()
        } catch (e: NoBridgeException) {
            return FetchOutcome.NoBridge(
                applicationContext.getString(R.string.novel_download_error_bg_bridge),
            )
        }

        val fetchedByIndex = ConcurrentHashMap<Int, Pair<String, String>>()
        val missingByIndex = ConcurrentHashMap<Int, Pair<String, String>>()
        job.chapters.forEachIndexed { index, chapter ->
            val file = chapterFile(chaptersDir, index)
            if (file.exists()) {
                fetchedByIndex[index] = chapter.title to file.name
            }
        }
        val total = job.chapters.size
        val doneCount = AtomicInteger(fetchedByIndex.size)
        reportProgress(job, doneCount.get(), total)

        val remaining = job.chapters.mapIndexedNotNull { index, chapter ->
            if (fetchedByIndex.containsKey(index)) null else index to chapter
        }
        val semaphore = Semaphore(PARALLEL_FETCHES)
        coroutineScope {
            remaining.map { (index, chapter) ->
                async {
                    semaphore.withPermit {
                        when (val result = fetchOneChapter(chapter.url)) {
                            is BridgeResult.ChapterResult -> {
                                val file = writeChapterFile(
                                    chaptersDir,
                                    index,
                                    result.text,
                                )
                                fetchedByIndex[index] =
                                    (result.title.ifEmpty { chapter.title }) to file.name
                            }
                            is BridgeResult.Failure -> {
                                missingByIndex[index] = chapter.title to result.code
                                logger.debug("Chapter failed: ${chapter.url} (${result.code})")
                            }
                        }
                        reportProgress(job, doneCount.incrementAndGet(), total)
                    }
                }
            }.awaitAll()
        }

        val fetched = fetchedByIndex.entries.sortedBy { it.key }.map { it.value }
        val missing = missingByIndex.entries.sortedBy { it.key }.map { it.value }
        return FetchOutcome.Done(fetched, missing)
    }

    /**
     * Fetches one chapter through the background page. A lost background
     * port aborts the whole job ([NoBridgeException]) instead of recording
     * the chapter as missing — the job stays resumable and the chapter is
     * re-attempted on resume. A per-chapter failure (timeout, login,
     * HTTP error) is returned normally and recorded as missing.
     */
    private suspend fun fetchOneChapter(url: String): BridgeResult {
        val requestId = bridge.newRequestId()
        val deferred = CompletableDeferred<BridgeResult>()
        pending[requestId] = PendingFetch(deferred)
        val message = JSONObject()
            .put("type", "yx.fetchChapter")
            .put("requestId", requestId)
            .put("url", url)
        if (!bridge.sendBackgroundMessage(message)) {
            pending.remove(requestId)
            throw NoBridgeException("background port lost while fetching $url")
        }
        return try {
            withTimeout(CHAPTER_TIMEOUT_MS) { deferred.await() }
        } catch (e: TimeoutCancellationException) {
            BridgeResult.Failure(CODE_TIMEOUT, "timed out after ${CHAPTER_TIMEOUT_MS}ms")
        } finally {
            pending.remove(requestId)
        }
    }

    private var lastProgressReportMs = 0L
    private var lastProgressDone = -1
    private var lastNotifiedPercent = -1

    private suspend fun reportProgress(job: NovelFetchJob, done: Int, total: Int) {
        val now = SystemClock.elapsedRealtime()
        val percent = if (total > 0) (done * 100 / total) else 0
        // WorkManager progress: throttled (every 10 chapters or 2 s) — the
        // dialog polls it. The foreground notification: on percent change.
        if (done == total || done - lastProgressDone >= 10 || now - lastProgressReportMs >= 2000) {
            lastProgressDone = done
            lastProgressReportMs = now
            setProgressAsync(
                Data.Builder()
                    .putInt(PROGRESS_DONE, done)
                    .putInt(PROGRESS_TOTAL, total)
                    .build(),
            )
        }
        if (percent != lastNotifiedPercent) {
            lastNotifiedPercent = percent
            runCatching { setForeground(createForegroundInfo(job, done, total)) }
        }
    }

    private fun readFetchJob(jobId: String): NovelFetchJob? {
        val manifestFile = File(jobDir(jobId), JOB_MANIFEST_FILE_NAME)
        if (!manifestFile.exists()) {
            return null
        }
        return try {
            NovelFetchJob.fromJson(JSONObject(manifestFile.readText(Charsets.UTF_8)))
        } catch (e: Exception) {
            logger.error("Novel fetch job manifest unreadable: $manifestFile", e)
            null
        }
    }

    private fun jobDir(jobId: String): File =
        File(File(applicationContext.cacheDir, NovelDownloadController.JOB_DIR_NAME), jobId)

    private fun chapterFile(chaptersDir: File, index: Int): File =
        File(chaptersDir, "%04d.txt".format(index))

    /**
     * Writes a chapter file atomically (temp + rename): a chapter file must
     * mean "this chapter is fully fetched", or resume would trust a
     * half-written file from a killed run.
     */
    private fun writeChapterFile(chaptersDir: File, index: Int, text: String): File {
        val file = chapterFile(chaptersDir, index)
        val tmp = File(chaptersDir, "%04d.txt.tmp".format(index))
        OutputStreamWriter(FileOutputStream(tmp), Charsets.UTF_8).use { it.write(text) }
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw IOException("Failed to store chapter $index")
        }
        return file
    }

    /** Final manifest for the assembly worker (same contract as before). */
    private fun writeAssemblyManifest(
        job: NovelFetchJob,
        fetched: List<Pair<String, String>>,
        missing: List<Pair<String, String>>,
    ) {
        val manifest = JSONObject()
            .put("jobId", job.jobId)
            .put("title", job.novelTitle)
            .put("sourceUrl", job.sourceUrl)
            .put("fileName", job.fileName)
            .put(
                "chapters",
                org.json.JSONArray().apply {
                    fetched.forEach { (title, file) ->
                        put(
                            JSONObject().put("title", title)
                                .put("file", "${NovelDownloadController.CHAPTERS_DIR_NAME}/$file"),
                        )
                    }
                },
            )
            .put(
                "missing",
                org.json.JSONArray().apply {
                    missing.forEach { (title, reason) ->
                        put(JSONObject().put("title", title).put("reason", reason))
                    }
                },
            )
        File(jobDir(job.jobId), NovelDownloadController.MANIFEST_FILE_NAME)
            .writeText(manifest.toString(), Charsets.UTF_8)
    }

    private fun enqueueAssemblyWorker(job: NovelFetchJob, assemblyWorkId: UUID) {
        val workRequest = OneTimeWorkRequestBuilder<NovelDownloadWorker>()
            .setId(assemblyWorkId)
            .setInputData(
                Data.Builder()
                    .putString(NovelDownloadWorker.KEY_JOB_ID, job.jobId)
                    .putString(NovelDownloadWorker.KEY_TITLE, job.novelTitle)
                    .putString(NovelDownloadWorker.KEY_FILE_NAME, job.fileName)
                    .build(),
            )
            .addTag(NovelDownloadController.WORK_TAG)
            .addTag(NovelDownloadController.jobTag(job.jobId))
            .build()
        WorkManager.getInstance(applicationContext).enqueue(workRequest)
    }

    private fun createForegroundInfo(job: NovelFetchJob, done: Int, total: Int): ForegroundInfo {
        val notificationManager =
            applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    applicationContext.getString(R.string.novel_download_notification_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        val cancelIntent = Intent(applicationContext, NovelDownloadCancelReceiver::class.java).apply {
            action = NovelDownloadCancelReceiver.ACTION_CANCEL
            putExtra(NovelDownloadCancelReceiver.EXTRA_JOB_ID, job.jobId)
        }
        val cancelPendingIntent = PendingIntent.getBroadcast(
            applicationContext,
            job.jobId.hashCode(),
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(
                applicationContext.getString(
                    R.string.novel_download_notification_downloading,
                    job.fileName,
                ),
            )
            .setContentText(
                applicationContext.getString(
                    R.string.novel_download_notification_progress,
                    done,
                    total,
                ),
            )
            .setProgress(total.coerceAtLeast(1), done, false)
            .setOngoing(true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                applicationContext.getString(R.string.novel_download_notification_cancel),
                cancelPendingIntent,
            )
            .build()
        // ForegroundInfo rejects notification id 0; a hash can be 0.
        val notificationId = job.jobId.hashCode().let { if (it == 0) 1 else it }
        // The 2-arg ForegroundInfo carries type NONE: Android 14+ with
        // targetSdk 34+ REFUSES to start a foreground service with type
        // none (InvalidForegroundServiceTypeException — the app crashed on
        // "Bắt đầu tải", YX-crash.log 2026-12-10 18:26:08). These workers
        // download files, so the type is DATA_SYNC (WorkManager 2.12.0's
        // SystemForegroundService declares no type of its own — the app
        // manifest overrides it to dataSync; see AndroidManifest.xml).
        return ForegroundInfo(
            notificationId,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    private fun notifyPaused(fileName: String, message: String) {
        val notificationManager =
            applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    applicationContext.getString(R.string.novel_download_notification_channel),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(
                applicationContext.getString(
                    R.string.novel_download_notification_paused,
                    fileName,
                ),
            )
            .setContentText(message)
            .setAutoCancel(true)
            .build()
        notificationManager.notify(fileName.hashCode(), notification)
    }

    private sealed interface BridgeResult {
        data class ChapterResult(
            val title: String,
            val text: String,
        ) : BridgeResult

        data class Failure(
            val code: String,
            val message: String,
        ) : BridgeResult
    }

    /** The background bridge is gone: abort the job, keep partial data. */
    private class NoBridgeException(message: String) : Exception(message)

    companion object {
        const val KEY_JOB_ID = "jobId"

        /** File the controller writes before fetching starts. */
        const val JOB_MANIFEST_FILE_NAME = "job-manifest.json"

        const val PROGRESS_DONE = "progressDone"
        const val PROGRESS_TOTAL = "progressTotal"

        /** Output Data on success: the assembly worker's id (for the dialog to poll). */
        const val OUTPUT_ASSEMBLY_WORK_ID = "assemblyWorkId"

        /** Output Data on success: chapters fetched / recorded missing. */
        const val OUTPUT_FETCHED = "fetched"
        const val OUTPUT_MISSING = "missing"

        /** Output Data on failure: user-facing Vietnamese reason. */
        const val OUTPUT_FAILURE_MESSAGE = "failureMessage"

        /** Bridge message types this worker listens for (via the shared router). */
        val ROUTED_TYPES: Set<String> = setOf(
            "yx.chapterChunk",
            "yx.chapterEnd",
            "yx.error",
            "yx.pong",
        )

        /** Chapters fetched at once. 6 keeps a 6,087-chapter novel to minutes
         * without hammering the site (the TOC scan already uses batches of 6). */
        private const val PARALLEL_FETCHES = 6

        private const val CODE_TIMEOUT = "timeout"

        private const val INSTALL_TIMEOUT_MS = 15_000L
        private const val CHAPTER_TIMEOUT_MS = 60_000L
        private const val BG_PORT_WAIT_MS = 30_000L
        private const val PORT_POLL_MS = 500L

        private const val CHANNEL_ID = "yx_novel_downloads"
    }
}
