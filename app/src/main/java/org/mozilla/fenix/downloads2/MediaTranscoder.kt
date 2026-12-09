/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.downloads2

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.File
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import mozilla.components.support.base.log.logger.Logger

/**
 * Video conversion with Media3 Transformer (Apache 2.0, hardware codecs).
 *
 * YX rule: after a download, if the video is taller than 360p it is converted to
 * 360p H.265 (HEVC) — light and clear, per Li's preference. The conversion keeps
 * the source aspect ratio (height 360, width derived, both even). If the device
 * has no HEVC encoder the conversion fails and the caller keeps the original file
 * (reported honestly, never silently replaced with a broken file).
 *
 * Merging separate video+audio streams is NOT done here: yt-dlp's bundled ffmpeg
 * already remuxes (no re-encode) when it downloads `video+bestaudio`, so by the
 * time a file reaches this class it is a single complete file.
 */
object MediaTranscoder {
    private val logger = Logger("yx-media-transcode")

    const val TARGET_HEIGHT = 360

    /** Video height in pixels, or 0 when the file has no video track / is unreadable. */
    fun videoHeight(file: File): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        } catch (e: Exception) {
            logger.debug("Cannot read video height of ${file.name}", e)
            0
        } finally {
            try {
                retriever.release()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    /** Video width in pixels, or 0 when unknown. */
    fun videoWidth(file: File): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
        } catch (e: Exception) {
            0
        } finally {
            try {
                retriever.release()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    /**
     * Converts [input] to 360p H.265 in [output]. Returns true only when [output]
     * exists and is non-empty. The caller keeps [input] when this returns false.
     */
    suspend fun convertTo360pH265(context: Context, input: File, output: File): Boolean {
        val height = videoHeight(input)
        if (height <= TARGET_HEIGHT) {
            return false
        }
        val width = videoWidth(input)
        val targetWidth = if (width > 0) {
            // Keep aspect ratio; MediaCodec needs even dimensions.
            ((TARGET_HEIGHT.toLong() * width / height) / 2 * 2).toInt().coerceAtLeast(2)
        } else {
            640
        }
        if (output.exists()) {
            output.delete()
        }
        // Media3 1.11.1: TransformationRequest.Builder.setResolution is
        // package-private (not public API) and EditedMediaItem has no
        // setTransformationRequest, so the output size is set by scaling the
        // frames with an effect — the encoder output follows the scaled frame
        // size. Uniform scale would keep the aspect ratio exactly; the width
        // is rounded to an even number (MediaCodec requirement) which changes
        // the aspect by less than one pixel. The H.265 codec is chosen on the
        // Transformer.Builder in runTransformer.
        val scaleY = TARGET_HEIGHT.toFloat() / height
        val scaleX = if (width > 0) targetWidth.toFloat() / width else scaleY
        val scaleEffect = ScaleAndRotateTransformation.Builder()
            .setScale(scaleX, scaleY)
            .build()
        val editedItem = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(input)))
            .setEffects(Effects(emptyList(), listOf(scaleEffect)))
            .build()
        return runTransformer(context, editedItem, output)
    }

    private suspend fun runTransformer(
        context: Context,
        editedItem: EditedMediaItem,
        output: File,
    ): Boolean = suspendCancellableCoroutine { continuation ->
        val listener = object : Transformer.Listener {
            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                if (continuation.isActive) {
                    continuation.resume(output.exists() && output.length() > 0)
                }
            }

            override fun onError(
                composition: Composition,
                exportResult: ExportResult,
                exportException: ExportException,
            ) {
                logger.error("Media3 Transformer failed for ${output.name}", exportException)
                if (continuation.isActive) {
                    continuation.resume(false)
                }
            }
        }
        val transformer = Transformer.Builder(context)
            .setVideoMimeType(MimeTypes.VIDEO_H265)
            .addListener(listener)
            .build()
        continuation.invokeOnCancellation {
            try {
                transformer.cancel()
            } catch (e: Exception) {
                // ignore
            }
        }
        try {
            transformer.start(editedItem, output.absolutePath)
        } catch (e: Exception) {
            logger.error("Media3 Transformer failed to start for ${output.name}", e)
            if (continuation.isActive) {
                continuation.resume(false)
            }
        }
    }
}
