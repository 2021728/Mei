package com.ljyh.mei.download

import com.ljyh.mei.playback.source.QualityTier
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Result of comparing a file's measured quality with what the user asked for. */
enum class QualityVerdict { MATCH, FALLBACK, BELOW_FLOOR, UNKNOWN, DURATION_MISMATCH }

/** Machine-readable failure reason stored on the download task and shown by the UI. */
enum class FailureCode {
    NO_SOURCE,
    QUALITY_BELOW_FLOOR,
    QUALITY_UNKNOWN,
    DURATION_MISMATCH,
    HTTP_ERROR,
    IO_ERROR,
    INTERRUPTED,
    QUOTA_TIMEOUT,
    LOCAL_FILE_MISSING,
    LOCAL_FILE_UNPLAYABLE,
    /** Bytes on disk do not match what the source / HTTP said the file should be. */
    INCOMPLETE,
    /** The file failed the container / tail decode integrity check. */
    TRUNCATED,
    /** The server never stated a length and the file could not be validated against one. */
    LENGTH_UNKNOWN,
    /** The source URL expired (403/404/410) and could not be re-resolved. */
    SOURCE_EXPIRED,
    /** The file published to MediaStore does not match the verified file. */
    PUBLISH_MISMATCH,
}

object DownloadQualityJudge {
    /**
     * Duration tolerance shrinks with the song: 2 s for short tracks and at most 5 s (1%) for
     * long ones. The old flat 15 s let a file missing its last 10 seconds pass as complete.
     */
    fun toleranceMs(expectedMs: Long): Long {
        if (expectedMs <= 0) return MIN_DURATION_TOLERANCE_MS
        return max(MIN_DURATION_TOLERANCE_MS, min(MAX_DURATION_TOLERANCE_MS, expectedMs / 100))
    }

    /** Download walks stop at 320k; a request already below that keeps its own step. */
    fun floorFor(requested: QualityTier): QualityTier =
        if (requested.rank < QualityTier.High.rank) requested else QualityTier.High

    /**
     * Verdict for a freshly verified file. When either duration is unknown only the quality
     * comparison runs; the integrity verifier is responsible for catching truncation.
     */
    fun verdict(
        requested: QualityTier,
        verified: QualityTier?,
        durationMs: Long?,
        expectedDurationMs: Long?,
    ): QualityVerdict {
        if (verified == null) return QualityVerdict.UNKNOWN
        if (expectedDurationMs != null && expectedDurationMs > 0 &&
            durationMs != null && durationMs > 0 &&
            abs(expectedDurationMs - durationMs) > toleranceMs(expectedDurationMs)
        ) {
            return QualityVerdict.DURATION_MISMATCH
        }
        val floor = floorFor(requested)
        return when {
            verified.rank < floor.rank -> QualityVerdict.BELOW_FLOOR
            verified.rank < requested.rank -> QualityVerdict.FALLBACK
            else -> QualityVerdict.MATCH
        }
    }

    const val MIN_DURATION_TOLERANCE_MS = 2_000L
    const val MAX_DURATION_TOLERANCE_MS = 5_000L
}
