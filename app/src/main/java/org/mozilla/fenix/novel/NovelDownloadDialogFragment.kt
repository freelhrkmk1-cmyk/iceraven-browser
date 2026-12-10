/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.novel

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.mozilla.fenix.R
import org.mozilla.fenix.databinding.FragmentNovelDownloadDialogBinding
import org.mozilla.fenix.ext.components

/**
 * Dialog for downloading the current novel as a TXT file.
 *
 * Opened from the browser menu ("Tải truyện TXT") with the current tab id. The dialog
 * owns a [NovelDownloadController] (created here, so nothing runs at app startup):
 * on open it scans the chapter list, the user picks All / Range / Current chapter,
 * and the controller fetches the chapters and enqueues the assembly worker.
 *
 * Dismissing the dialog cancels the in-flight fetch (the controller's scope is the
 * view lifecycle scope). A worker that is already enqueued finishes on its own.
 */
class NovelDownloadDialogFragment : DialogFragment() {

    private var _binding: FragmentNovelDownloadDialogBinding? = null
    private val binding get() = _binding!!

    private lateinit var controller: NovelDownloadController
    private var lastScan: NovelDownloadState.ScanReady? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentNovelDownloadDialogBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val tabId = arguments?.getString(ARG_TAB_ID) ?: run {
            dismiss()
            return
        }

        controller = NovelDownloadController(
            context = requireContext().applicationContext,
            engine = requireContext().components.core.engine,
            store = requireContext().components.core.store,
            scope = viewLifecycleOwner.lifecycleScope,
        )

        binding.scopeRadioGroup.setOnCheckedChangeListener { _, checkedId ->
            binding.rangeContainer.visibility =
                if (checkedId == R.id.radioRange) View.VISIBLE else View.GONE
        }
        binding.startButton.setOnClickListener { onStartClicked() }
        binding.keywordsButton.setOnClickListener {
            NovelAdKeywordsDialogFragment().show(childFragmentManager, NovelAdKeywordsDialogFragment.TAG)
        }
        binding.closeButton.setOnClickListener {
            controller.cancel()
            dismiss()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                controller.state.collect { render(it) }
            }
        }

        controller.prepare(tabId)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun onStartClicked() {
        val scan = lastScan
        val scope = when (binding.scopeRadioGroup.checkedRadioButtonId) {
            R.id.radioRange -> {
                val chapters = scan?.chapters?.size ?: 0
                val from = binding.rangeStartInput.text.toString().toIntOrNull()
                val to = binding.rangeEndInput.text.toString().toIntOrNull()
                if (from == null || to == null || from < 1 || to > chapters || from > to) {
                    binding.novelStatusText.text =
                        getString(R.string.novel_download_range_invalid, chapters)
                    return
                }
                NovelDownloadScope.Range(from, to)
            }
            R.id.radioCurrent -> NovelDownloadScope.Current
            else -> NovelDownloadScope.All
        }
        controller.startDownload(scope)
    }

    private fun render(state: NovelDownloadState) {
        when (state) {
            is NovelDownloadState.Idle -> {
                binding.novelStatusText.setText(R.string.novel_download_status_idle)
                setInputsEnabled(false)
            }
            is NovelDownloadState.Installing -> {
                binding.novelStatusText.setText(R.string.novel_download_status_installing)
                setInputsEnabled(false)
            }
            is NovelDownloadState.Scanning -> {
                if (state.page > 0 && state.totalPages > 0) {
                    binding.novelStatusText.text =
                        getString(R.string.novel_download_status_scanning_page, state.page, state.totalPages)
                } else if (state.page > 0) {
                    binding.novelStatusText.text =
                        getString(R.string.novel_download_status_scanning_page_unknown, state.page)
                } else {
                    binding.novelStatusText.setText(R.string.novel_download_status_scanning)
                }
                setInputsEnabled(false)
                if (state.totalPages > 0) {
                    setProgressVisible(true)
                    binding.downloadProgressBar.isIndeterminate = false
                    binding.downloadProgressBar.max = state.totalPages
                    binding.downloadProgressBar.progress = state.page
                    binding.downloadProgressText.visibility = View.GONE
                }
            }
            is NovelDownloadState.ScanReady -> {
                lastScan = state
                binding.novelTitleText.text = state.novelTitle
                if (state.chapters.isEmpty()) {
                    binding.novelStatusText.setText(R.string.novel_download_status_scan_empty)
                    binding.radioAll.isEnabled = false
                    binding.radioRange.isEnabled = false
                    binding.radioCurrent.isChecked = true
                } else {
                    binding.novelStatusText.text =
                        getString(R.string.novel_download_status_scan_ready, state.chapters.size)
                    binding.radioAll.isEnabled = true
                    binding.radioRange.isEnabled = true
                    binding.rangeEndInput.setText(state.chapters.size.toString())
                }
                binding.radioCurrent.isEnabled = true
                setInputsEnabled(true)
                setProgressVisible(false)
            }
            is NovelDownloadState.Fetching -> {
                binding.novelStatusText.text =
                    getString(R.string.novel_download_status_fetching, state.done, state.total) +
                        "\n" + getString(R.string.novel_download_status_fetching_background)
                setInputsEnabled(false)
                setProgressVisible(true)
                binding.downloadProgressBar.isIndeterminate = false
                binding.downloadProgressBar.max = state.total.coerceAtLeast(1)
                binding.downloadProgressBar.progress = state.done
                binding.downloadProgressText.visibility = View.GONE
            }
            is NovelDownloadState.Assembling -> {
                binding.novelStatusText.setText(R.string.novel_download_status_assembling)
                setInputsEnabled(false)
                setProgressVisible(true)
                binding.downloadProgressBar.isIndeterminate = true
            }
            is NovelDownloadState.Done -> {
                val sizeText = if (state.fileSizeBytes > 0) {
                    NovelTextCleaner.formatSize(state.fileSizeBytes)
                } else {
                    null
                }
                binding.novelStatusText.text = when {
                    sizeText != null && state.missingChapters > 0 -> getString(
                        R.string.novel_download_status_done_missing_size,
                        state.fileName,
                        sizeText,
                        state.missingChapters,
                    )
                    sizeText != null -> getString(
                        R.string.novel_download_status_done_size,
                        state.fileName,
                        sizeText,
                    )
                    state.missingChapters > 0 -> getString(
                        R.string.novel_download_status_done_missing,
                        state.fileName,
                        state.missingChapters,
                    )
                    else -> getString(R.string.novel_download_status_done, state.fileName)
                }
                setInputsEnabled(false)
                setProgressVisible(true)
                binding.downloadProgressBar.isIndeterminate = false
                binding.downloadProgressBar.progress = binding.downloadProgressBar.max
            }
            is NovelDownloadState.Error -> {
                // state.message is already a full user-facing sentence from the controller.
                binding.novelStatusText.text = state.message
                setInputsEnabled(lastScan != null)
                setProgressVisible(false)
            }
        }
    }

    private fun setInputsEnabled(enabled: Boolean) {
        binding.scopeRadioGroup.isEnabled = enabled
        binding.radioAll.isEnabled = enabled && (lastScan?.chapters?.isNotEmpty() == true)
        binding.radioRange.isEnabled = enabled && (lastScan?.chapters?.isNotEmpty() == true)
        binding.radioCurrent.isEnabled = enabled
        binding.startButton.isEnabled = enabled
    }

    private fun setProgressVisible(visible: Boolean) {
        binding.downloadProgressBar.visibility = if (visible) View.VISIBLE else View.GONE
    }

    companion object {
        const val TAG = "NovelDownloadDialogFragment"

        private const val ARG_TAB_ID = "tabId"

        /** Creates the dialog for the tab with [tabId] (the tab the menu was opened from). */
        fun newInstance(tabId: String): NovelDownloadDialogFragment =
            NovelDownloadDialogFragment().apply {
                arguments = Bundle().apply { putString(ARG_TAB_ID, tabId) }
            }
    }
}
