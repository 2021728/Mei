package com.ljyh.mei.di.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.ljyh.mei.data.model.room.DownloadStatus
import com.ljyh.mei.data.model.room.DownloadTask
import kotlinx.coroutines.flow.Flow

@Dao
interface DownloadDao {
    @Query("SELECT * FROM download_task WHERE songId = :songId")
    suspend fun getBySongId(songId: String): DownloadTask?

    @Query("SELECT * FROM download_task ORDER BY createdAt DESC")
    fun getAll(): Flow<List<DownloadTask>>

    @Query("SELECT COUNT(*) FROM download_task WHERE status IN ('PENDING','WAITING_QUOTA','RESOLVING','DOWNLOADING','VERIFYING')")
    fun activeCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(task: DownloadTask)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(tasks: List<DownloadTask>)

    @Query("UPDATE download_task SET status = :status, progress = :progress, updatedAt = :time WHERE songId = :songId")
    suspend fun updateProgress(songId: String, status: DownloadStatus, progress: Int, time: Long)

    @Query("UPDATE download_task SET url = :url, fileName = :fileName, fileType = :fileType WHERE songId = :songId")
    suspend fun updateFileInfo(songId: String, url: String, fileName: String, fileType: String)

    @Query("UPDATE download_task SET status = :status, updatedAt = :time WHERE songId = :songId")
    suspend fun updateStatus(songId: String, status: DownloadStatus, time: Long = System.currentTimeMillis())

    @Query("UPDATE download_task SET sourceName = :sourceName WHERE songId = :songId")
    suspend fun updateSourceName(songId: String, sourceName: String?)

    @Query("UPDATE download_task SET reusedFromPlayback = :reused WHERE songId = :songId")
    suspend fun updateReused(songId: String, reused: Boolean)

    @Query("""
        UPDATE download_task
        SET status = 'FAILED', failureCode = :code, failureDetail = :detail,
            verifiedQuality = NULL, qualityVerdict = NULL, updatedAt = :time
        WHERE songId = :songId
    """)
    suspend fun fail(songId: String, code: String, detail: String, time: Long)

    @Query("""
        UPDATE download_task
        SET status = 'COMPLETED', progress = 100, fileName = :fileName, fileType = :fileType,
            quality = :quality, claimedQuality = :claimedQuality, verifiedQuality = :quality,
            qualityVerdict = :verdict, failureCode = NULL, failureDetail = NULL, updatedAt = :time
        WHERE songId = :songId
    """)
    suspend fun completeVerified(
        songId: String,
        fileName: String,
        fileType: String,
        quality: String,
        claimedQuality: String?,
        verdict: String,
        time: Long,
    )

    /** Keeps an already verified file (existing song / existing MediaStore entry) as complete. */
    @Query("""
        UPDATE download_task
        SET status = 'COMPLETED', progress = 100, quality = :quality,
            verifiedQuality = :quality, qualityVerdict = :verdict,
            failureCode = NULL, failureDetail = NULL, updatedAt = :time
        WHERE songId = :songId
    """)
    suspend fun completeExisting(songId: String, quality: String, verdict: String, time: Long)

    /** Retry clears the previous failure and verification result before the worker runs again. */
    @Query("""
        UPDATE download_task
        SET status = 'PENDING', progress = 0, failureCode = NULL, failureDetail = NULL,
            verifiedQuality = NULL, qualityVerdict = NULL, updatedAt = :time
        WHERE songId = :songId
    """)
    suspend fun retryReset(songId: String, time: Long)

    /** A rescan found the completed file missing or unreadable. */
    @Query("""
        UPDATE download_task
        SET status = 'FAILED', failureCode = :code, failureDetail = :detail, updatedAt = :time
        WHERE songId = :songId AND status = 'COMPLETED'
    """)
    suspend fun markLocalIssue(songId: String, code: String, detail: String, time: Long)

    /** A rescan found the file again and it verified; undo a previous local-file failure. */
    @Query("""
        UPDATE download_task
        SET status = 'COMPLETED', progress = 100, failureCode = NULL, failureDetail = NULL,
            updatedAt = :time
        WHERE songId = :songId AND status = 'FAILED' AND failureCode LIKE 'LOCAL_FILE_%'
    """)
    suspend fun clearLocalIssue(songId: String, time: Long)

    @Query("DELETE FROM download_task WHERE songId = :songId")
    suspend fun delete(songId: String)

    @Query("DELETE FROM download_task")
    suspend fun deleteAll()

    @Query("UPDATE download_task SET status = 'FAILED', failureCode = COALESCE(failureCode, 'INTERRUPTED') WHERE status IN ('PENDING','WAITING_QUOTA','RESOLVING','DOWNLOADING','VERIFYING')")
    suspend fun markAllDownloadingAsFailed()
}
