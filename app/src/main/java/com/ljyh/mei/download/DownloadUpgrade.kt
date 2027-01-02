package com.ljyh.mei.download

import com.ljyh.mei.playback.source.QualityTier

/**
 * Pure tier comparisons for the download upgrade path: a later request may replace a stored
 * file only when the delivered stream is strictly better than what is already on disk.
 */
internal object DownloadUpgrade {
    /** True when [requested] is a real upgrade over [existing]. Unknown existing means no upgrade. */
    fun isUpgrade(existing: QualityTier?, requested: QualityTier): Boolean =
        existing != null && requested.rank > existing.rank

    /** True when [delivered] strictly improves on [existing] (any tier is an improvement when none stored). */
    fun isImprovement(existing: QualityTier?, delivered: QualityTier): Boolean =
        existing == null || delivered.rank > existing.rank

    /**
     * Verdict recorded when the stored file stays in place because nothing better could be
     * delivered: MATCH only if the stored file already satisfies the request, otherwise FALLBACK.
     */
    fun keptExistingVerdict(requested: QualityTier, existing: QualityTier, durationMs: Long?): QualityVerdict {
        val raw = DownloadQualityJudge.verdict(requested, existing, durationMs, durationMs)
        return if (raw == QualityVerdict.MATCH) QualityVerdict.MATCH else QualityVerdict.FALLBACK
    }
}
