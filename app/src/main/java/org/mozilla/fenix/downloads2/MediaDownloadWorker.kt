/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.downloads2

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.pm.ServiceInfo
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mozilla.components.support.base.log.logger.Logger
import org.json.JSONObject
import org.mozilla.fenix.R

/**
 * Background worker that downloads one media file and publishes it to Downloads.
 *
 * Input ([androidx.work.Data], keys below): the job id. Everything else comes from
 * the job's cache dir (`cacheDir/downloads2/<jobId>/manifest.json`, written by
 * [MediaCaptureController]).
 *
 * Steps:
 * 1. DIRECT source → [SegmentedDownloader] (multi-segment Range download, resumable).
 *    YTDLP source → [YtDlpClient.download] (handles DASH/HLS/blob links, merges
 *    video+audio via its bundled ffmpeg as a remux).
 * 2. If the result is a video taller than 360p and the job asked for it, convert to
 *    360p H.265 with [MediaTranscoder]. A failed conversion keeps the original file.
 * 3. Publish to Downloads via MediaStore (same pattern as the novel TXT worker).
 * 4. Post a completion notification; delete the job's temp files.
 *
 * Pause / resume: pausing cancels this work (WorkManager). Partial data is kept —
 * segment state for DIRECT, `.part` files for YTDLP — and a re-enqueue with the
 * same job id resumes from it. The job dir is therefore only deleted on success
 * or on a final (non-cancelled) failure.
 *
 * Runs on WorkManager so the download survives the user leaving the dialog. The
 * dialog polls [androidx.work.WorkInfo] (like the novel controller) for progress.
 */
class MediaDownloadWorker(
    context: Context,
    workerParameters: WorkerParameters,
) : CoroutineWorker(context, workerParameters) {

    private val logger = Logger("yx-media-worker")

    override suspend fun doWork(): Result {
        val jobId = inputData.getString(KEY_JOB_ID) ?: return Result.failure()
        return try {
            setForeground(createForegroundInfo(jobId, 0, -1L, -1L))
            val job = readManifest(jobId) ?: return Result.failure().also {
                notifyFinished(jobId, null, null, success = false)
            }
            val downloaded = download(jobId, job)
            if (downloaded == null) {
                if (isStopped) {
                    // Paused by the user (WorkManager stopped us): no failure notification,
                    // partial data is kept for resume (see the finally block below).
                    return Result.success()
                }
                notifyFinished(jobId, job.fileName, null, success = false)
                return Result.failure()
            }
            val (finalFile, converted) = maybeConvert(jobId, job, downloaded)
            val uri = publishToDownloads(job, finalFile)
            if (uri != null) {
                setProgressAsync(
                    Data.Builder()
                        .putInt(PROGRESS_PERMILLE, 1000)
                        .putLong(PROGRESS_DOWNLOADED, finalFile.length())
                        .putLong(PROGRESS_TOTAL, finalFile.length())
                        .putBoolean(OUTPUT_CONVERTED, converted)
                        .build(),
                )
                notifyFinished(jobId, job.fileName, uri, success = true, converted = converted)
                Result.success(
                    Data.Builder().putBoolean(OUTPUT_CONVERTED, converted).build(),
                )
            } else {
                notifyFinished(jobId, job.fileName, null, success = false)
                Result.failure()
            }
        } catch (e: CancellationException) {
            // Paused/cancelled by the user: keep partial data for resume, do not clean up.
            logger.debug("Media download $jobId cancelled (pause); partial data kept for resume")
            YtDlpClient.cancelActive()
            throw e
        } catch (e: Throwable) {
            // Any failure — including Errors from the yt-dlp / transcode path —
            // is a clean worker failure with a notification, never a crash.
            logger.error("Media download $jobId failed", e)
            runCatching { notifyFinished(jobId, null, null, success = false) }
            Result.failure()
        } finally {
            // Only delete temp files when the work actually finished (success or final
            // failure). When WorkManager stopped us (pause), the job dir must survive.
            if (!isStopped) {
                deleteJobDir(jobId)
            }
        }
    }

    private suspend fun download(jobId: String, job: MediaDownloadJob): File? {
        val jobDir = jobDir(jobId)
        val targetFile = File(jobDir, "download.${job.ext}")
        return when (job.source) {
            MediaDownloadSource.DIRECT -> {
                SegmentedDownloader().download(job.mediaUrl, targetFile, jobDir) { done, total ->
                    reportProgress(done, total)
                }
            }
            MediaDownloadSource.YTDLP -> {
                withContext(Dispatchers.IO) {
                    // Extract from the MEDIA url when it is a real http(s) URL
                    // (manifest / direct file found by the scan) — the page URL
                    // is only the fallback for blob: media on hosts yt-dlp can
                    // extract (YouTube / TikTok / Facebook). Downloading with
                    // the page URL unconditionally made every non-hard host
                    // fail: yt-dlp cannot extract e.g. hoathinh3d.si pages
                    // even when getFormats already succeeded on the manifest.
                    val extractUrl = when {
                        job.mediaUrl.startsWith("http") -> job.mediaUrl
                        job.pageUrl.isNotEmpty() -> job.pageUrl
                        else -> job.mediaUrl
                    }
                    YtDlpClient.download(
                        context = applicationContext,
                        extractUrl = extractUrl,
                        formatSelector = job.ytDlpFormatId ?: "best",
                        outputDir = jobDir,
                        outputName = "download",
                        onProgress = { permille ->
                            setProgressAsync(
                                Data.Builder()
                                    .putInt(PROGRESS_PERMILLE, permille)
                                    .putLong(PROGRESS_DOWNLOADED, -1L)
                                    .putLong(PROGRESS_TOTAL, -1L)
                                    .build(),
                            )
                        },
                    )
                }
            }
        }
    }

    /** 720p (or taller) video → 360p H.265; anything else (or a failed conversion) stays as-is. */
    private suspend fun maybeConvert(
        jobId: String,
        job: MediaDownloadJob,
        downloaded: File,
    ): Pair<File, Boolean> {
        if (!job.convertTo360p) {
            return downloaded to false
        }
        val height = try {
            MediaTranscoder.videoHeight(downloaded)
        } catch (e: Throwable) {
            0
        }
        if (height <= MediaTranscoder.TARGET_HEIGHT) {
            return downloaded to false
        }
        val convertedFile = File(jobDir(jobId), "converted.mp4")
        val ok = try {
            MediaTranscoder.convertTo360pH265(applicationContext, downloaded, convertedFile)
        } catch (e: Throwable) {
            logger.error("360p conversion failed for ${job.fileName}", e)
            false
        }
        if (!ok) {
            logger.debug("Keeping original ${height}p file for ${job.fileName} (no HEVC encoder?)")
            convertedFile.delete()
            return downloaded to false
        }
        downloaded.delete()
        return convertedFile to true
    }

    private fun publishToDownloads(job: MediaDownloadJob, file: File): Uri? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return saveToMediaStoreDownloads(job, file)
        }
        return saveToLegacyDownloads(job, file)
    }

    private fun saveToMediaStoreDownloads(job: MediaDownloadJob, file: File): Uri? {
        val contentResolver = applicationContext.contentResolver
        val contentValues = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, job.fileName)
            put(MediaStore.Downloads.MIME_TYPE, mimeTypeFor(job.fileName))
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
            ?: return null
        val written = try {
            val stream = contentResolver.openOutputStream(uri)
            if (stream == null) {
                -1L
            } else {
                stream.use { out -> file.inputStream().use { input -> input.copyTo(out) } }
                file.length()
            }
        } catch (e: Exception) {
            logger.error("Failed to write ${job.fileName} to $uri", e)
            -1L
        }
        if (written < 0 || !contentResolver.clearPendingFlag(uri)) {
            contentResolver.delete(uri, null, null)
            return null
        }
        // Same lesson as the novel TXT save (2026-12-10: dialog said saved,
        // Downloads was empty): re-open the entry and confirm it is really
        // there and non-empty before claiming success.
        val verifiedSize = try {
            contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
        } catch (e: Exception) {
            logger.error("Failed to verify ${job.fileName} at $uri", e)
            -1L
        }
        if (verifiedSize <= 0) {
            logger.error("Downloaded file at $uri did not verify after write (size=$verifiedSize)")
            contentResolver.delete(uri, null, null)
            return null
        }
        return uri
    }

    private fun saveToLegacyDownloads(job: MediaDownloadJob, file: File): Uri? {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val target = File(downloadsDir, job.fileName)
        return try {
            file.copyTo(target, overwrite = true)
            Uri.fromFile(target)
        } catch (e: Exception) {
            logger.error("Failed to write ${job.fileName} to $target", e)
            target.delete()
            null
        }
    }

    private fun reportProgress(done: Long, total: Long) {
        val permille = if (total > 0) ((done * 1000) / total).toInt().coerceIn(0, 1000) else 0
        setProgressAsync(
            Data.Builder()
                .putInt(PROGRESS_PERMILLE, permille)
                .putLong(PROGRESS_DOWNLOADED, done)
                .putLong(PROGRESS_TOTAL, total)
                .build(),
        )
    }

    private fun readManifest(jobId: String): MediaDownloadJob? {
        val manifestFile = File(jobDir(jobId), MANIFEST_FILE_NAME)
        if (!manifestFile.exists()) {
            logger.error("Media job manifest missing: $manifestFile")
            return null
        }
        return try {
            MediaDownloadJob.fromJson(JSONObject(manifestFile.readText(Charsets.UTF_8)))
        } catch (e: Exception) {
            logger.error("Media job manifest unreadable: $manifestFile", e)
            null
        }
    }

    private fun jobDir(jobId: String): File =
        File(File(applicationContext.cacheDir, JOB_DIR_NAME), jobId)

    private fun deleteJobDir(jobId: String) {
        val dir = jobDir(jobId)
        if (dir.exists()) {
            dir.deleteRecursively()
        }
    }

    private fun createForegroundInfo(
        jobId: String,
        progressPermille: Int,
        downloaded: Long,
        total: Long,
    ): ForegroundInfo {
        val notificationManager =
            applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    applicationContext.getString(R.string.media_download_notification_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        val title = applicationContext.getString(R.string.media_download_notification_downloading)
        val text = if (total > 0) {
            applicationContext.getString(
                R.string.media_download_notification_progress,
                YtDlpClient.formatSize(downloaded),
                YtDlpClient.formatSize(total),
            )
        } else {
            null
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(1000, progressPermille, total <= 0)
            .setOngoing(true)
            .build()
        // ForegroundInfo rejects notification id 0; a hash can be 0.
        val notificationId = jobId.hashCode().let { if (it == 0) 1 else it }
        // The 2-arg ForegroundInfo carries type NONE: Android 14+ with
        // targetSdk 34+ REFUSES to start a foreground service with type
        // none (InvalidForegroundServiceTypeException — same crash as
        // NovelFetchWorker on "Bắt đầu tải", YX-crash.log 2026-12-10
        // 18:26:08). This worker downloads files, so the type is DATA_SYNC
        // (WorkManager 2.12.0's SystemForegroundService declares no type of
        // its own — the app manifest overrides it to dataSync).
        return ForegroundInfo(
            notificationId,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    private fun notifyFinished(
        jobId: String,
        fileName: String?,
        uri: Uri?,
        success: Boolean,
        converted: Boolean = false,
    ) {
        val notificationManager =
            applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    applicationContext.getString(R.string.media_download_notification_channel),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
        }
        val name = fileName ?: jobId
        val mime = mimeTypeFor(name)
        val intent = uri?.let {
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(it, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        val pendingIntent = intent?.let {
            PendingIntent.getActivity(
                applicationContext,
                name.hashCode(),
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(
                if (success) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error,
            )
            .setContentTitle(
                applicationContext.getString(
                    if (success) {
                        R.string.media_download_notification_done
                    } else {
                        R.string.media_download_notification_failed
                    },
                    name,
                ),
            )
            .setContentText(
                if (success && !converted) {
                    applicationContext.getString(R.string.media_download_notification_kept_original)
                } else {
                    null
                },
            )
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        notificationManager.notify(name.hashCode(), notification)
    }

    companion object {
        const val KEY_JOB_ID = "jobId"

        const val PROGRESS_PERMILLE = "progressPermille"
        const val PROGRESS_DOWNLOADED = "progressDownloaded"
        const val PROGRESS_TOTAL = "progressTotal"
        const val OUTPUT_CONVERTED = "converted"

        const val JOB_DIR_NAME = "downloads2"
        const val MANIFEST_FILE_NAME = "manifest.json"

        private const val CHANNEL_ID = "yx_media_downloads"
    }
}

/** Marks a MediaStore Downloads entry visible (IS_PENDING = 0). Same pattern as the novel worker. */
private fun ContentResolver.clearPendingFlag(uri: Uri): Boolean {
    val cleared = update(
        uri,
        ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
        null,
        null,
    ) > 0
    return cleared
}

/** MIME type by file extension for the Downloads entry / view intent. */
internal fun mimeTypeFor(fileName: String): String {
    return when (fileName.substringAfterLast('.', "").lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "mov" -> "video/quicktime"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        "ogg", "opus" -> "audio/ogg"
        "aac" -> "audio/aac"
        else -> "application/octet-stream"
    }
}
