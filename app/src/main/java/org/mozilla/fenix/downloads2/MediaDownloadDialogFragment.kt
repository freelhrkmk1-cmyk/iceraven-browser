/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.downloads2

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.mozilla.fenix.R
import org.mozilla.fenix.databinding.FragmentMediaDownloadDialogBinding
import org.mozilla.fenix.ext.components

/**
 * Dialog for downloading video / audio from the current page (YX "Tải video").
 *
 * Opened from the browser menu ("Tải video") with the current tab id, from a
 * long-press on a `<video>` / `<audio>` element with its URL, or from the floating
 * "↓ Tải video" button on the page (see [VideoDownloadButtonController]) with its
 * URL. The dialog owns a [MediaCaptureController] (created here, so nothing runs
 * at app startup):
 *
 * 1. Menu entry: scan the page for media (`yx.scanMedia`) → user picks an item.
 *    Long-press entry: the URL is known, skip straight to formats.
 * 2. Quality picker: plain files get one direct option; hard links (YouTube /
 *    TikTok / Facebook, blob URLs, HLS/DASH manifests) get yt-dlp formats with
 *    360p recommended — a 720p-only choice is auto-converted to 360p afterwards.
 * 3. The controller enqueues [MediaDownloadWorker]; the dialog shows progress and
 *    offers Pause / Resume (partial data is kept) until the file lands in Downloads.
 *
 * Dismissing the dialog cancels the in-flight scan / format load. A download that
 * is already running keeps going in the background (WorkManager); pausing it from
 * here cancels the work but keeps partial data for a later resume.
 */
class MediaDownloadDialogFragment : DialogFragment() {

    private var _binding: FragmentMediaDownloadDialogBinding? = null
    private val binding get() = _binding!!

    private lateinit var controller: MediaCaptureController
    private lateinit var listAdapter: MediaDownloadListAdapter

    private var selectedMedia: DetectedMedia? = null
    private var selectedFormat: MediaFormatOption? = null
    private var lastFormats: List<MediaFormatOption> = emptyList()
    private var lastScan: MediaDownloadState.ScanReady? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentMediaDownloadDialogBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val tabId = arguments?.getString(ARG_TAB_ID)
        val directUrl = arguments?.getString(ARG_DIRECT_URL)
        val directTitle = arguments?.getString(ARG_DIRECT_TITLE) ?: ""
        if (tabId == null && directUrl.isNullOrEmpty()) {
            dismiss()
            return
        }

        controller = MediaCaptureController(
            context = requireContext().applicationContext,
            engine = requireContext().components.core.engine,
            store = requireContext().components.core.store,
            scope = viewLifecycleOwner.lifecycleScope,
        )

        listAdapter = MediaDownloadListAdapter { item -> onRowClicked(item) }
        binding.mediaListView.layoutManager = LinearLayoutManager(requireContext())
        binding.mediaListView.adapter = listAdapter

        binding.startButton.setOnClickListener { runCatching { onStartClicked() } }
        binding.pauseButton.setOnClickListener { runCatching { controller.pause() } }
        binding.resumeButton.setOnClickListener { runCatching { controller.resume() } }
        binding.closeButton.setOnClickListener {
            runCatching { controller.cancel() }
            dismiss()
        }
        binding.manualUrlButton.setOnClickListener {
            // "Lấy link" (paste-link) path: a failure here used to crash the app
            // outright on first-use yt-dlp init. The controller and YtDlpClient
            // now convert every failure into a dialog error state; this guard
            // is the last line of defense so a tap can never kill the app.
            runCatching {
                val url = binding.manualUrlInput.text.toString().trim()
                if (url.startsWith("http")) {
                    controller.cancel()
                    controller.prepareDirect(tabId, url, "")
                }
            }.onFailure {
                controller.showError(getString(R.string.media_download_status_error, "lấy link"))
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                controller.state.collect { render(it) }
            }
        }

        if (!directUrl.isNullOrEmpty()) {
            controller.prepareDirect(tabId, directUrl, directTitle)
        } else {
            controller.prepare(tabId!!)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun onRowClicked(item: MediaListItem) {
        when (item) {
            is MediaListItem.MediaRow -> {
                selectedMedia = item.media
                controller.loadFormats(item.media)
            }
            is MediaListItem.FormatRow -> {
                selectedFormat = item.format
                listAdapter.submitList(
                    lastFormats.map { MediaListItem.FormatRow(it, it.id == item.format.id) },
                )
                binding.startButton.isEnabled = true
            }
        }
    }

    private fun onStartClicked() {
        val media = selectedMedia
        val format = selectedFormat
        if (media == null || format == null) {
            binding.mediaStatusText.setText(R.string.media_download_no_selection)
            return
        }
        controller.startDownload(media, format)
    }

    private fun render(state: MediaDownloadState) {
        when (state) {
            is MediaDownloadState.Idle -> {
                binding.mediaStatusText.setText(R.string.media_download_status_idle)
                setListVisible(false)
                setButtons(start = false, pause = false, resume = false)
                setProgressVisible(false)
                setManualUrlVisible(false)
            }
            is MediaDownloadState.Installing -> {
                binding.mediaStatusText.setText(R.string.media_download_status_installing)
                setListVisible(false)
                setButtons(start = false, pause = false, resume = false)
                setProgressVisible(false)
                setManualUrlVisible(false)
            }
            is MediaDownloadState.Scanning -> {
                binding.mediaStatusText.setText(R.string.media_download_status_scanning)
                setListVisible(false)
                setButtons(start = false, pause = false, resume = false)
                setProgressVisible(false)
                setManualUrlVisible(false)
            }
            is MediaDownloadState.ScanReady -> {
                lastScan = state
                if (state.media.isEmpty()) {
                    binding.mediaStatusText.setText(R.string.media_download_status_scan_empty)
                    setListVisible(false)
                } else {
                    binding.mediaStatusText.text =
                        getString(R.string.media_download_status_scan_ready, state.media.size)
                    listAdapter.submitList(state.media.map { MediaListItem.MediaRow(it) })
                    setListVisible(true)
                }
                setButtons(start = false, pause = false, resume = false)
                setProgressVisible(false)
                setManualUrlVisible(true)
            }
            is MediaDownloadState.LoadingFormats -> {
                selectedMedia = state.media
                binding.mediaStatusText.setText(R.string.media_download_status_loading_formats)
                setListVisible(false)
                setButtons(start = false, pause = false, resume = false)
                setProgressVisible(true)
                binding.mediaProgressBar.isIndeterminate = true
                setManualUrlVisible(false)
            }
            is MediaDownloadState.FormatsReady -> {
                selectedMedia = state.media
                lastFormats = state.formats
                selectedFormat = state.formats.firstOrNull { it.recommended } ?: state.formats.firstOrNull()
                binding.mediaStatusText.setText(R.string.media_download_status_formats_ready)
                listAdapter.submitList(
                    state.formats.map { MediaListItem.FormatRow(it, it.id == selectedFormat?.id) },
                )
                setListVisible(true)
                setButtons(start = true, pause = false, resume = false)
                setProgressVisible(false)
                setManualUrlVisible(false)
            }
            is MediaDownloadState.Downloading -> {
                binding.mediaStatusText.setText(R.string.media_download_status_downloading)
                setListVisible(false)
                setButtons(start = false, pause = true, resume = false)
                setProgressVisible(true)
                binding.mediaProgressBar.isIndeterminate = state.totalBytes <= 0
                binding.mediaProgressBar.max = 1000
                binding.mediaProgressBar.progress = state.progressPermille
                binding.mediaProgressText.visibility =
                    if (state.totalBytes > 0) View.VISIBLE else View.GONE
                if (state.totalBytes > 0) {
                    binding.mediaProgressText.text = getString(
                        R.string.media_download_progress_text,
                        YtDlpClient.formatSize(state.downloadedBytes),
                        YtDlpClient.formatSize(state.totalBytes),
                        state.progressPermille / 10,
                    )
                }
                setManualUrlVisible(false)
            }
            is MediaDownloadState.Paused -> {
                binding.mediaStatusText.setText(R.string.media_download_status_paused)
                setListVisible(false)
                setButtons(start = false, pause = false, resume = true)
                setProgressVisible(true)
                binding.mediaProgressBar.isIndeterminate = false
                binding.mediaProgressBar.max = 1000
                binding.mediaProgressBar.progress = state.progressPermille
                setManualUrlVisible(false)
            }
            is MediaDownloadState.Finishing -> {
                binding.mediaStatusText.setText(R.string.media_download_status_finishing)
                setListVisible(false)
                setButtons(start = false, pause = false, resume = false)
                setProgressVisible(true)
                binding.mediaProgressBar.isIndeterminate = true
                setManualUrlVisible(false)
            }
            is MediaDownloadState.Done -> {
                binding.mediaStatusText.text =
                    if (state.converted) {
                        getString(R.string.media_download_status_done, state.fileName)
                    } else {
                        getString(R.string.media_download_status_done_kept_original, state.fileName)
                    }
                setListVisible(false)
                setButtons(start = false, pause = false, resume = false)
                setProgressVisible(true)
                binding.mediaProgressBar.isIndeterminate = false
                binding.mediaProgressBar.progress = binding.mediaProgressBar.max
                setManualUrlVisible(false)
            }
            is MediaDownloadState.Error -> {
                // state.message is already a full user-facing sentence from the controller.
                binding.mediaStatusText.text = state.message
                setListVisible(false)
                setButtons(start = false, pause = false, resume = false)
                setProgressVisible(false)
                setManualUrlVisible(lastScan == null)
            }
        }
    }

    private fun setListVisible(visible: Boolean) {
        binding.mediaListView.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun setButtons(start: Boolean, pause: Boolean, resume: Boolean) {
        binding.startButton.isEnabled = start
        binding.startButton.visibility = if (start) View.VISIBLE else View.GONE
        binding.pauseButton.visibility = if (pause) View.VISIBLE else View.GONE
        binding.resumeButton.visibility = if (resume) View.VISIBLE else View.GONE
    }

    private fun setProgressVisible(visible: Boolean) {
        binding.mediaProgressBar.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) {
            binding.mediaProgressText.visibility = View.GONE
        }
    }

    private fun setManualUrlVisible(visible: Boolean) {
        binding.manualUrlContainer.visibility = if (visible) View.VISIBLE else View.GONE
    }

    companion object {
        const val TAG = "MediaDownloadDialogFragment"

        private const val ARG_TAB_ID = "tabId"
        private const val ARG_DIRECT_URL = "directUrl"
        private const val ARG_DIRECT_TITLE = "directTitle"

        /** Creates the dialog for the tab with [tabId] (menu entry: scan the page). */
        fun newInstance(tabId: String): MediaDownloadDialogFragment =
            MediaDownloadDialogFragment().apply {
                arguments = Bundle().apply { putString(ARG_TAB_ID, tabId) }
            }

        /**
         * Creates the dialog for a long-pressed media element: [directUrl] is the
         * element's URL (may be `blob:` — then the page URL from [tabId] is used
         * with yt-dlp instead).
         */
        fun newInstance(tabId: String?, directUrl: String, directTitle: String = ""): MediaDownloadDialogFragment =
            MediaDownloadDialogFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_TAB_ID, tabId)
                    putString(ARG_DIRECT_URL, directUrl)
                    putString(ARG_DIRECT_TITLE, directTitle)
                }
            }
    }
}
