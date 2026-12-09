/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.chinese

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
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

/** Lookup state for [ChineseLookupBottomSheet]. */
sealed interface LookupUiState {
    data object Loading : LookupUiState
    data class Found(val result: LookupResult) : LookupUiState
    data object NotFound : LookupUiState
}

private val HorizontalPadding = 24.dp
private val BottomPadding = 24.dp
private val ContentSpacing = 12.dp

/**
 * Bottom-sheet content for a long-press lookup: the word, its pinyin, Hán Việt
 * readings, Vietnamese (and English) meanings, HSK levels, and actions to hear
 * it, save it to the vocabulary notebook, or open the notebook.
 */
@Composable
fun ChineseLookupBottomSheet(
    selectedText: String,
    state: LookupUiState,
    isSaved: Boolean,
    pronounceFailed: Boolean,
    onRequestDismiss: () -> Unit,
    onPronounceClick: (String) -> Unit,
    onSaveClick: (DictionaryEntry) -> Unit,
    onOpenVocabularyClick: () -> Unit,
) {
    val scrollState = rememberScrollState()
    Column(
        modifier = Modifier
            .background(color = MaterialTheme.colorScheme.surface)
            .navigationBarsPadding()
            .verticalScroll(scrollState),
    ) {
        BottomSheetHandle(
            onRequestDismiss = onRequestDismiss,
            contentDescription = stringResource(R.string.a11y_action_label_collapse),
            modifier = Modifier.padding(vertical = 12.dp).align(Alignment.CenterHorizontally),
        )

        Column(
            modifier = Modifier.padding(
                start = HorizontalPadding,
                end = HorizontalPadding,
                bottom = BottomPadding,
            ),
            verticalArrangement = Arrangement.spacedBy(ContentSpacing),
        ) {
            Text(
                text = stringResource(R.string.chinese_lookup_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )

            when (state) {
                LookupUiState.Loading -> {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                    Text(
                        text = stringResource(R.string.chinese_lookup_loading),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                LookupUiState.NotFound -> {
                    Text(
                        text = selectedText,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(R.string.chinese_lookup_not_found),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.chinese_lookup_not_found_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                is LookupUiState.Found -> {
                    val entry = state.result.entry
                    Text(
                        text = entry.simp,
                        fontSize = 32.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (entry.trad != entry.simp) {
                        Text(
                            text = entry.trad,
                            fontSize = 20.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (entry.pinyin.isNotEmpty()) {
                        Text(
                            text = entry.pinyin,
                            fontSize = 20.sp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (state.result.matchedText != selectedText) {
                        Text(
                            text = stringResource(
                                R.string.chinese_lookup_matched_prefix,
                                state.result.matchedText,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        entry.hsk2?.let { level ->
                            HskBadge(stringResource(R.string.chinese_lookup_hsk2, level))
                        }
                        entry.hsk3?.let { level ->
                            HskBadge(stringResource(R.string.chinese_lookup_hsk3, level))
                        }
                    }

                    if (entry.hanVietDisplay.isNotEmpty()) {
                        MeaningSection(
                            label = stringResource(R.string.chinese_lookup_hanviet),
                            lines = listOf(entry.hanVietDisplay),
                        )
                    }
                    if (entry.viMeanings.isNotEmpty()) {
                        MeaningSection(
                            label = stringResource(R.string.chinese_lookup_meaning_vi),
                            lines = entry.viMeanings,
                        )
                    }
                    if (entry.enMeanings.isNotEmpty()) {
                        MeaningSection(
                            label = stringResource(R.string.chinese_lookup_meaning_en),
                            lines = entry.enMeanings,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilledButton(
                            text = stringResource(R.string.chinese_lookup_pronounce),
                            modifier = Modifier.weight(1f),
                            onClick = { onPronounceClick(entry.simp) },
                        )
                        OutlinedButton(
                            text = stringResource(
                                if (isSaved) {
                                    R.string.chinese_lookup_saved
                                } else {
                                    R.string.chinese_lookup_save
                                },
                            ),
                            modifier = Modifier.weight(1f),
                            enabled = !isSaved,
                            onClick = { onSaveClick(entry) },
                        )
                    }
                    if (pronounceFailed) {
                        Text(
                            text = stringResource(R.string.chinese_lookup_no_tts),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    OutlinedButton(
                        text = stringResource(R.string.chinese_lookup_open_vocab),
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenVocabularyClick,
                    )
                }
            }
        }
    }
}

@Composable
private fun HskBadge(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier
            .background(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = RoundedCornerShape(12.dp),
            )
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

@Composable
private fun MeaningSection(label: String, lines: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        lines.forEach { line ->
            Text(
                text = "• $line",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}
