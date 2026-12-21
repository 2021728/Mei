package com.ljyh.mei.playback.source.quota

/** Well-known quota keys; LX scripts add `lx:<scriptId>` entries dynamically. */
object QuotaKeys {
    const val NETEASE = "netease"
    const val UNBLOCK = "unblock"
    const val LX_GROUP = "lxGroup"

    fun lxScript(scriptId: String): String = "lx:$scriptId"
}

/**
 * How a caller reacts when a quota is exhausted. Playback uses [TryOnly] so it never blocks on a
 * throttled source; downloads use [Wait] and surface the wait to the download manager.
 */
sealed interface QuotaPolicy {
    data object TryOnly : QuotaPolicy
    data class Wait(
        val maxWaitMs: Long,
        val onWait: suspend (Long) -> Unit = {},
    ) : QuotaPolicy
}

interface QuotaGate {
    /** Consumes one slot per configured key atomically, or consumes nothing. */
    suspend fun tryAcquire(keys: List<String>): Boolean

    /** Waits until a slot opens or [maxWaitMs] elapses; [onWait] fires once with the estimate. */
    suspend fun acquire(keys: List<String>, maxWaitMs: Long, onWait: suspend (Long) -> Unit = {}): Boolean

    suspend fun usedLastMinute(key: String): Int
}

object NoQuotaGate : QuotaGate {
    override suspend fun tryAcquire(keys: List<String>): Boolean = true
    override suspend fun acquire(keys: List<String>, maxWaitMs: Long, onWait: suspend (Long) -> Unit): Boolean = true
    override suspend fun usedLastMinute(key: String): Int = 0
}
