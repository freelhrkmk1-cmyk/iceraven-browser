/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.crashes

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.mozilla.fenix.BuildConfig

/**
 * Writes uncaught exceptions to a user-visible log file (Downloads/YX-crash.log)
 * so a crash on a real device can be diagnosed without reproducing it locally.
 *
 * Installed first thing in [org.mozilla.fenix.FenixApplication.onCreate], before
 * the Mozilla crash reporter is set up: the previously installed default handler
 * is captured and chained to, so the normal crash dialog and crash reporting are
 * unaffected — this handler only adds a local log file on top. (The crash
 * reporter installed later wraps this handler and calls it from a `finally`
 * block, so the log is written before the process is killed.)
 *
 * Appending through MediaStore has no reliable append mode, so the approach is
 * read → append in memory → trim to the size cap → rewrite the whole file. The
 * file is capped at [MAX_LOG_BYTES], so a rewrite stays cheap.
 *
 * The handler must never itself throw: the logging body is guarded and any
 * failure is swallowed, so a broken log writer can never hide or replace the
 * real crash report. It is also guarded against re-entrancy: if the handler
 * itself crashes while logging, the log step is skipped and the chained
 * handler still runs.
 */
class YxCrashLogHandler(
    private val context: Context,
    private val previousHandler: Thread.UncaughtExceptionHandler?,
) : Thread.UncaughtExceptionHandler {

    @Volatile
    private var handlingCrash = false

    @Suppress("TooGenericExceptionCaught")
    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        if (!handlingCrash) {
            handlingCrash = true
            try {
                appendCrashEntry(thread, throwable)
            } catch (ignored: Throwable) {
                // Deliberately swallowed: writing the log must never interfere
                // with the crash being reported through the chained handler.
            } finally {
                handlingCrash = false
            }
        }
        // Always chain: the previous handler shows the crash dialog / kills
        // the process, exactly as it would without this handler installed.
        previousHandler?.uncaughtException(thread, throwable)
    }

    private fun appendCrashEntry(thread: Thread, throwable: Throwable) {
        val entry = buildCrashEntry(thread, throwable)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appendViaMediaStore(entry)
        } else {
            appendViaLegacyFile(entry)
        }
    }

    private fun buildCrashEntry(thread: Thread, throwable: Throwable): String {
        val timestamp = SimpleDateFormat(TIMESTAMP_PATTERN, Locale.US).format(Date())
        val stackTrace = Log.getStackTraceString(throwable)
        return buildString {
            append(SEPARATOR)
            append("YX ")
            append(BuildConfig.VERSION_NAME)
            append(" (")
            append(BuildConfig.VERSION_CODE)
            append(") — ")
            append(timestamp)
            append(" — thread: ")
            append(thread.name)
            append('\n')
            append(stackTrace)
        }
    }

    private fun appendViaMediaStore(entry: String) {
        val resolver = context.applicationContext.contentResolver
        val existingUri = findExistingLogFile(resolver)
        val existingText = existingUri?.let { readExistingText(resolver, it) } ?: ""
        val newText = composeLogText(existingText, entry)
        if (existingUri != null) {
            // openOutputStream(uri) opens in "w" mode: it truncates, then writes
            // the whole (trimmed) log back. See the class doc for why we rewrite
            // the file instead of appending through MediaStore.
            resolver.openOutputStream(existingUri)?.use { stream ->
                stream.write(newText.toByteArray(Charsets.UTF_8))
            }
        } else {
            insertNewLogFile(resolver, newText)
        }
    }

    @Suppress("DEPRECATION")
    private fun appendViaLegacyFile(entry: String) {
        val downloadsDir =
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val file = File(downloadsDir, FILE_NAME)
        val existingText = if (file.exists()) file.readText(Charsets.UTF_8) else ""
        file.parentFile?.mkdirs()
        file.writeText(composeLogText(existingText, entry), Charsets.UTF_8)
    }

    private fun findExistingLogFile(resolver: ContentResolver): Uri? {
        val projection = arrayOf(MediaStore.Downloads._ID)
        val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ?"
        val selectionArgs = arrayOf(FILE_NAME)
        val sortOrder = "${MediaStore.Downloads.DATE_MODIFIED} DESC"
        resolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            sortOrder,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                return ContentUris.withAppendedId(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    cursor.getLong(idColumn),
                )
            }
        }
        return null
    }

    @Suppress("TooGenericExceptionCaught")
    private fun readExistingText(resolver: ContentResolver, uri: Uri): String {
        return try {
            resolver.openInputStream(uri)?.use { stream ->
                stream.readBytes().toString(Charsets.UTF_8)
            } ?: ""
        } catch (ignored: Exception) {
            // A partially written or unreadable log is not fatal: start fresh.
            ""
        }
    }

    /**
     * Creates the log file in Downloads. Same IS_PENDING pattern as
     * [org.mozilla.fenix.novel.NovelDownloadWorker]: the entry stays hidden
     * until the write finishes, then the pending flag is cleared. A failed
     * write deletes the half-written entry so a later crash can retry cleanly.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun insertNewLogFile(resolver: ContentResolver, text: String) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, FILE_NAME)
            put(MediaStore.Downloads.MIME_TYPE, MIME_TYPE_TEXT)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
        try {
            val stream = resolver.openOutputStream(uri)
            if (stream == null) {
                resolver.delete(uri, null, null)
                return
            }
            stream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                null,
                null,
            )
        } catch (ignored: Exception) {
            resolver.delete(uri, null, null)
        }
    }

    /**
     * Builds the full file content: the Vietnamese header on top, then the old
     * entries plus the new one, trimmed so the whole file stays within the cap.
     * The header is re-added after trimming so it is never trimmed away.
     */
    private fun composeLogText(existingText: String, entry: String): String {
        val body = existingText.removePrefix(HEADER)
        val maxBodyBytes = MAX_LOG_BYTES - HEADER.toByteArray(Charsets.UTF_8).size
        return HEADER + trimToMaxSize(body + entry, maxBodyBytes)
    }

    /**
     * Drops the oldest whole lines until [text] fits in [maxBytes] (UTF-8).
     * A single line longer than the cap is cut to its tail.
     */
    private fun trimToMaxSize(text: String, maxBytes: Int): String {
        var trimmed = text
        while (trimmed.toByteArray(Charsets.UTF_8).size > maxBytes) {
            val newlineIndex = trimmed.indexOf('\n')
            if (newlineIndex < 0) {
                return trimmed.takeLast(maxBytes / MAX_BYTES_PER_CHAR)
            }
            trimmed = trimmed.substring(newlineIndex + 1)
        }
        return trimmed
    }

    companion object {
        /**
         * Installs the crash-log handler as the default uncaught-exception
         * handler, capturing the previously installed handler so it still runs
         * afterwards. Call this first in Application.onCreate, before any other
         * initialization, so crashes during startup are recorded too.
         */
        fun install(context: Context) {
            val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler(YxCrashLogHandler(context, previousHandler))
        }

        private const val FILE_NAME = "YX-crash.log"
        private const val MIME_TYPE_TEXT = "text/plain"
        private const val TIMESTAMP_PATTERN = "yyyy-MM-dd HH:mm:ss"

        /** Keep roughly the last 200 KB of crashes; older entries are dropped. */
        private const val MAX_LOG_BYTES = 200 * 1024

        /** A UTF-8 encoded char is at most 4 bytes; used to cut an over-long line safely. */
        private const val MAX_BYTES_PER_CHAR = 4

        private const val SEPARATOR =
            "================================================================================\n"

        /**
         * Human-readable note at the top of the log file, in Vietnamese, telling
         * the user where the file is and what to do with it.
         */
        private const val HEADER = """File ghi lỗi của trình duyệt YX.
Nếu app bị văng (tự thoát), gửi file này cho Dĩnh Tỷ để sửa lỗi.
File nằm ở: Bộ nhớ trong / Download / YX-crash.log

"""
    }
}
