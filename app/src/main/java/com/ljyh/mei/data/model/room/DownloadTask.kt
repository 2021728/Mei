package com.ljyh.mei.data.model.room

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "download_task")
data class DownloadTask(
    @PrimaryKey val songId: String,
    val url: String = "",
    val fileName: String = "",
    val fileType: String = "",
    val status: DownloadStatus = DownloadStatus.PENDING,
    val progress: Int = 0,
    val songTitle: String = "",
    val songArtist: String = "",
    val songAlbum: String = "",
    val songCover: String = "",
    val quality: String = "",
    val saveSeparateLyrics: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val requestedQuality: String? = null,
    /** What the chosen source announced for the delivered stream (may lie). */
    val claimedQuality: String? = null,
    /** What the downloaded file itself measured as after it landed on disk. */
    val verifiedQuality: String? = null,
    /** QualityVerdict name: MATCH / FALLBACK / BELOW_FLOOR / UNKNOWN / DURATION_MISMATCH. */
    val qualityVerdict: String? = null,
    /** FailureCode name, e.g. NO_SOURCE / LOCAL_FILE_MISSING / QUALITY_BELOW_FLOOR. */
    val failureCode: String? = null,
    val failureDetail: String? = null,
    val sourceName: String? = null,
    val reusedFromPlayback: Boolean? = null,
    /** MANUAL or AUTO_PLAY. */
    val origin: String? = null,
    val durationMs: Long? = null,
    /** Destination folder relative to external storage, e.g. Music/Mei/边听边下. */
    val relativePath: String? = null,
    /** Total bytes reported by HTTP; null when the server never stated a length. */
    val expectedBytes: Long? = null,
    /** Bytes already persisted in the staging cache (resumable). */
    val downloadedBytes: Long? = null,
    val etag: String? = null,
    val lastModified: String? = null,
    val retryCount: Int = 0,
    val nextRetryAt: Long? = null,
    /** Duration measured from the file itself. */
    val verifiedDurationMs: Long? = null,
    /** Size of the file that was actually published to MediaStore. */
    val actualBytes: Long? = null,
    /** IntegrityVerdict name: OK / TRUNCATED / SIZE_MISMATCH / DURATION_MISMATCH / UNDECODABLE. */
    val integrityVerdict: String? = null,
    /** MediaStore URI of the published file. */
    val publishedUri: String? = null,
)
