/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.chinese.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import kotlin.math.roundToInt

/**
 * One saved vocabulary card: a dictionary entry plus its SM-2 spaced
 * repetition state. The word itself is denormalized here (simplified,
 * traditional, pinyin, Hán Việt, Vietnamese meaning) so the notebook and the
 * review queue never need the 12 MB dictionary file open.
 *
 * `hsk2`/`hsk3` are the HSK 2.0 / 3.0 levels from OpenCidian (null when the
 * word is not an HSK word).
 */
@Entity(
    tableName = "vocabulary_cards",
    indices = [Index(value = ["simp", "pinyin"], unique = true)],
)
data class VocabularyCard(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val simp: String,
    val trad: String,
    val pinyin: String,
    val hanViet: String,
    val meaningVi: String,
    val meaningEn: String,
    val hsk2: Int?,
    val hsk3: Int?,
    /** SM-2 easiness factor, starts at 2.5, never below 1.3. */
    val easeFactor: Float = Sm2Scheduler.INITIAL_EASE_FACTOR,
    /** SM-2 repetition count: consecutive successful reviews. */
    val repetitions: Int = 0,
    /** SM-2 interval in whole days until the next review. */
    val intervalDays: Int = 0,
    /** Epoch millis when this card is next due. New cards are due immediately. */
    val dueAtMillis: Long,
    val createdAtMillis: Long,
    val lastReviewedAtMillis: Long?,
    val reviewCount: Int = 0,
)

@Dao
interface VocabularyDao {
    /** Insert or replace the same (simplified, pinyin) word; returns the row id. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(card: VocabularyCard): Long

    @Update
    suspend fun update(card: VocabularyCard)

    @Delete
    suspend fun delete(card: VocabularyCard)

    /** All saved words, newest first, observed for the notebook list. */
    @Query("SELECT * FROM vocabulary_cards ORDER BY createdAtMillis DESC")
    fun observeAll(): Flow<List<VocabularyCard>>

    /** Cards due for review at [nowMillis], oldest due first. */
    @Query("SELECT * FROM vocabulary_cards WHERE dueAtMillis <= :nowMillis ORDER BY dueAtMillis ASC")
    suspend fun getDue(nowMillis: Long): List<VocabularyCard>

    @Query("SELECT COUNT(*) FROM vocabulary_cards WHERE dueAtMillis <= :nowMillis")
    fun observeDueCount(nowMillis: Long): Flow<Int>

    @Query("SELECT COUNT(*) FROM vocabulary_cards")
    fun observeTotalCount(): Flow<Int>

    @Query("SELECT * FROM vocabulary_cards WHERE simp = :simp AND pinyin = :pinyin LIMIT 1")
    suspend fun findByWord(simp: String, pinyin: String): VocabularyCard?
}

/**
 * SM-2 spaced repetition (SuperMemo 2, Wozniak 1987), as used by Anki.
 *
 * Quality grades (the review buttons):
 * - [QUALITY_AGAIN] (1): forgotten — repetitions reset, interval restarts at 1 day.
 * - [QUALITY_HARD] (3): recalled with difficulty.
 * - [QUALITY_GOOD] (4): recalled normally.
 * - [QUALITY_EASY] (5): recalled effortlessly.
 *
 * Easiness update: `EF' = EF + (0.1 - (5-q) * (0.08 + (5-q) * 0.02))`,
 * floored at 1.3. Interval: 1st success → 1 day, 2nd → 6 days, then
 * `interval * EF` rounded. A failed review (q < 3) resets repetitions to 0
 * and schedules the card for tomorrow.
 */
object Sm2Scheduler {
    const val INITIAL_EASE_FACTOR = 2.5f
    const val MIN_EASE_FACTOR = 1.3f

    const val QUALITY_AGAIN = 1
    const val QUALITY_HARD = 3
    const val QUALITY_GOOD = 4
    const val QUALITY_EASY = 5

    private const val MILLIS_PER_DAY = 24L * 60 * 60 * 1000

    fun newCard(
        simp: String,
        trad: String,
        pinyin: String,
        hanViet: String,
        meaningVi: String,
        meaningEn: String,
        hsk2: Int?,
        hsk3: Int?,
        nowMillis: Long = System.currentTimeMillis(),
    ): VocabularyCard = VocabularyCard(
        simp = simp,
        trad = trad,
        pinyin = pinyin,
        hanViet = hanViet,
        meaningVi = meaningVi,
        meaningEn = meaningEn,
        hsk2 = hsk2,
        hsk3 = hsk3,
        dueAtMillis = nowMillis,
        createdAtMillis = nowMillis,
        lastReviewedAtMillis = null,
    )

    @Suppress("MagicNumber")
    fun review(card: VocabularyCard, quality: Int, nowMillis: Long = System.currentTimeMillis()): VocabularyCard {
        require(quality in 0..5) { "SM-2 quality must be 0..5, was $quality" }
        val easeFactor = (
            card.easeFactor + (0.1f - (5 - quality) * (0.08f + (5 - quality) * 0.02f))
            ).coerceAtLeast(MIN_EASE_FACTOR)
        val (repetitions, intervalDays) = if (quality < 3) {
            // Forgotten: start over, review again tomorrow.
            0 to 1
        } else {
            val nextRepetitions = card.repetitions + 1
            val nextInterval = when (nextRepetitions) {
                1 -> 1
                2 -> 6
                else -> (card.intervalDays * easeFactor).roundToInt().coerceAtLeast(1)
            }
            nextRepetitions to nextInterval
        }
        return card.copy(
            easeFactor = easeFactor,
            repetitions = repetitions,
            intervalDays = intervalDays,
            dueAtMillis = nowMillis + intervalDays * MILLIS_PER_DAY,
            lastReviewedAtMillis = nowMillis,
            reviewCount = card.reviewCount + 1,
        )
    }
}

@Database(entities = [VocabularyCard::class], version = 1, exportSchema = true)
abstract class ChineseLearningDatabase : RoomDatabase() {
    abstract fun vocabularyDao(): VocabularyDao

    companion object {
        private const val DATABASE_NAME = "chinese_learning.db"

        @Volatile private var instance: ChineseLearningDatabase? = null

        @Synchronized
        fun get(context: Context): ChineseLearningDatabase {
            instance?.let { return it }
            return Room.databaseBuilder(
                context.applicationContext,
                ChineseLearningDatabase::class.java,
                DATABASE_NAME,
            ).build().also { instance = it }
        }
    }
}
