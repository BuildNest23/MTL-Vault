package com.example.data.database

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import com.example.data.database.entities.ChapterEntity
import com.example.data.model.ChapterSummary
import kotlinx.coroutines.flow.Flow

@Dao
interface ChapterDao {

    @Query("""
        SELECT id, novelId, orderIndex, title, wordCount, scrollPosition, read, readAt, createdAt, readingParagraphIndex 
        FROM chapters 
        WHERE novelId = :novelId 
        ORDER BY orderIndex ASC
    """)
    fun getChapterSummaries(novelId: String): Flow<List<ChapterSummary>>

    @Query("SELECT * FROM chapters WHERE novelId = :novelId ORDER BY orderIndex ASC")
    suspend fun getChaptersForNovelSync(novelId: String): List<ChapterEntity>

    @Query("SELECT * FROM chapters WHERE novelId = :novelId ORDER BY orderIndex ASC LIMIT 1")
    suspend fun getFirstChapterForNovelSync(novelId: String): ChapterEntity?

    @Query("SELECT * FROM chapters WHERE id = :id LIMIT 1")
    fun getChapterById(id: String): Flow<ChapterEntity?>

    @Query("SELECT * FROM chapters WHERE id = :id LIMIT 1")
    suspend fun getChapterByIdSync(id: String): ChapterEntity?

    @Query("SELECT * FROM chapters WHERE id IN (:ids) ORDER BY orderIndex ASC")
    suspend fun getChaptersByIdsSync(ids: List<String>): List<ChapterEntity>

    @Query("SELECT * FROM chapters WHERE novelId = :novelId AND orderIndex > :currentOrder ORDER BY orderIndex ASC LIMIT 1")
    suspend fun getNextChapter(novelId: String, currentOrder: Int): ChapterEntity?

    @Query("SELECT * FROM chapters WHERE novelId = :novelId AND orderIndex < :currentOrder ORDER BY orderIndex DESC LIMIT 1")
    suspend fun getPrevChapter(novelId: String, currentOrder: Int): ChapterEntity?

    @Query("SELECT title FROM chapters WHERE novelId = :novelId")
    suspend fun getChapterTitles(novelId: String): List<String>

    @Query("SELECT MAX(orderIndex) FROM chapters WHERE novelId = :novelId")
    suspend fun getMaxOrderIndex(novelId: String): Int?

    @Upsert
    suspend fun insertChapter(chapter: ChapterEntity)

    @Upsert
    suspend fun insertChapters(chapters: List<ChapterEntity>)

    @Update
    suspend fun updateChapter(chapter: ChapterEntity)

    /** Text of every chapter that contains an "@" (so it may hold speaker tags), in reading order. */
    @Query("SELECT content FROM chapters WHERE novelId = :novelId AND content LIKE '%@%' ORDER BY orderIndex")
    suspend fun getTaggedChapterContents(novelId: String): List<String>

    /** Saves only the text fields, so reading progress that changed meanwhile is never overwritten. */
    @Query("UPDATE chapters SET title = :title, content = :content, wordCount = :wordCount, updatedAt = :updatedAt WHERE id = :chapterId")
    suspend fun updateChapterText(chapterId: String, title: String, content: String, wordCount: Int, updatedAt: Long)

    /** Lowest chapter position among the given ids (null when none exist). */
    @Query("SELECT MIN(orderIndex) FROM chapters WHERE id IN (:ids)")
    suspend fun getMinOrderIndexForIds(ids: List<String>): Int?

    @Query("UPDATE chapters SET read = :read, readAt = :readAt WHERE id = :chapterId")
    suspend fun updateReadStatus(chapterId: String, read: Boolean, readAt: Long?)

    /** Marks every chapter of a novel read or unread in one go. */
    @Query("UPDATE chapters SET read = :read, readAt = :readAt WHERE novelId = :novelId")
    suspend fun updateReadStatusForNovel(novelId: String, read: Boolean, readAt: Long?)

    @Query("UPDATE chapters SET readingParagraphIndex = :paragraphIndex, scrollPosition = :scrollY WHERE id = :chapterId")
    suspend fun updateReadingPosition(chapterId: String, paragraphIndex: Int, scrollY: Int)

    @Query("DELETE FROM chapters WHERE id = :id")
    suspend fun deleteChapterById(id: String)

    @Query("DELETE FROM chapters WHERE id IN (:ids)")
    suspend fun deleteChaptersByIds(ids: List<String>)

    @Query("SELECT id FROM chapters WHERE novelId = :novelId AND orderIndex >= :orderIndex ORDER BY orderIndex ASC LIMIT 1")
    suspend fun getFirstChapterIdFrom(novelId: String, orderIndex: Int): String?

    @Query("SELECT id FROM chapters WHERE novelId = :novelId ORDER BY orderIndex DESC LIMIT 1")
    suspend fun getLastChapterId(novelId: String): String?

    @Query("DELETE FROM chapters WHERE novelId = :novelId")
    suspend fun deleteChaptersForNovel(novelId: String)

    @Query("DELETE FROM chapters")
    suspend fun deleteAllChapters()

    @Query("DELETE FROM chapters WHERE novelId NOT IN (SELECT id FROM novels)")
    suspend fun deleteOrphanedChapters(): Int

    @Query("SELECT COUNT(*) FROM chapters WHERE novelId IN (SELECT id FROM novels)")
    fun getTotalChapterCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM chapters WHERE read = 1 AND novelId IN (SELECT id FROM novels)")
    fun getTotalReadChapterCount(): Flow<Int>

    @Query("SELECT COALESCE(SUM(wordCount), 0) FROM chapters WHERE novelId IN (SELECT id FROM novels)")
    fun getTotalWordCount(): Flow<Long>

    @Query(
        "SELECT * FROM chapters WHERE novelId = :novelId " +
            "AND (content LIKE :pattern ESCAPE '\\' OR title LIKE :pattern ESCAPE '\\') " +
            "ORDER BY orderIndex ASC"
    )
    suspend fun searchChaptersInNovel(novelId: String, pattern: String): List<ChapterEntity>

    @Query(
        "SELECT * FROM chapters " +
            "WHERE (content LIKE :pattern ESCAPE '\\' OR title LIKE :pattern ESCAPE '\\') " +
            "ORDER BY updatedAt DESC LIMIT :limit"
    )
    suspend fun searchChaptersAcrossLibrary(pattern: String, limit: Int = 120): List<ChapterEntity>

}
