/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.wallpapers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.mozilla.fenix.wallpapers.Wallpaper.Companion.getLocalPath

/**
 * Saves a user-picked image as the custom wallpaper.
 *
 * The image is decoded once (subsampled so its longest edge is at most [MAX_DIMENSION_PX]) and
 * then written into internal storage in the same layout the wallpaper feature already uses for
 * downloaded wallpapers: `wallpapers/custom/portrait.png`, `wallpapers/custom/landscape.png` and
 * `wallpapers/custom/thumbnail.png`. The same full-size image is used for both orientations; the
 * home screen crops it to the display, so one copy per orientation is enough. No storage
 * permission is needed to read the image: it arrives through the system image picker as a
 * content [Uri].
 *
 * @param context Used to resolve the picked image [Uri] through the content resolver.
 * @param storageRootDirectory The top level app-local storage directory (usually `context.filesDir`).
 * @param coroutineDispatcher Dispatcher used to execute suspending functions. Default parameter should likely be
 *   used except for when under test.
 */
class CustomWallpaperManager(
    private val context: Context,
    private val storageRootDirectory: File,
    private val coroutineDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /**
     * Copy the image at [uri] into internal storage as the custom wallpaper.
     *
     * @return True if all three wallpaper files were written, false otherwise. A failed save
     *   removes any partially written files so a broken custom wallpaper can never be selected.
     */
    suspend fun saveCustomWallpaper(uri: Uri): Boolean =
        withContext(coroutineDispatcher) {
            val bitmap = decodeSampledBitmap(uri) ?: return@withContext false
            try {
                writeBitmap(bitmap, Wallpaper.ImageType.Portrait)
                writeBitmap(bitmap, Wallpaper.ImageType.Landscape)
                writeThumbnail(bitmap)
                true
            } catch (_: Exception) {
                deleteCustomWallpaperFiles()
                false
            } finally {
                bitmap.recycle()
            }
        }

    /** Checks whether a saved custom wallpaper exists on disk. */
    fun customWallpaperExists(): Boolean =
        Wallpaper.ImageType.entries.all { type ->
            File(storageRootDirectory, getLocalPath(Wallpaper.CUSTOM, type)).exists()
        }

    private fun decodeSampledBitmap(uri: Uri): Bitmap? {
        val bounds =
            BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { input ->
            BitmapFactory.decodeStream(input, null, bounds)
        }
        val longestEdge = maxOf(bounds.outWidth, bounds.outHeight)
        if (longestEdge <= 0) return null

        var sampleSize = 1
        while (longestEdge / sampleSize > MAX_DIMENSION_PX) sampleSize *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return context.contentResolver.openInputStream(uri)?.use { input ->
            BitmapFactory.decodeStream(input, null, options)
        }
    }

    private fun writeBitmap(bitmap: Bitmap, imageType: Wallpaper.ImageType) {
        val file = File(storageRootDirectory, getLocalPath(Wallpaper.CUSTOM, imageType))
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { output ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        }
    }

    private fun writeThumbnail(bitmap: Bitmap) {
        val thumbnailHeight =
            (THUMBNAIL_WIDTH_PX * bitmap.height.toFloat() / bitmap.width.toFloat()).toInt()
        val thumbnail =
            Bitmap.createScaledBitmap(bitmap, THUMBNAIL_WIDTH_PX, thumbnailHeight, true)
        try {
            writeBitmap(thumbnail, Wallpaper.ImageType.Thumbnail)
        } finally {
            thumbnail.recycle()
        }
    }

    private fun deleteCustomWallpaperFiles() {
        Wallpaper.ImageType.entries.forEach { type ->
            File(storageRootDirectory, getLocalPath(Wallpaper.CUSTOM, type)).delete()
        }
    }

    companion object {
        /** Longest edge, in pixels, a saved custom wallpaper is downscaled to. */
        private const val MAX_DIMENSION_PX = 1920

        /** Width, in pixels, of the saved custom wallpaper thumbnail. */
        private const val THUMBNAIL_WIDTH_PX = 480
    }
}
