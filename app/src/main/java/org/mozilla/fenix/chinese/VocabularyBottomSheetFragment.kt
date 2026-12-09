/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.chinese

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.fragment.compose.content
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.launch
import org.mozilla.fenix.chinese.db.VocabularyCard
import org.mozilla.fenix.ext.requireComponents
import org.mozilla.fenix.theme.FirefoxTheme

/**
 * Vocabulary notebook + SM-2 flashcards, opened from the lookup sheet.
 * Shown as a bottom sheet (not a nav-graph destination) so no navigation
 * changes are needed for Phase 1.
 */
class VocabularyBottomSheetFragment : BottomSheetDialogFragment() {

    private var tab by mutableStateOf(VocabularyTab.LIST)
    private val dueCards = mutableStateListOf<VocabularyCard>()
    private var reviewIndex by mutableStateOf(0)
    private var answerShown by mutableStateOf(false)

    override fun onCreateDialog(savedInstanceState: Bundle?) =
        (super.onCreateDialog(savedInstanceState) as BottomSheetDialog).apply {
            behavior.apply {
                skipCollapsed = true
                state = BottomSheetBehavior.STATE_EXPANDED
            }
        }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        return content {
            val cards by requireComponents.chineseVocabularyRepository
                .observeAll()
                .collectAsState(initial = emptyList())
            FirefoxTheme {
                VocabularyBottomSheet(
                    tab = tab,
                    cards = cards,
                    dueCards = dueCards,
                    reviewIndex = reviewIndex,
                    answerShown = answerShown,
                    onRequestDismiss = { dismissAllowingStateLoss() },
                    onTabSelected = ::selectTab,
                    onPronounceClick = ::pronounce,
                    onDeleteClick = ::deleteCard,
                    onShowAnswerClick = { answerShown = true },
                    onGradeClick = ::gradeCard,
                )
            }
        }.apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        refreshDueCards()
    }

    private fun selectTab(selected: VocabularyTab) {
        tab = selected
        if (selected == VocabularyTab.REVIEW) {
            refreshDueCards()
        }
    }

    private fun refreshDueCards() {
        viewLifecycleOwner.lifecycleScope.launch {
            val due = requireComponents.chineseVocabularyRepository.getDueCards()
            dueCards.clear()
            dueCards.addAll(due)
            reviewIndex = 0
            answerShown = false
        }
    }

    private fun pronounce(text: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            requireComponents.chinesePronunciationPlayer.speak(text)
        }
    }

    private fun deleteCard(card: VocabularyCard) {
        viewLifecycleOwner.lifecycleScope.launch {
            requireComponents.chineseVocabularyRepository.delete(card)
            dueCards.remove(card)
        }
    }

    private fun gradeCard(card: VocabularyCard, quality: Int) {
        viewLifecycleOwner.lifecycleScope.launch {
            requireComponents.chineseVocabularyRepository.review(card, quality)
            dueCards.remove(card)
            answerShown = false
            if (reviewIndex >= dueCards.size) {
                reviewIndex = 0
            }
        }
    }

    companion object {
        const val TAG = "VocabularyBottomSheet"

        fun newInstance(): VocabularyBottomSheetFragment = VocabularyBottomSheetFragment()
    }
}
