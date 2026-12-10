/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.novel

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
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
import androidx.work.WorkerParameters
import java.io.File
import java.io.FileOutputStream
import mozilla.components.support.base.log.logger.Logger
import org.json.JSONObject
import org.mozilla.fenix.R

/**
 * Background worker that turns a fetched novel job into the final TXT file.
 *
 * Input ([androidx.work.Data], keys below): the job id, novel title, and output file name.
 * Everything else comes from the job's cache dir (`cacheDir/novel/<jobId>/manifest.json`,
 * written by [NovelDownloadController]) and from [NovelAdKeywordsRepository].
 *
 * Steps: read the manifest → clean every chapter with the user's ad keywords →
 * assemble one UTF-8 TXT → write it to Downloads via MediaStore (same pattern as
 * `QRCodeDownloader`) → delete the job's temp files → post a completion notification.
 *
 * Runs on WorkManager so the file work survives the user leaving the dialog. It does
 * NOT fetch chapters itself: chapter fetching needs the tab's logged-in Gecko session,
 * which only the content script has — that part stays in [NovelDownloadController].
 */
class NovelDownloadWorker(
    context: Context,
    workerParameters: WorkerParameters,
) : CoroutineWorker(context, workerParameters) {

    private val logger = Logger("yx-novel-worker")

    override suspend fun doWork(): Result {
        val jobId = inputData.getString(KEY_JOB_ID) ?: return Result.failure()
        val title = inputData.getString(KEY_TITLE) ?: jobId
        val fileName = inputData.getString(KEY_FILE_NAME) ?: NovelTextCleaner.sanitizeFileName(title)
        return try {
            val result = assembleAndSave(jobId, title, fileName)
            if (result.uri != null && result.bytesWritten > 0) {
                notifyFinished(fileName, result.uri, success = true)
                Result.success(
                    androidx.work.Data.Builder()
                        .putString(OUTPUT_URI, result.uri.toString())
                        .putLong(OUTPUT_BYTES, result.bytesWritten)
                        .build(),
                )
            } else {
                val message = result.failureMessage
                    ?: applicationContext.getString(R.string.novel_download_status_error, "ghép file")
                notifyFinished(fileName, null, success = false)
                Result.failure(
                    androidx.work.Data.Builder()
                        .putString(OUTPUT_FAILURE_MESSAGE, message)
                        .build(),
                )
            }
        } catch (e: Exception) {
            logger.error("Failed to assemble novel TXT for job $jobId", e)
            notifyFinished(fileName, null, success = false)
            Result.failure(
                androidx.work.Data.Builder()
                    .putString(
                        OUTPUT_FAILURE_MESSAGE,
                        applicationContext.getString(R.string.novel_download_error_save_failed, "lỗi không rõ"),
                    )
                    .build(),
            )
        } finally {
            // Only delete temp files when the work actually finished (success
            // or final failure). When WorkManager stopped us (cancelled by the
            // user mid-assembly), the job dir must survive: it is the resume
            // state (chapter files + fetch manifest), and deleting it would
            // force a full re-download. Same pattern as MediaDownloadWorker.
            if (!isStopped) {
                deleteJobDir(jobId)
            }
        }
    }

    /**
     * Result of [assembleAndSave]. [uri] is non-null only when the TXT was
     * written AND re-opened afterwards and confirmed present and non-empty —
     * a MediaStore insert can report success while the file never becomes
     * visible in Downloads, and the dialog must never claim "Đã lưu" for a
     * file that is not really there (2026-12-10: dialog said saved, Downloads
     * was empty). [failureMessage] is a user-facing Vietnamese reason when
     * [uri] is null.
     */
    private data class AssembleResult(
        val uri: Uri?,
        val bytesWritten: Long,
        val failureMessage: String?,
    )

    private fun assembleAndSave(jobId: String, title: String, fileName: String): AssembleResult {
        val jobDir = File(File(applicationContext.cacheDir, NovelDownloadController.JOB_DIR_NAME), jobId)
        val manifestFile = File(jobDir, NovelDownloadController.MANIFEST_FILE_NAME)
        if (!manifestFile.exists()) {
            logger.error("Novel job manifest missing: $manifestFile")
            return AssembleResult(
                uri = null,
                bytesWritten = 0,
                failureMessage = applicationContext.getString(
                    R.string.novel_download_error_save_failed,
                    "file tạm bị mất",
                ),
            )
        }
        val manifest = JSONObject(manifestFile.readText(Charsets.UTF_8))
        val keywords = NovelAdKeywordsRepository(applicationContext).getKeywords()

        val chapters = ArrayList<Pair<String, String>>()
        val chaptersArray = manifest.optJSONArray("chapters")
        val total = chaptersArray?.length() ?: 0
        if (chaptersArray != null) {
            for (i in 0 until chaptersArray.length()) {
                val item = chaptersArray.optJSONObject(i) ?: continue
                val chapterFile = File(jobDir, item.optString("file", ""))
                if (!chapterFile.exists()) {
                    continue
                }
                val cleaned = NovelTextCleaner.cleanChapter(
                    chapterFile.readText(Charsets.UTF_8),
                    keywords,
                )
                chapters.add(item.optString("title", "") to cleaned)
                setProgressAsync(
                    androidx.work.Data.Builder()
                        .putInt(PROGRESS_DONE, i + 1)
                        .putInt(PROGRESS_TOTAL, total)
                        .build(),
                )
            }
        }
        if (chapters.isEmpty()) {
            logger.error("Novel job $jobId has no readable chapters")
            return AssembleResult(
                uri = null,
                bytesWritten = 0,
                failureMessage = applicationContext.getString(
                    R.string.novel_download_error_save_failed,
                    "không đọc được chương nào",
                ),
            )
        }

        val missing = ArrayList<Pair<String, String>>()
        manifest.optJSONArray("missing")?.let { missingArray ->
            for (i in 0 until missingArray.length()) {
                val item = missingArray.optJSONObject(i) ?: continue
                missing.add(item.optString("title", "") to item.optString("reason", ""))
            }
        }

        val txt = NovelTextCleaner.assembleTxt(title, chapters, missing)
        val bytes = txt.toByteArray(Charsets.UTF_8)

        val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveToMediaStoreDownloads(fileName, bytes)
        } else {
            saveToLegacyDownloads(fileName, bytes)
        }
        if (uri == null) {
            return AssembleResult(
                uri = null,
                bytesWritten = 0,
                failureMessage = applicationContext.getString(
                    R.string.novel_download_error_save_failed,
                    "không ghi được file",
                ),
            )
        }
        // Verify the write: re-open the entry we just wrote and confirm it is
        // really there and non-empty before reporting success.
        val verifiedSize = verifyWrittenFile(uri)
        if (verifiedSize <= 0) {
            logger.error("Novel TXT at $uri did not verify after write (size=$verifiedSize)")
            runCatching { applicationContext.contentResolver.delete(uri, null, null) }
            return AssembleResult(
                uri = null,
                bytesWritten = 0,
                failureMessage = applicationContext.getString(
                    R.string.novel_download_error_save_failed,
                    "ghi xong nhưng không thấy file",
                ),
            )
        }
        return AssembleResult(uri = uri, bytesWritten = verifiedSize, failureMessage = null)
    }

    /**
     * Re-opens a just-written Downloads entry and returns its size in bytes,
     * or -1 when it cannot be opened or is empty. A MediaStore write can look
     * successful while the file never lands in Downloads — this is what
     * separates a real "Đã lưu" from a false one.
     */
    private fun verifyWrittenFile(uri: Uri): Long {
        return try {
            applicationContext.contentResolver.openFileDescriptor(uri, "r")?.use {
                it.statSize
            } ?: -1L
        } catch (e: Exception) {
            logger.error("Failed to verify novel TXT at $uri", e)
            -1L
        }
    }

    private fun saveToMediaStoreDownloads(fileName: String, bytes: ByteArray): Uri? {
        val contentResolver = applicationContext.contentResolver
        val contentValues = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
            ?: return null
        val written = try {
            val stream = contentResolver.openOutputStream(uri)
            if (stream == null) {
                -1
            } else {
                stream.use { it.write(bytes) }
                bytes.size
            }
        } catch (e: Exception) {
            logger.error("Failed to write novel TXT to $uri", e)
            -1
        }
        if (written < 0 || !contentResolver.clearPendingFlag(uri)) {
            contentResolver.delete(uri, null, null)
            return null
        }
        return uri
    }

    private fun saveToLegacyDownloads(fileName: String, bytes: ByteArray): Uri? {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val file = File(downloadsDir, fileName)
        return try {
            FileOutputStream(file).use { it.write(bytes) }
            Uri.fromFile(file)
        } catch (e: Exception) {
            logger.error("Failed to write novel TXT to $file", e)
            file.delete()
            null
        }
    }

    private fun deleteJobDir(jobId: String) {
        val jobDir = File(File(applicationContext.cacheDir, NovelDownloadController.JOB_DIR_NAME), jobId)
        if (jobDir.exists()) {
            jobDir.deleteRecursively()
        }
    }

    private fun notifyFinished(fileName: String, uri: Uri?, success: Boolean) {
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
        val intent = uri?.let {
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(it, "text/plain")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        val pendingIntent = intent?.let {
            PendingIntent.getActivity(
                applicationContext,
                fileName.hashCode(),
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(
                applicationContext.getString(
                    if (success) {
                        R.string.novel_download_notification_done
                    } else {
                        R.string.novel_download_notification_failed
                    },
                    fileName,
                ),
            )
            .setContentText(
                if (success) {
                    applicationContext.getString(R.string.novel_download_status_done, fileName)
                } else {
                    null
                },
            )
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        notificationManager.notify(fileName.hashCode(), notification)
    }

    companion object {
        const val KEY_JOB_ID = "jobId"
        const val KEY_TITLE = "title"
        const val KEY_FILE_NAME = "fileName"

        const val PROGRESS_DONE = "progressDone"
        const val PROGRESS_TOTAL = "progressTotal"

        /** Output Data on success: the MediaStore Uri of the saved TXT. */
        const val OUTPUT_URI = "outputUri"

        /** Output Data on success: verified size in bytes of the saved TXT. */
        const val OUTPUT_BYTES = "outputBytes"

        /** Output Data on failure: user-facing Vietnamese reason. */
        const val OUTPUT_FAILURE_MESSAGE = "failureMessage"

        private const val CHANNEL_ID = "yx_novel_downloads"
    }
}

/** Marks a MediaStore Downloads entry visible (IS_PENDING = 0). Same pattern as QRCodeDownloader. */
private fun ContentResolver.clearPendingFlag(uri: Uri): Boolean {
    val cleared = update(
        uri,
        ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
        null,
        null,
    ) > 0
    return cleared
}
