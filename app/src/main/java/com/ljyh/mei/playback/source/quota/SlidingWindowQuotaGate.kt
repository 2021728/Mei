package com.ljyh.mei.playback.source.quota

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Per-key 60 s sliding window. Counters live in process memory (a restart resets them) and every
 * acquisition is atomic under one mutex so concurrent downloads and playback cannot overspend.
 */
@Singleton
class SlidingWindowQuotaGate @Inject constructor(
    private val rules: SourceQuotaRulesSource,
) : QuotaGate {

    /** Overridable for tests. */
    internal var nowMs: () -> Long = System::currentTimeMillis

    private val mutex = Mutex()
    private val windows = HashMap<String, ArrayDeque<Long>>()

    override suspend fun tryAcquire(keys: List<String>): Boolean =
        tryAcquireInternal(activeRules(keys))

    override suspend fun acquire(
        keys: List<String>,
        maxWaitMs: Long,
        onWait: suspend (Long) -> Unit,
    ): Boolean {
        val deadline = nowMs() + maxWaitMs
        var announced = false
        while (true) {
            val active = activeRules(keys)
            if (active.isEmpty()) return true
            if (tryAcquireInternal(active)) return true
            val waitMs = nextWaitMs(active)
            val remaining = deadline - nowMs()
            if (remaining <= 0) return false
            if (!announced) {
                announced = true
                onWait(waitMs)
            }
            delay(minOf(waitMs, remaining).coerceAtLeast(MIN_POLL_MS))
        }
    }

    override suspend fun usedLastMinute(key: String): Int = mutex.withLock {
        prune(nowMs())
        windows[key]?.size ?: 0
    }

    private suspend fun activeRules(keys: List<String>): Map<String, Int> {
        if (keys.isEmpty()) return emptyMap()
        val all = rules.rules()
        return keys.mapNotNull { key -> all[key]?.takeIf { it > 0 }?.let { key to it } }.toMap()
    }

    private suspend fun tryAcquireInternal(active: Map<String, Int>): Boolean {
        if (active.isEmpty()) return true
        return mutex.withLock {
            val now = nowMs()
            prune(now)
            val blocked = active.any { (key, limit) -> (windows[key]?.size ?: 0) >= limit }
            if (blocked) return@withLock false
            active.keys.forEach { key ->
                windows.getOrPut(key) { ArrayDeque() }.addLast(now)
            }
            true
        }
    }

    private suspend fun nextWaitMs(active: Map<String, Int>): Long = mutex.withLock {
        val now = nowMs()
        prune(now)
        active.entries.minOf { (key, limit) ->
            val queue = windows[key]
            val oldest = if (queue == null || queue.size < limit) now else queue.first()
            (oldest + WINDOW_MS - now).coerceAtLeast(MIN_POLL_MS)
        }
    }

    private fun prune(now: Long) {
        val cutoff = now - WINDOW_MS
        val iterator = windows.entries.iterator()
        while (iterator.hasNext()) {
            val queue = iterator.next().value
            while (queue.isNotEmpty() && queue.first() <= cutoff) queue.removeFirst()
            if (queue.isEmpty()) iterator.remove()
        }
    }

    private companion object {
        const val WINDOW_MS = 60_000L
        const val MIN_POLL_MS = 100L
    }
}
