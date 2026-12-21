package com.ljyh.mei.playback.source

import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Recently resolved online streams for playback, offered to the download worker so it can reuse
 * the exact URL the player is using instead of asking the source chain (and its quota) again.
 */
@Singleton
class PlaybackStreamCache @Inject constructor() {

    data class Entry(
        val songId: String,
        val url: String,
        val headers: Map<String, String>,
        val fileType: String?,
        val tier: QualityTier?,
        val sourceName: String,
        val expiresAtMs: Long,
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    /** Overridable for tests. */
    internal var nowMs: () -> Long = System::currentTimeMillis

    fun record(
        songId: String,
        url: String,
        headers: Map<String, String>,
        fileType: String?,
        tier: QualityTier?,
        sourceName: String,
        expiresAtMs: Long,
    ) {
        if (expiresAtMs <= nowMs()) return
        if (entries.size >= MAX_ENTRIES && !entries.containsKey(songId)) {
            entries.keys.firstOrNull()?.let(entries::remove)
        }
        entries[songId] = Entry(songId, url, headers, fileType, tier, sourceName, expiresAtMs)
    }

    /**
     * Returns the stream if it is still fresh and at or above the lowest acceptable step. A cached
     * stream below the requested step is still reused while it stays within the fallback chain:
     * the playback layer just decided that is the best the chain could produce right now.
     */
    fun take(songId: String, acceptedTiers: List<QualityTier>): Entry? {
        val entry = entries[songId] ?: return null
        if (entry.expiresAtMs <= nowMs()) {
            entries.remove(songId, entry)
            return null
        }
        val tier = entry.tier ?: return null
        val floor = acceptedTiers.minOfOrNull { it.rank } ?: return null
        return entry.takeIf { tier.rank >= floor }
    }

    /** The decoded tier observed by the player is more trustworthy than the source's claim. */
    fun updateTier(songId: String, tier: QualityTier?) {
        if (tier == null) return
        entries.computeIfPresent(songId) { _, entry -> entry.copy(tier = tier) }
    }

    fun invalidate(songId: String) {
        entries.remove(songId)
    }

    fun clear() = entries.clear()

    private companion object {
        const val MAX_ENTRIES = 64
    }
}
