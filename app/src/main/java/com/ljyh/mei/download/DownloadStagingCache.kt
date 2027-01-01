package com.ljyh.mei.download

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * App-private staging area for in-flight downloads. A `.part` file holds the bytes already
 * received so a retry, a process restart or a network switch can resume with a Range request
 * instead of starting over. Only files that pass [AudioIntegrityVerifier] are ever published;
 * playback's Media3 cache is a separate, evictable streaming cache and never feeds downloads.
 */
@Singleton
class DownloadStagingCache internal constructor(private val rootDir: File) {

    @Inject
    constructor(@ApplicationContext context: Context) :
        this(File(context.filesDir, "download_cache/v1"))

    /** Overridable for tests. */
    internal var nowMs: () -> Long = System::currentTimeMillis

    fun dir(): File {
        if (!rootDir.isDirectory) rootDir.mkdirs()
        return rootDir
    }

    fun fileFor(songId: String, requestedQuality: String): File =
        File(dir(), fileNameFor(songId, requestedQuality))

    fun fileNameFor(songId: String, requestedQuality: String): String =
        "${safePrefix(songId)}_${hash(songId, requestedQuality)}.part"

    fun sizeOf(songId: String, requestedQuality: String): Long =
        fileFor(songId, requestedQuality).let { if (it.isFile) it.length() else 0L }

    fun discard(songId: String, requestedQuality: String) {
        runCatching { fileFor(songId, requestedQuality).delete() }
    }

    fun discardAll() {
        runCatching { dir().listFiles()?.forEach { it.delete() } }
    }

    /** Removes staged files that no task refers to any more (task deleted / replaced). */
    fun sweepOrphans(knownFileNames: Set<String>): Int {
        val files = dir().listFiles() ?: return 0
        var removed = 0
        files.filter { it.name.endsWith(PART_SUFFIX) && it.name !in knownFileNames }.forEach {
            if (it.delete()) removed++
        }
        return removed
    }

    /** Drops staged files older than [maxAgeMs] unless their task is protected. */
    fun deleteExpired(
        protectedNames: Set<String>,
        maxAgeMs: Long = RETENTION_MS,
        now: Long = nowMs(),
    ): Int {
        val files = dir().listFiles() ?: return 0
        var removed = 0
        files.filter {
            it.name.endsWith(PART_SUFFIX) && it.name !in protectedNames &&
                now - it.lastModified() > maxAgeMs
        }.forEach { if (it.delete()) removed++ }
        return removed
    }

    fun totalBytes(): Long =
        dir().listFiles()?.filter { it.name.endsWith(PART_SUFFIX) }?.sumOf { it.length() } ?: 0L

    /**
     * Keeps the staging directory under [maxBytes] by evicting the least recently written
     * unprotected `.part` files. Active and paused tasks are always protected by the caller.
     */
    fun evictIfNeeded(protectedNames: Set<String>, maxBytes: Long = MAX_BYTES): Long {
        var total = totalBytes()
        if (total <= maxBytes) return 0L
        var freed = 0L
        val candidates = (dir().listFiles() ?: return 0L)
            .filter { it.name.endsWith(PART_SUFFIX) && it.name !in protectedNames }
            .sortedBy { it.lastModified() }
        for (file in candidates) {
            if (total <= maxBytes) break
            val size = file.length()
            if (file.delete()) {
                total -= size
                freed += size
            }
        }
        return freed
    }

    private fun safePrefix(songId: String): String =
        songId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(40).ifBlank { "song" }

    private fun hash(songId: String, requestedQuality: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$songId|$requestedQuality".toByteArray(Charsets.UTF_8))
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val PART_SUFFIX = ".part"
        const val MAX_BYTES = 2L * 1024 * 1024 * 1024
        const val RETENTION_MS = 7L * 24 * 60 * 60 * 1000
    }
}
