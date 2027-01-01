package com.ljyh.mei.download

import android.content.Context
import android.net.Uri
import com.ljyh.mei.data.model.room.DownloadStatus
import com.ljyh.mei.data.model.room.LocalSource
import com.ljyh.mei.data.model.room.LocalSourceState
import com.ljyh.mei.data.model.room.SourceType
import com.ljyh.mei.di.dao.DownloadDao
import com.ljyh.mei.di.dao.LocalSourceDao
import com.ljyh.mei.di.dao.SongDao
import com.ljyh.mei.playback.source.QualityTier
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import kotlin.math.abs
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps the `local_source` ledger truthful so "local first" never hands playback a file that was
 * deleted, moved or is unreadable. The cheap gate runs on every resolve; a full header scan runs
 * on app start, periodically, after downloads and on demand from download management.
 */
@Singleton
class LocalSourceRegistry @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val localSourceDao: LocalSourceDao,
    private val songDao: SongDao,
    private val downloadDao: DownloadDao,
    private val verifier: DownloadedAudioVerifier,
    private val integrity: AudioIntegrityVerifier,
) {
    data class ScanSummary(val total: Int, val ok: Int, val missing: Int, val corrupt: Int)

    private data class Probe(
        val accessible: Boolean,
        val facts: DownloadedAudioVerifier.Facts?,
        val tier: QualityTier?,
        val sizeBytes: Long,
        val modifiedAt: Long,
    )

    private val scanMutex = Mutex()
    /** Synchronous veto set by playback failures; checked before any DB read. */
    private val vetoed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val scope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO,
    )

    /**
     * Hot-path gate for local-first playback. A cached row that is not OK vetoes the local file
     * until a scan proves it healthy again; a healthy row still gets a cheap accessibility check
     * so a file deleted while the app is running immediately falls through to online sources.
     */
    suspend fun isPlayableSource(songId: String, path: String): Boolean {
        if (songId in vetoed) return false
        val stored = localSourceDao.get(songId)
        if (stored != null && stored.path == path && stored.state != LocalSourceState.OK.name) {
            return false
        }
        if (!accessible(path)) {
            markState(songId, path, LocalSourceState.MISSING, "本地文件已丢失或无法读取")
            return false
        }
        if (stored != null && stored.path == path) return true
        // First sighting (downloads from before the ledger existed): verify the header once.
        val probe = probe(path)
        return when {
            !probe.accessible -> {
                markState(songId, path, LocalSourceState.MISSING, "本地文件已丢失或无法读取")
                false
            }
            probe.tier == null -> {
                markState(songId, path, LocalSourceState.CORRUPT, "无法识别音频格式或文件已损坏")
                false
            }
            else -> {
                upsert(songId, path, LocalSourceState.OK, probe, "")
                true
            }
        }
    }

    /** Records a freshly downloaded and verified file; the worker already measured it. */
    suspend fun recordVerifiedDownload(
        songId: String,
        path: String,
        facts: DownloadedAudioVerifier.Facts?,
        tier: QualityTier,
        durationMs: Long,
    ) {
        val now = System.currentTimeMillis()
        localSourceDao.upsert(
            LocalSource(
                songId = songId,
                path = path,
                sourceType = SourceType.DOWNLOAD.name,
                state = LocalSourceState.OK.name,
                sizeBytes = facts?.let { currentSize(path) } ?: currentSize(path),
                modifiedAt = now,
                container = facts?.container,
                tier = tier.name,
                durationMs = durationMs,
                checkedAt = now,
                detail = "",
            ),
        )
        downloadDao.clearLocalIssue(songId, now)
        vetoed.remove(songId)
    }

    /** A local file failed during playback; never resolve to it again until a scan says otherwise. */
    suspend fun markUnplayable(songId: String, detail: String = "播放失败") {
        val path = localSourceDao.get(songId)?.path
            ?: songDao.getSongOnce(songId)?.path
            ?: return
        markState(songId, path, LocalSourceState.CORRUPT, detail)
    }

    /**
     * Synchronous half of [markUnplayable] for callers on the player thread: blocks the local
     * source immediately and persists the state in the background.
     */
    fun vetoPlayback(songId: String) {
        vetoed += songId
        scope.launch { markUnplayable(songId) }
    }

    suspend fun scanAll(): ScanSummary = scanMutex.withLock {
        val now = System.currentTimeMillis()
        val songs = songDao.getSongsBySourceOnce(SourceType.DOWNLOAD)
        var ok = 0
        var missing = 0
        var corrupt = 0
        for (song in songs) {
            val path = song.path?.takeIf { it.isNotBlank() } ?: continue
            val probe = probe(path)
            when {
                !probe.accessible -> {
                    missing++
                    upsert(song.id, path, LocalSourceState.MISSING, probe, "本地文件已丢失或无法读取")
                    downloadDao.markLocalIssue(
                        song.id, FailureCode.LOCAL_FILE_MISSING.name,
                        "本地文件已丢失，可重新下载", now,
                    )
                }
                probe.tier == null -> {
                    corrupt++
                    upsert(song.id, path, LocalSourceState.CORRUPT, probe, "无法识别音频格式或文件已损坏")
                    downloadDao.markLocalIssue(
                        song.id, FailureCode.LOCAL_FILE_UNPLAYABLE.name,
                        "本地文件无法使用，可重新下载", now,
                    )
                }
                else -> {
                    ok++
                    vetoed.remove(song.id)
                    upsert(song.id, path, LocalSourceState.OK, probe, "")
                    downloadDao.clearLocalIssue(song.id, now)
                }
            }
        }
        Timber.tag("LocalSource").i("scan total=${songs.size} ok=$ok missing=$missing corrupt=$corrupt")
        ScanSummary(total = songs.size, ok = ok, missing = missing, corrupt = corrupt)
    }

    /** Called by the worker when the already-existing song file is accepted instead of downloading. */
    suspend fun verifiedTierOf(songId: String): QualityTier? =
        QualityTier.parse(localSourceDao.get(songId)?.tier)

    /** Header facts of an arbitrary stored path (existing MediaStore entry, etc.). */
    data class VerifiedFile(val facts: DownloadedAudioVerifier.Facts?, val tier: QualityTier?)

    suspend fun verifyExisting(path: String): VerifiedFile {
        val probe = probe(path)
        return VerifiedFile(probe.facts, probe.tier)
    }

    private suspend fun markState(songId: String, path: String, state: LocalSourceState, detail: String) {
        val now = System.currentTimeMillis()
        val previous = localSourceDao.get(songId)
        val base = if (previous != null && previous.path == path) {
            previous.copy(state = state.name, detail = detail, checkedAt = now)
        } else {
            LocalSource(
                songId = songId, path = path, sourceType = SourceType.DOWNLOAD.name,
                state = state.name, sizeBytes = 0, modifiedAt = 0, checkedAt = now, detail = detail,
            )
        }
        localSourceDao.upsert(base)
        if (state == LocalSourceState.MISSING) {
            downloadDao.markLocalIssue(songId, FailureCode.LOCAL_FILE_MISSING.name, detail, now)
        } else if (state == LocalSourceState.CORRUPT) {
            downloadDao.markLocalIssue(songId, FailureCode.LOCAL_FILE_UNPLAYABLE.name, detail, now)
        }
    }

    private suspend fun upsert(
        songId: String,
        path: String,
        state: LocalSourceState,
        probe: Probe,
        detail: String,
    ) {
        localSourceDao.upsert(
            LocalSource(
                songId = songId,
                path = path,
                sourceType = SourceType.DOWNLOAD.name,
                state = state.name,
                sizeBytes = probe.sizeBytes,
                modifiedAt = probe.modifiedAt,
                container = probe.facts?.container,
                tier = probe.tier?.name,
                durationMs = probe.facts?.durationMs ?: 0,
                checkedAt = System.currentTimeMillis(),
                detail = detail,
            ),
        )
    }

    private fun uriOf(path: String): Uri? = when {
        path.startsWith("content://") || path.startsWith("file://") -> Uri.parse(path)
        path.startsWith("/") -> Uri.fromFile(File(path))
        else -> null
    }

    private fun currentSize(path: String): Long = runCatching {
        val uri = uriOf(path) ?: return 0
        if (path.startsWith("content://")) {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0
        } else {
            File(uri.path ?: path).length()
        }
    }.getOrDefault(0)

    /** Cheap existence/readability check: knows about deleted MediaStore rows and unreadable files. */
    private fun accessible(path: String): Boolean = runCatching {
        val uri = uriOf(path) ?: return false
        if (path.startsWith("content://")) {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length != 0L } ?: false
        } else {
            val file = File(uri.path ?: path)
            file.isFile && file.canRead() && file.length() > 0
        }
    }.getOrDefault(false)

    private suspend fun probe(path: String): Probe = withContext(Dispatchers.IO) {
        val uri = uriOf(path) ?: return@withContext Probe(false, null, null, 0, 0)
        val isContent = path.startsWith("content://")
        val size = runCatching {
            if (isContent) context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0
            else File(uri.path ?: path).length()
        }.getOrDefault(0)
        val exists = runCatching {
            if (isContent) context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length != 0L } ?: false
            else File(uri.path ?: path).let { it.isFile && it.canRead() && it.length() > 0 }
        }.getOrDefault(false)
        if (!exists) return@withContext Probe(false, null, null, 0, 0)
        val modifiedAt = if (isContent) 0L else runCatching { File(uri.path ?: path).lastModified() }.getOrDefault(0L)
        if (!isContent) {
            // Full check: container header + platform decode of start/tail (catches truncated files).
            val report = integrity.verify(File(uri.path ?: path))
            val tier = if (report.ok) report.tier else null
            return@withContext Probe(true, report.facts, tier, size, modifiedAt)
        }
        val platform = runCatching { integrity.probeUri(context, uri) }.getOrNull()
        val head = runCatching {
            context.contentResolver.openInputStream(uri)?.use { verifier.readHead(it) } ?: ByteArray(0)
        }.getOrDefault(ByteArray(0))
        val parsed = if (head.isNotEmpty() && size > 0) verifier.verifyHead(head, size) else null
        if (parsed != null) {
            val platformAvailable = platform?.available == true
            val truncated = platformAvailable && (!platform!!.startDecodable || !platform.tailDecodable)
            val durationMismatch = platformAvailable && platform!!.durationMs?.let { platformDuration ->
                val headerDuration = parsed.facts?.durationMs
                headerDuration != null && headerDuration > 0 &&
                    abs(headerDuration - platformDuration) > DownloadQualityJudge.toleranceMs(platformDuration)
            } ?: false
            if (truncated || durationMismatch) {
                return@withContext Probe(true, parsed.facts, null, size, modifiedAt)
            }
            return@withContext Probe(true, parsed.facts, parsed.tier, size, modifiedAt)
        }
        // Unknown container behind a content URI: copy once so the decoder / tag library can read it.
        val temp = File(context.cacheDir, "local-source-probe-${System.nanoTime()}.tmp")
        try {
            val copied = runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    temp.outputStream().use { output -> input.copyTo(output) }
                } != null
            }.getOrDefault(false)
            if (!copied) return@withContext Probe(true, null, null, size, modifiedAt)
            val report = integrity.verify(temp)
            Probe(true, report.facts, if (report.ok) report.tier else null, size, modifiedAt)
        } finally {
            temp.delete()
        }
    }
}
