package com.mozhi.reader.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.mozhi.reader.core.database.entity.ProactiveAnnotationJobEntity

@Dao
interface ProactiveAnnotationJobDao {
    @Query("DELETE FROM proactive_annotation_jobs WHERE bookId = :bookId")
    suspend fun deleteForBook(bookId: Long)

    @Query("SELECT * FROM proactive_annotation_jobs WHERE bookId = :bookId AND chapterIndex = :chapterIndex AND personaId = :personaId AND sourceRevision = :revision LIMIT 1")
    suspend fun find(bookId: Long, chapterIndex: Int, personaId: Long, revision: String): ProactiveAnnotationJobEntity?

    @Query("SELECT * FROM proactive_annotation_jobs WHERE bookId = :bookId ORDER BY updatedAt DESC, id DESC LIMIT 1")
    fun observeLatest(bookId: Long): kotlinx.coroutines.flow.Flow<ProactiveAnnotationJobEntity?>

    @Query("SELECT COUNT(*) FROM proactive_annotation_jobs WHERE bookId = :bookId AND status = 'FAILED' AND (failureReason IS NULL OR failureReason != 'invalid_paragraph_ledger')")
    fun observeRetryableFailedCount(bookId: Long): kotlinx.coroutines.flow.Flow<Int>

    @Query("UPDATE proactive_annotation_jobs SET attempts = 0, status = 'PAUSED', failureReason = NULL WHERE bookId = :bookId AND status = 'FAILED' AND (failureReason IS NULL OR failureReason != 'invalid_paragraph_ledger')")
    suspend fun allowRetry(bookId: Long): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(job: ProactiveAnnotationJobEntity): Long

    @Query("SELECT COUNT(*) FROM annotations WHERE proactiveJobId IS NOT NULL AND createdAt >= :since")
    suspend fun createdSince(since: Long): Int

    @Update
    suspend fun update(job: ProactiveAnnotationJobEntity)
}
