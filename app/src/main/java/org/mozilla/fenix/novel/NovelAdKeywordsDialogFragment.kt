/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.novel

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.DialogFragment
import org.mozilla.fenix.R
import org.mozilla.fenix.databinding.DialogNovelAdKeywordsBinding

/**
 * Editor for the user-editable ad-keyword list ([NovelAdKeywordsRepository]).
 *
 * One keyword per line. Any line in a downloaded chapter containing a keyword is
 * dropped from the TXT output. Opened from the download dialog ("Từ khoá quảng cáo")
 * and from Settings (preference `pref_key_novel_ad_keywords`).
 */
class NovelAdKeywordsDialogFragment : DialogFragment() {

    private var _binding: DialogNovelAdKeywordsBinding? = null
    private val binding get() = _binding!!

    private lateinit var repository: NovelAdKeywordsRepository

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = DialogNovelAdKeywordsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        repository = NovelAdKeywordsRepository(requireContext())
        binding.keywordsEditText.setText(repository.getKeywords().joinToString("\n"))

        binding.saveButton.setOnClickListener {
            repository.setKeywords(binding.keywordsEditText.text.toString().lines())
            Toast.makeText(requireContext(), R.string.novel_keywords_saved, Toast.LENGTH_SHORT).show()
            dismiss()
        }
        binding.cancelButton.setOnClickListener { dismiss() }
        binding.resetButton.setOnClickListener {
            repository.resetToDefaults()
            binding.keywordsEditText.setText(repository.getKeywords().joinToString("\n"))
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "NovelAdKeywordsDialogFragment"
    }
}
