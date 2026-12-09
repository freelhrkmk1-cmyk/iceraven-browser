/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.chinese

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.fragment.compose.content
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.launch
import org.mozilla.fenix.ext.requireComponents
import org.mozilla.fenix.theme.FirefoxTheme

/**
 * Bottom sheet shown from the "Tra cứu" text-selection action (see
 * [ChineseLookupSelectionActionDelegate]). Looks the selected text up in the
 * vendored OpenCidian dictionary on first show — the dictionary is loaded
 * lazily here, never at app startup.
 */
class ChineseLookupBottomSheetFragment : BottomSheetDialogFragment() {

    private var selectedText: String = ""
    private var lookupState by mutableStateOf<LookupUiState>(LookupUiState.Loading)
    private var isSaved by mutableStateOf(false)
    private var pronounceFailed by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selectedText = arguments?.getString(ARG_SELECTED_TEXT).orEmpty()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        return content {
            FirefoxTheme {
                ChineseLookupBottomSheet(
                    selectedText = selectedText,
                    state = lookupState,
                    isSaved = isSaved,
                    pronounceFailed = pronounceFailed,
                    onRequestDismiss = { dismissAllowingStateLoss() },
                    onPronounceClick = ::pronounce,
                    onSaveClick = ::saveEntry,
                    onOpenVocabularyClick = ::openVocabulary,
                )
            }
        }.apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            val result = requireComponents.chineseDictionary.lookup(selectedText)
            lookupState = if (result != null) LookupUiState.Found(result) else LookupUiState.NotFound
        }
    }

    private fun pronounce(text: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            pronounceFailed = !requireComponents.chinesePronunciationPlayer.speak(text)
        }
    }

    private fun saveEntry(entry: DictionaryEntry) {
        viewLifecycleOwner.lifecycleScope.launch {
            requireComponents.chineseVocabularyRepository.save(entry)
            isSaved = true
        }
    }

    private fun openVocabulary() {
        dismissAllowingStateLoss()
        VocabularyBottomSheetFragment.newInstance()
            .showNow(parentFragmentManager, VocabularyBottomSheetFragment.TAG)
    }

    companion object {
        const val TAG = "ChineseLookupBottomSheet"
        private const val ARG_SELECTED_TEXT = "selected_text"

        fun newInstance(selectedText: String): ChineseLookupBottomSheetFragment =
            ChineseLookupBottomSheetFragment().apply {
                arguments = Bundle().apply { putString(ARG_SELECTED_TEXT, selectedText) }
            }
    }
}
