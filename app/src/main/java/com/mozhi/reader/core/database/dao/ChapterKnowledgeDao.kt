package com.mozhi.reader.core.database.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import com.mozhi.reader.core.database.entity.ChapterKnowledgeEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ChapterKnowledgeDao {
    @Query("SELECT * FROM chapter_knowledge WHERE bookId = :bookId ORDER BY chapterIndex")
    fun observe(bookId: Long): Flow<List<ChapterKnowledgeEntity>>

    @Query("SELECT * FROM chapter_knowledge WHERE bookId = :bookId AND chapterIndex = :chapterIndex")
    suspend fun get(bookId: Long, chapterIndex: Int): ChapterKnowledgeEntity?

    @Query("SELECT * FROM chapter_knowledge WHERE bookId = :bookId AND chapterIndex < :beforeChapter ORDER BY chapterIndex")
    suspend fun getBefore(bookId: Long, beforeChapter: Int): List<ChapterKnowledgeEntity>

    @Query("SELECT COALESCE(MAX(createdAt),0) + COUNT(*) FROM chapter_knowledge WHERE bookId = :bookId AND chapterIndex < :beforeChapter")
    suspend fun mapStamp(bookId: Long, beforeChapter: Int): Long

    @Query("SELECT * FROM chapter_knowledge WHERE bookId = :bookId AND chapterIndex BETWEEN :first AND :last ORDER BY chapterIndex")
    suspend fun range(bookId: Long, first: Int, last: Int): List<ChapterKnowledgeEntity>

    @Query("UPDATE chapter_knowledge SET contentJson=:next, createdAt=MAX(createdAt+1,:updated) WHERE bookId=:bookId AND chapterIndex=:last AND sourceRevision=:revision AND contentJson=:old")
    suspend fun updateBands(bookId: Long, last: Int, revision: String, old: String, next: String, updated: Long): Int

    @Upsert
    suspend fun save(entry: ChapterKnowledgeEntity)

    @Query("DELETE FROM chapter_knowledge WHERE bookId = :bookId AND chapterIndex = :chapterIndex")
    suspend fun delete(bookId: Long, chapterIndex: Int)
}
