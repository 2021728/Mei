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
)
