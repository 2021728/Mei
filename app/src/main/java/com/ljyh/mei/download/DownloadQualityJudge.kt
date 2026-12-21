package com.ljyh.mei.download

import com.ljyh.mei.playback.source.QualityTier
import kotlin.math.abs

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
}

object DownloadQualityJudge {
    const val DURATION_TOLERANCE_MS = 15_000L

    /** Download walks stop at 320k; a request already below that keeps its own step. */
    fun floorFor(requested: QualityTier): QualityTier =
        if (requested.rank < QualityTier.High.rank) requested else QualityTier.High

    fun verdict(
        requested: QualityTier,
        verified: QualityTier?,
        durationMs: Long?,
        expectedDurationMs: Long?,
    ): QualityVerdict {
        if (verified == null) return QualityVerdict.UNKNOWN
        if (expectedDurationMs != null && expectedDurationMs > 30_000 &&
            durationMs != null && durationMs > 0 &&
            abs(expectedDurationMs - durationMs) > DURATION_TOLERANCE_MS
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
}
