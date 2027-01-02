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

    @Query("SELECT * FROM download_task WHERE status = 'COMPLETED' ORDER BY updatedAt DESC")
    fun getCompleted(): Flow<List<DownloadTask>>

    /**
     * Completed downloads plus retryable failures: local files missing/corrupt or a re-download
     * of a song that still has a library entry (so a failed retry never hides the song). Active
     * tasks for songs that already exist stay listed too, so a quality upgrade never makes the
     * row vanish while the new file is being fetched.
     */
    @Query("""
        SELECT * FROM download_task
        WHERE status = 'COMPLETED'
           OR (status = 'FAILED' AND (
                failureCode LIKE 'LOCAL_FILE_%'
                OR songId IN (SELECT id FROM song)
           ))
           OR (status IN ('PENDING','WAITING_QUOTA','WAITING_NETWORK','WAITING_RETRY',
                          'RESOLVING','DOWNLOADING','VERIFYING','PUBLISHING')
               AND songId IN (SELECT id FROM song))
        ORDER BY updatedAt DESC
    """)
    fun getDownloadedLibrary(): Flow<List<DownloadTask>>

    @Query("SELECT COUNT(*) FROM download_task WHERE status = 'COMPLETED'")
    fun completedCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM download_task WHERE status IN ('PENDING','WAITING_QUOTA','WAITING_NETWORK','WAITING_RETRY','RESOLVING','DOWNLOADING','VERIFYING','PUBLISHING')")
    fun activeCount(): Flow<Int>

    /** Runnable queue snapshot: manual tasks first, then oldest first. */
    @Query("""
        SELECT * FROM download_task
        WHERE status IN ('PENDING','WAITING_NETWORK','WAITING_RETRY','RESOLVING','DOWNLOADING','VERIFYING','PUBLISHING')
        ORDER BY CASE WHEN origin = 'AUTO_PLAY' THEN 1 ELSE 0 END, createdAt ASC
    """)
    suspend fun getQueue(): List<DownloadTask>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(task: DownloadTask)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(tasks: List<DownloadTask>)

    @Query("UPDATE download_task SET status = :status, progress = :progress, updatedAt = :time WHERE songId = :songId")
    suspend fun updateProgress(songId: String, status: DownloadStatus, progress: Int, time: Long)

    /** Progress + resume bookkeeping for the staging cache. */
    @Query("""
        UPDATE download_task
        SET status = :status, progress = :progress, downloadedBytes = :bytes,
            expectedBytes = COALESCE(:expected, expectedBytes),
            etag = COALESCE(:etag, etag),
            lastModified = COALESCE(:lastModified, lastModified),
            updatedAt = :time
        WHERE songId = :songId
    """)
    suspend fun updateDownloadState(
        songId: String,
        status: DownloadStatus,
        progress: Int,
        bytes: Long,
        expected: Long?,
        etag: String?,
        lastModified: String?,
        time: Long,
    )

    @Query("UPDATE download_task SET url = :url, fileName = :fileName, fileType = :fileType WHERE songId = :songId")
    suspend fun updateFileInfo(songId: String, url: String, fileName: String, fileType: String)

    @Query("UPDATE download_task SET status = :status, updatedAt = :time WHERE songId = :songId")
    suspend fun updateStatus(songId: String, status: DownloadStatus, time: Long = System.currentTimeMillis())

    @Query("UPDATE download_task SET sourceName = :sourceName WHERE songId = :songId")
    suspend fun updateSourceName(songId: String, sourceName: String?)

    @Query("UPDATE download_task SET reusedFromPlayback = :reused WHERE songId = :songId")
    suspend fun updateReused(songId: String, reused: Boolean)

    @Query("UPDATE download_task SET status = 'WAITING_NETWORK', updatedAt = :time WHERE songId = :songId")
    suspend fun markWaitingNetwork(songId: String, time: Long)

    /** Network came back: re-queue every task that was waiting for an unmetered connection. */
    @Query("UPDATE download_task SET status = 'PENDING', updatedAt = :time WHERE status = 'WAITING_NETWORK'")
    suspend fun releaseWaitingNetwork(time: Long)

    @Query("""
        UPDATE download_task
        SET status = 'WAITING_RETRY', failureCode = :code, failureDetail = :detail,
            retryCount = retryCount + 1, nextRetryAt = :nextRetryAt, updatedAt = :time
        WHERE songId = :songId
    """)
    suspend fun markRetry(songId: String, code: String, detail: String, nextRetryAt: Long, time: Long)

    @Query("""
        UPDATE download_task
        SET status = 'FAILED', failureCode = :code, failureDetail = :detail,
            verifiedQuality = NULL, qualityVerdict = NULL, nextRetryAt = NULL, updatedAt = :time
        WHERE songId = :songId
    """)
    suspend fun fail(songId: String, code: String, detail: String, time: Long)

    /** Failure with the integrity verdict recorded (truncated, size mismatch, ...). */
    @Query("""
        UPDATE download_task
        SET status = 'FAILED', failureCode = :code, failureDetail = :detail,
            integrityVerdict = :integrity, verifiedQuality = NULL, qualityVerdict = NULL,
            nextRetryAt = NULL, updatedAt = :time
        WHERE songId = :songId
    """)
    suspend fun failWithIntegrity(songId: String, code: String, detail: String, integrity: String?, time: Long)

    @Query("""
        UPDATE download_task
        SET status = 'COMPLETED', progress = 100, fileName = :fileName, fileType = :fileType,
            quality = :quality, claimedQuality = :claimedQuality, verifiedQuality = :quality,
            qualityVerdict = :verdict, failureCode = NULL, failureDetail = NULL,
            verifiedDurationMs = :durationMs, actualBytes = :actualBytes,
            integrityVerdict = :integrity, publishedUri = :publishedUri,
            downloadedBytes = :actualBytes, nextRetryAt = NULL, updatedAt = :time
        WHERE songId = :songId
    """)
    suspend fun completeVerified(
        songId: String,
        fileName: String,
        fileType: String,
        quality: String,
        claimedQuality: String?,
        verdict: String,
        durationMs: Long,
        actualBytes: Long,
        integrity: String,
        publishedUri: String?,
        time: Long,
    )

    /** Keeps an already verified file (existing song / existing MediaStore entry) as complete. */
    @Query("""
        UPDATE download_task
        SET status = 'COMPLETED', progress = 100, quality = :quality,
            verifiedQuality = :quality, qualityVerdict = :verdict,
            verifiedDurationMs = :durationMs, actualBytes = :actualBytes,
            integrityVerdict = 'OK', publishedUri = :publishedUri,
            failureCode = NULL, failureDetail = NULL, nextRetryAt = NULL, updatedAt = :time
        WHERE songId = :songId
    """)
    suspend fun completeExisting(
        songId: String,
        quality: String,
        verdict: String,
        durationMs: Long,
        actualBytes: Long,
        publishedUri: String?,
        time: Long,
    )

    /** Retry clears the previous failure but keeps staged bytes so the download resumes. */
    @Query("""
        UPDATE download_task
        SET status = 'PENDING', progress = 0, failureCode = NULL, failureDetail = NULL,
            verifiedQuality = NULL, qualityVerdict = NULL, retryCount = 0, nextRetryAt = NULL,
            updatedAt = :time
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

    @Query("""
        UPDATE download_task SET status = 'PENDING', updatedAt = :time
        WHERE status IN ('RESOLVING','DOWNLOADING','VERIFYING','PUBLISHING')
    """)
    suspend fun resetStaleActive(time: Long)

    @Query("UPDATE download_task SET status = 'FAILED', failureCode = COALESCE(failureCode, 'INTERRUPTED') WHERE status IN ('PENDING','WAITING_QUOTA','WAITING_NETWORK','WAITING_RETRY','RESOLVING','DOWNLOADING','VERIFYING','PUBLISHING')")
    suspend fun markAllDownloadingAsFailed()
}
