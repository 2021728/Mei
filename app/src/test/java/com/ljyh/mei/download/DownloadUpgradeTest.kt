package com.ljyh.mei.download

import com.ljyh.mei.playback.source.QualityTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadUpgradeTest {

    @Test fun onlyAStrictlyHigherRequestCountsAsAnUpgrade() {
        assertTrue(DownloadUpgrade.isUpgrade(QualityTier.High, QualityTier.Lossless))
        assertTrue(DownloadUpgrade.isUpgrade(QualityTier.Low, QualityTier.HiRes))
        assertFalse(DownloadUpgrade.isUpgrade(QualityTier.High, QualityTier.High))
        assertFalse(DownloadUpgrade.isUpgrade(QualityTier.Lossless, QualityTier.High))
        assertFalse(DownloadUpgrade.isUpgrade(null, QualityTier.HiRes))
    }

    @Test fun deliveredStreamMustStrictlyImproveOnTheStoredFile() {
        assertTrue(DownloadUpgrade.isImprovement(QualityTier.High, QualityTier.Lossless))
        assertFalse(DownloadUpgrade.isImprovement(QualityTier.High, QualityTier.High))
        assertFalse(DownloadUpgrade.isImprovement(QualityTier.High, QualityTier.Low))
        // A fresh download has no baseline, so any verified tier is publishable.
        assertTrue(DownloadUpgrade.isImprovement(null, QualityTier.Low))
    }

    @Test fun keptExistingVerdictIsMatchOnlyWhenExistingSatisfiesRequest() {
        assertEquals(
            QualityVerdict.MATCH,
            DownloadUpgrade.keptExistingVerdict(QualityTier.High, QualityTier.High, 200_000),
        )
        assertEquals(
            QualityVerdict.MATCH,
            DownloadUpgrade.keptExistingVerdict(QualityTier.Low, QualityTier.High, 200_000),
        )
        assertEquals(
            QualityVerdict.FALLBACK,
            DownloadUpgrade.keptExistingVerdict(QualityTier.Lossless, QualityTier.High, 200_000),
        )
        // Stored file is below the upgrade floor but still the best on offer: keep it as fallback.
        assertEquals(
            QualityVerdict.FALLBACK,
            DownloadUpgrade.keptExistingVerdict(QualityTier.HiRes, QualityTier.Low, 200_000),
        )
    }
}
