/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.chinese

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import mozilla.components.compose.base.BottomSheetHandle
import mozilla.components.compose.base.button.FilledButton
import mozilla.components.compose.base.button.OutlinedButton
import org.mozilla.fenix.R
import org.mozilla.fenix.chinese.db.Sm2Scheduler
import org.mozilla.fenix.chinese.db.VocabularyCard

private val HorizontalPadding = 24.dp

/** Which tab of the vocabulary sheet is showing. */
enum class VocabularyTab { LIST, REVIEW }

/**
 * Vocabulary notebook + flashcards bottom sheet.
 *
 * List tab: every saved word with pinyin, Vietnamese meaning, HSK level and
 * review status. Review tab: SM-2 flashcards — the word first, the answer on
 * demand, then a grade (Quên / Khó / Nhớ / Dễ) that reschedules the card.
 */
@Composable
fun VocabularyBottomSheet(
    tab: VocabularyTab,
    cards: List<VocabularyCard>,
    dueCards: List<VocabularyCard>,
    reviewIndex: Int,
    answerShown: Boolean,
    onRequestDismiss: () -> Unit,
    onTabSelected: (VocabularyTab) -> Unit,
    onPronounceClick: (String) -> Unit,
    onDeleteClick: (VocabularyCard) -> Unit,
    onShowAnswerClick: () -> Unit,
    onGradeClick: (VocabularyCard, Int) -> Unit,
) {
    Column(
        modifier = Modifier
            .background(color = MaterialTheme.colorScheme.surface)
            .navigationBarsPadding()
            .fillMaxHeight(0.9f),
    ) {
        BottomSheetHandle(
            onRequestDismiss = onRequestDismiss,
            contentDescription = stringResource(R.string.a11y_action_label_collapse),
            modifier = Modifier.padding(vertical = 12.dp).align(Alignment.CenterHorizontally),
        )
        Text(
            text = stringResource(R.string.chinese_vocab_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = HorizontalPadding),
        )
        PrimaryTabRow(
            selectedTabIndex = tab.ordinal,
            modifier = Modifier.padding(top = 8.dp, start = HorizontalPadding, end = HorizontalPadding),
        ) {
            Tab(
                selected = tab == VocabularyTab.LIST,
                onClick = { onTabSelected(VocabularyTab.LIST) },
                text = { Text(stringResource(R.string.chinese_vocab_tab_list)) },
            )
            Tab(
                selected = tab == VocabularyTab.REVIEW,
                onClick = { onTabSelected(VocabularyTab.REVIEW) },
                text = {
                    Text(stringResource(R.string.chinese_vocab_tab_review))
                },
            )
        }

        when (tab) {
            VocabularyTab.LIST -> VocabularyList(
                cards = cards,
                onPronounceClick = onPronounceClick,
                onDeleteClick = onDeleteClick,
            )
            VocabularyTab.REVIEW -> FlashcardReview(
                dueCards = dueCards,
                reviewIndex = reviewIndex,
                answerShown = answerShown,
                onPronounceClick = onPronounceClick,
                onShowAnswerClick = onShowAnswerClick,
                onGradeClick = onGradeClick,
            )
        }
    }
}

@Composable
private fun VocabularyList(
    cards: List<VocabularyCard>,
    onPronounceClick: (String) -> Unit,
    onDeleteClick: (VocabularyCard) -> Unit,
) {
    if (cards.isEmpty()) {
        Text(
            text = stringResource(R.string.chinese_vocab_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(HorizontalPadding),
        )
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = HorizontalPadding,
            end = HorizontalPadding,
            top = 8.dp,
            bottom = 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items(cards, key = { it.id }) { card ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = card.simp,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "  ${card.pinyin}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (card.meaningVi.isNotEmpty()) {
                        Text(
                            text = card.meaningVi,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = dueLabel(card),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = { onPronounceClick(card.simp) }) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = stringResource(R.string.chinese_lookup_pronounce),
                    )
                }
                IconButton(onClick = { onDeleteClick(card) }) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = stringResource(R.string.chinese_vocab_delete),
                    )
                }
            }
        }
    }
}

@Composable
private fun FlashcardReview(
    dueCards: List<VocabularyCard>,
    reviewIndex: Int,
    answerShown: Boolean,
    onPronounceClick: (String) -> Unit,
    onShowAnswerClick: () -> Unit,
    onGradeClick: (VocabularyCard, Int) -> Unit,
) {
    Column(
        modifier = Modifier.padding(
            start = HorizontalPadding,
            end = HorizontalPadding,
            top = 16.dp,
            bottom = 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val card = dueCards.getOrNull(reviewIndex)
        if (card == null) {
            Text(
                text = stringResource(R.string.chinese_vocab_all_done),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            FlashcardCard(
                card = card,
                remaining = dueCards.size - reviewIndex,
                answerShown = answerShown,
                onPronounceClick = onPronounceClick,
                onShowAnswerClick = onShowAnswerClick,
                onGradeClick = onGradeClick,
            )
        }
    }
}

@Composable
private fun FlashcardCard(
    card: VocabularyCard,
    remaining: Int,
    answerShown: Boolean,
    onPronounceClick: (String) -> Unit,
    onShowAnswerClick: () -> Unit,
    onGradeClick: (VocabularyCard, Int) -> Unit,
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.chinese_vocab_remaining, remaining),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = card.simp,
            fontSize = 48.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        IconButton(onClick = { onPronounceClick(card.simp) }) {
            Icon(
                imageVector = Icons.Default.PlayArrow,
                contentDescription = stringResource(R.string.chinese_lookup_pronounce),
            )
        }
        if (!answerShown) {
            Text(
                text = stringResource(R.string.chinese_vocab_show_answer_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FilledButton(
                text = stringResource(R.string.chinese_vocab_show_answer),
                onClick = onShowAnswerClick,
            )
        } else {
            Text(
                text = card.pinyin,
                fontSize = 22.sp,
                color = MaterialTheme.colorScheme.primary,
            )
            if (card.hanViet.isNotEmpty()) {
                Text(
                    text = card.hanViet,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (card.meaningVi.isNotEmpty()) {
                Text(
                    text = card.meaningVi,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GradeButton(
                    label = stringResource(R.string.chinese_vocab_again),
                    quality = Sm2Scheduler.QUALITY_AGAIN,
                    card = card,
                    onGradeClick = onGradeClick,
                )
                GradeButton(
                    label = stringResource(R.string.chinese_vocab_hard),
                    quality = Sm2Scheduler.QUALITY_HARD,
                    card = card,
                    onGradeClick = onGradeClick,
                )
                GradeButton(
                    label = stringResource(R.string.chinese_vocab_good),
                    quality = Sm2Scheduler.QUALITY_GOOD,
                    card = card,
                    onGradeClick = onGradeClick,
                )
                GradeButton(
                    label = stringResource(R.string.chinese_vocab_easy),
                    quality = Sm2Scheduler.QUALITY_EASY,
                    card = card,
                    onGradeClick = onGradeClick,
                )
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.GradeButton(
    label: String,
    quality: Int,
    card: VocabularyCard,
    onGradeClick: (VocabularyCard, Int) -> Unit,
) {
    OutlinedButton(
        text = label,
        modifier = Modifier.weight(1f),
        onClick = { onGradeClick(card, quality) },
    )
}

@Composable
private fun dueLabel(card: VocabularyCard): String {
    val now = System.currentTimeMillis()
    if (card.dueAtMillis <= now) {
        return stringResource(R.string.chinese_vocab_due_now)
    }
    val days = ((card.dueAtMillis - now + MILLIS_PER_DAY - 1) / MILLIS_PER_DAY).toInt()
    return if (days <= 0) {
        stringResource(R.string.chinese_vocab_due_today)
    } else {
        stringResource(R.string.chinese_vocab_due_in_days, days)
    }
}

private const val MILLIS_PER_DAY = 24L * 60 * 60 * 1000
