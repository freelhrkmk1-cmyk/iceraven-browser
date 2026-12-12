/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.novel

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mozilla.components.support.base.log.logger.Logger
import org.mozilla.fenix.R

/**
 * Independent TXT -> EPUB post-processing. This worker only reads the TXT URI
 * the user picked and writes a new EPUB; it never modifies or deletes the TXT
 * and shares no code path with novel scanning/fetching/assembly.
 */
class TxtEpubWorker(
    context: Context,
    workerParameters: WorkerParameters,
) : CoroutineWorker(context, workerParameters) {

    private val logger = Logger("yx-txt-epub")

    override suspend fun doWork(): Result {
        val source = inputData.getString(KEY_SOURCE_URI)?.let { Uri.parse(it) }
            ?: return Result.failure()
        val sourceName = inputData.getString(KEY_SOURCE_NAME) ?: "truyen.txt"
        val baseName = sourceName.substringBeforeLast('.', sourceName).ifBlank { "truyen" }
        var outputUri: Uri? = null
        var legacyFile: File? = null
        return try {
            setForeground(foregroundInfo(sourceName, 0))
            val converted = withContext(Dispatchers.IO) {
                val input = applicationContext.contentResolver.openInputStream(source)
                    ?: error("không mở được file TXT")
                input.use { stream ->
                    val reader = BufferedReader(InputStreamReader(stream, Charsets.UTF_8))
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val uri = insertEpub("$baseName.epub") ?: error("không tạo được file EPUB")
                        outputUri = uri
                        val out = applicationContext.contentResolver.openOutputStream(uri)
                            ?: error("không ghi được file EPUB")
                        out.use { convert(reader, it, baseName, sourceName) }
                    } else {
                        val file = uniqueLegacyFile(baseName)
                        legacyFile = file
                        outputUri = Uri.fromFile(file)
                        FileOutputStream(file).use { convert(reader, it, baseName, sourceName) }
                    }
                }
            }
            val uri = outputUri ?: error("không tạo được file EPUB")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cleared = applicationContext.contentResolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                    null,
                    null,
                ) > 0
                if (!cleared) error("không hiện được file EPUB trong Tải xuống")
            }
            val size = verify(uri)
            if (size <= 0) error("ghi xong nhưng không thấy file EPUB")
            val actualName = displayName(uri) ?: legacyFile?.name ?: "$baseName.epub"
            notify(
                applicationContext.getString(R.string.txt_epub_notification_done, actualName),
                applicationContext.getString(
                    R.string.txt_epub_notification_done_detail,
                    converted.chapters,
                    NovelTextCleaner.formatSize(size),
                ),
                uri,
                success = true,
            )
            Result.success()
        } catch (e: Exception) {
            logger.error("TXT to EPUB conversion failed", e)
            // Remove only our unfinished EPUB entry. The source TXT is never touched.
            outputUri?.let { runCatching { applicationContext.contentResolver.delete(it, null, null) } }
            legacyFile?.let { runCatching { it.delete() } }
            notify(
                applicationContext.getString(R.string.txt_epub_notification_failed, sourceName),
                e.message ?: "lỗi không rõ",
                null,
                success = false,
            )
            Result.failure()
        } finally {
            runCatching {
                applicationContext.contentResolver.releasePersistableUriPermission(
                    source,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }
    }

    private suspend fun convert(
        reader: BufferedReader,
        output: OutputStream,
        baseName: String,
        sourceName: String,
    ): TxtEpubConverter.Result {
        var lastNotified = 0
        return TxtEpubConverter.convert(reader, output, baseName) { chapters ->
            if (chapters == 1 || chapters - lastNotified >= 100) {
                lastNotified = chapters
                // Notification update only; setForeground itself is suspend,
                // so use NotificationManager with the same foreground id.
                notificationManager().notify(NOTIFICATION_ID, progressNotification(sourceName, chapters))
            }
        }
    }

    private fun insertEpub(fileName: String): Uri? {
        // MediaStore makes DISPLAY_NAME unique inside Downloads when a file
        // already exists; the actual name is read back before notifying.
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, "application/epub+zip")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        return applicationContext.contentResolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            values,
        )
    }

    private fun uniqueLegacyFile(baseName: String): File {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        var file = File(dir, "$baseName.epub")
        var suffix = 1
        while (file.exists()) {
            file = File(dir, "$baseName ($suffix).epub")
            suffix++
        }
        return file
    }

    private fun verify(uri: Uri): Long = try {
        applicationContext.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
    } catch (e: Exception) {
        logger.error("Failed to verify EPUB at $uri", e)
        -1L
    }

    private fun displayName(uri: Uri): String? = runCatching {
        applicationContext.contentResolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    private fun notificationManager(): NotificationManager {
        val manager =
            applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    applicationContext.getString(R.string.txt_epub_notification_channel),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
        }
        return manager
    }

    private fun progressNotification(sourceName: String, chapters: Int) =
        NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(applicationContext.getString(R.string.txt_epub_notification_working, sourceName))
            .setContentText(
                if (chapters > 0) {
                    applicationContext.getString(R.string.txt_epub_notification_progress, chapters)
                } else {
                    null
                },
            )
            .setProgress(0, 0, true)
            .setOngoing(true)
            .build()

    private fun foregroundInfo(sourceName: String, chapters: Int): ForegroundInfo {
        notificationManager()
        // 3-arg ForegroundInfo with DATA_SYNC is mandatory on Android 14+
        // (type NONE crashed YX on 2026-12-10). The app manifest already
        // declares FOREGROUND_SERVICE_DATA_SYNC and overrides WorkManager's
        // SystemForegroundService to dataSync.
        return ForegroundInfo(
            NOTIFICATION_ID,
            progressNotification(sourceName, chapters),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    private fun notify(title: String, text: String?, uri: Uri?, success: Boolean) {
        val pendingIntent = uri?.let {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(it, "application/epub+zip")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            PendingIntent.getActivity(
                applicationContext,
                it.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(
                if (success) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error,
            )
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        notificationManager().notify(NOTIFICATION_ID + 1, notification)
    }

    companion object {
        const val KEY_SOURCE_URI = "sourceUri"
        const val KEY_SOURCE_NAME = "sourceName"
        private const val CHANNEL_ID = "yx_txt_epub"
        private const val NOTIFICATION_ID = 7919
    }
}
