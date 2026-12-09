/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.chinese

import kotlinx.coroutines.flow.Flow
import org.mozilla.fenix.chinese.db.ChineseLearningDatabase
import org.mozilla.fenix.chinese.db.Sm2Scheduler
import org.mozilla.fenix.chinese.db.VocabularyCard

/**
 * Vocabulary notebook storage: save looked-up words, list them, and run
 * SM-2 reviews. The Room database is created lazily by
 * [ChineseLearningDatabase.get] — nothing is opened until the first save.
 */
class ChineseVocabularyRepository(
    database: ChineseLearningDatabase,
) {
    private val dao = database.vocabularyDao()

    /** All saved words, newest first. */
    fun observeAll(): Flow<List<VocabularyCard>> = dao.observeAll()

    fun observeDueCount(nowMillis: Long = System.currentTimeMillis()): Flow<Int> =
        dao.observeDueCount(nowMillis)

    fun observeTotalCount(): Flow<Int> = dao.observeTotalCount()

    /** Cards due for review right now, oldest due first. */
    suspend fun getDueCards(nowMillis: Long = System.currentTimeMillis()): List<VocabularyCard> =
        dao.getDue(nowMillis)

    /** Saves a looked-up word; returns true when it was newly saved, false when it was already there. */
    suspend fun save(entry: DictionaryEntry): Boolean {
        val existing = dao.findByWord(entry.simp, entry.pinyin)
        if (existing != null) return false
        dao.upsert(
            Sm2Scheduler.newCard(
                simp = entry.simp,
                trad = entry.trad,
                pinyin = entry.pinyin,
                hanViet = entry.hanVietDisplay,
                meaningVi = entry.viMeanings.joinToString("; "),
                meaningEn = entry.enMeanings.joinToString("; "),
                hsk2 = entry.hsk2,
                hsk3 = entry.hsk3,
            ),
        )
        return true
    }

    /** Records one SM-2 review of [card] with the given quality grade (see [Sm2Scheduler]). */
    suspend fun review(card: VocabularyCard, quality: Int) {
        dao.update(Sm2Scheduler.review(card, quality))
    }

    suspend fun delete(card: VocabularyCard) {
        dao.delete(card)
    }
}
