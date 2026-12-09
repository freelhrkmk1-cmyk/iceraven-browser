/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.downloads2

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import org.mozilla.fenix.databinding.ItemMediaDownloadRowBinding

/** One row in the media download dialog: a found media item or a format option. */
sealed interface MediaListItem {
    data class MediaRow(val media: DetectedMedia) : MediaListItem

    data class FormatRow(val format: MediaFormatOption, val selected: Boolean) : MediaListItem
}

/**
 * Single-row adapter for both steps of the dialog (pick media, then pick quality).
 * Rows are selectable: a media row starts format loading, a format row selects it.
 */
class MediaDownloadListAdapter(
    private val onItemClicked: (MediaListItem) -> Unit,
) : ListAdapter<MediaListItem, MediaDownloadListAdapter.ViewHolder>(DIFF_CALLBACK) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemMediaDownloadRowBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return ViewHolder(binding, onItemClicked)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class ViewHolder(
        private val binding: ItemMediaDownloadRowBinding,
        private val onItemClicked: (MediaListItem) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: MediaListItem) {
            when (item) {
                is MediaListItem.MediaRow -> {
                    val media = item.media
                    binding.rowTitle.text = media.title.ifEmpty { media.url }
                    binding.rowSubtitle.text = mediaSubtitle(media)
                    binding.rowRadio.isChecked = false
                }
                is MediaListItem.FormatRow -> {
                    binding.rowTitle.text = item.format.label
                    binding.rowSubtitle.text = formatSubtitle(item.format)
                    binding.rowRadio.isChecked = item.selected
                }
            }
            binding.root.setOnClickListener { onItemClicked(item) }
        }

        private fun mediaSubtitle(media: DetectedMedia): String {
            val context = binding.root.context
            val kind = when (media.kind) {
                MediaKind.VIDEO -> context.getString(org.mozilla.fenix.R.string.media_download_media_video)
                MediaKind.AUDIO -> context.getString(org.mozilla.fenix.R.string.media_download_media_audio)
                MediaKind.MANIFEST -> context.getString(org.mozilla.fenix.R.string.media_download_media_manifest)
                MediaKind.FILE -> context.getString(org.mozilla.fenix.R.string.media_download_media_file)
            }
            val duration = media.durationSeconds?.let { "${it / 60}:${(it % 60).toString().padStart(2, '0')}" }
            val host = try {
                android.net.Uri.parse(media.url).host ?: media.url
            } catch (e: Exception) {
                media.url
            }
            val blobNote = if (media.isBlob) {
                " · " + context.getString(org.mozilla.fenix.R.string.media_download_media_blob)
            } else {
                ""
            }
            return listOfNotNull(kind, duration, host).joinToString(" · ") + blobNote
        }

        private fun formatSubtitle(format: MediaFormatOption): String {
            val size = YtDlpClient.formatSize(format.fileSize)
            return if (size.isEmpty()) format.ext else "${format.ext} · $size"
        }
    }

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<MediaListItem>() {
            override fun areItemsTheSame(oldItem: MediaListItem, newItem: MediaListItem): Boolean {
                return when {
                    oldItem is MediaListItem.MediaRow && newItem is MediaListItem.MediaRow ->
                        oldItem.media.url == newItem.media.url
                    oldItem is MediaListItem.FormatRow && newItem is MediaListItem.FormatRow ->
                        oldItem.format.id == newItem.format.id
                    else -> false
                }
            }

            override fun areContentsTheSame(oldItem: MediaListItem, newItem: MediaListItem): Boolean =
                oldItem == newItem
        }
    }
}
