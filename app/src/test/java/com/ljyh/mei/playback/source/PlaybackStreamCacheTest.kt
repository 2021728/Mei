package com.ljyh.mei.playback.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackStreamCacheTest {

    private fun cache(now: () -> Long): PlaybackStreamCache =
        PlaybackStreamCache().apply { nowMs = now }

    @Test fun freshStreamIsReusedWhenItMeetsTheFloor() {
        val cache = cache { 1_000L }
        cache.record("42", "https://example.test/a.mp3", emptyMap(), "mp3", QualityTier.High, "网易云", 60_000L)
        assertNotNull(cache.take("42", listOf(QualityTier.Lossless, QualityTier.High)))
        // A request whose floor is above the stream must not reuse it.
        assertNull(cache.take("42", listOf(QualityTier.Lossless)))
        assertNull(cache.take("unknown", listOf(QualityTier.Low)))
    }

    @Test fun expiredStreamsAreDropped() {
        var now = 0L
        val cache = cache { now }
        cache.record("42", "https://example.test/a.flac", emptyMap(), "flac", QualityTier.Lossless, "LX", 5_000L)
        assertNotNull(cache.take("42", listOf(QualityTier.Lossless)))
        now = 5_000L
        assertNull(cache.take("42", listOf(QualityTier.Low)))
    }

    @Test fun decodedTierOverridesTheSourceClaim() {
        val cache = cache { 1_000L }
        cache.record("42", "https://example.test/a.flac", emptyMap(), "flac", QualityTier.Lossless, "某音源", 60_000L)
        // The script claimed lossless; the decoder measured 320k.
        cache.updateTier("42", QualityTier.High)
        assertEquals(QualityTier.High, cache.take("42", listOf(QualityTier.Low))?.tier)
        assertNull(cache.take("42", listOf(QualityTier.Lossless)))
    }

    @Test fun invalidateRemovesTheEntry() {
        val cache = cache { 1_000L }
        cache.record("42", "https://example.test/a.mp3", emptyMap(), "mp3", QualityTier.High, "网易云", 60_000L)
        cache.invalidate("42")
        assertNull(cache.take("42", listOf(QualityTier.Low)))
    }

    @Test fun aStreamWithoutATierIsNotReused() {
        val cache = cache { 1_000L }
        cache.record("42", "https://example.test/a", emptyMap(), null, null, "解灰", 60_000L)
        assertNull(cache.take("42", listOf(QualityTier.Low)))
    }
}
