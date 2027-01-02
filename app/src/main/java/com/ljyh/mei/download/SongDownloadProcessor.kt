package com.ljyh.mei.download

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.net.toUri
import com.ljyh.mei.constants.DownloadQuality
import com.ljyh.mei.data.model.room.DownloadStatus
import com.ljyh.mei.data.model.room.DownloadTask
import com.ljyh.mei.data.model.room.Song
import com.ljyh.mei.data.model.room.SourceType
import com.ljyh.mei.di.AppDatabase
import com.ljyh.mei.playback.source.AudioFormatTier
import com.ljyh.mei.playback.source.MediaUriProvider
import com.ljyh.mei.playback.source.PlaybackStreamCache
import com.ljyh.mei.playback.source.QualityTier
import com.ljyh.mei.playback.source.lx.AudioUrlProbe
import com.ljyh.mei.playback.source.quota.QuotaPolicy
import com.ljyh.mei.utils.lyric.DownloadLyricProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import timber.log.Timber
import java.io.File

internal enum class ProcessResult { COMPLETED, FAILED, WAITING_RETRY, PAUSED, SKIPPED }

/**
 * Full pipeline for one queued download:
 * resolve source -> resumable fetch into staging -> integrity verify -> tag on a copy ->
 * publish to MediaStore with a size check -> record ledger/song/task. Nothing is published
 * unless the staged file is byte-complete and decodable from start to tail.
 */
internal class SongDownloadProcessor(
    private val context: Context,
    private val db: AppDatabase,
    private val mediaUriProvider: MediaUriProvider,
    private val audioUrlProbe: AudioUrlProbe,
    private val playbackStreamCache: PlaybackStreamCache,
    private val stagingCache: DownloadStagingCache,
    private val integrityVerifier: AudioIntegrityVerifier,
    private val localSourceRegistry: LocalSourceRegistry,
    private val lyricProvider: DownloadLyricProvider,
    private val coverCache: DownloadCoverCache,
    private val callFactory: Call.Factory,
) {
    private val downloader = ResumableDownloader(callFactory)
    private val dao get() = db.downloadDao()

    suspend fun process(
        songId: String,
        allowPlaybackHint: Boolean = true,
        isWorkerStopping: () -> Boolean = { false },
    ): ProcessResult {
        val task = dao.getBySongId(songId) ?: return ProcessResult.SKIPPED
        if (task.status == DownloadStatus.COMPLETED) return ProcessResult.SKIPPED
        if (task.status == DownloadStatus.PAUSED || songId in DownloadManager.pausedIds) {
            return ProcessResult.PAUSED
        }
        val qualityName = task.requestedQuality ?: DownloadManager.defaultQuality(context).name
        val requestedQuality = DownloadQuality.entries.firstOrNull { it.name == qualityName }
            ?: DownloadQuality.EXHIGH
        val requestedTier = QualityTier.fromDownloadQuality(requestedQuality)
        val expectedDurationMs = task.durationMs?.takeIf { it > 0 }
        val relativePath = task.relativePath
            ?.takeIf { it.isNotBlank() && DownloadFileNames.isSafeRelativePath(it) }
            ?: "Music/Mei/${DownloadFileNames.playlistName("未分类")}"
        val staging = stagingCache.fileFor(songId, qualityName)

        // 1. An existing, healthy local file at or above the requested tier is kept as-is; a
        //    lower one becomes the baseline that an upgrade download has to beat.
        val existingSong = db.songDao().getSong(songId).first()
        val existingPath = existingSong?.path?.takeIf { it.isNotBlank() }
        var baseline: UpgradeBaseline? = null
        if (existingPath != null && localSourceRegistry.isPlayableSource(songId, existingPath)) {
            val verifiedFile = localSourceRegistry.verifyExisting(existingPath)
            val existingTier = verifiedFile.tier ?: localSourceRegistry.verifiedTierOf(songId)
            val verdict = DownloadQualityJudge.verdict(
                requestedTier, existingTier, verifiedFile.facts?.durationMs, expectedDurationMs,
            )
            if (existingTier != null && verdict == QualityVerdict.MATCH) {
                try {
                    repairTagsIfNeeded(songId, task, existingPath, tempDir())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Timber.e(error, "Tag repair failed for ${task.songTitle}")
                }
                if (task.saveSeparateLyrics) {
                    saveLyricSidecar(songId, task, existingSong.folderPath ?: relativePath)
                }
                val durationMs = verifiedFile.facts?.durationMs ?: (existingSong.duration * 1000L)
                dao.completeExisting(
                    songId, existingTier.label, verdict.name, durationMs,
                    fileSizeOf(existingPath), existingPath, now(),
                )
                return ProcessResult.COMPLETED
            }
            if (existingTier != null && DownloadUpgrade.isUpgrade(existingTier, requestedTier)) {
                baseline = UpgradeBaseline(
                    path = existingPath,
                    tier = existingTier,
                    durationMs = verifiedFile.facts?.durationMs ?: (existingSong.duration * 1000L),
                    bytes = fileSizeOf(existingPath),
                )
            }
            // Lower quality / broken leftover: fall through and replace it with a fresh download.
        }

        // An automatic upgrade is opportunistic: if it cannot improve on the stored file, the
        // existing download is restored as completed instead of being shown as failed.
        suspend fun failed(code: FailureCode, detail: String, integrity: String? = null): ProcessResult {
            val base = baseline
            if (base != null && task.origin == DownloadManager.ORIGIN_AUTO_PLAY) {
                restoreBaseline(songId, requestedTier, base)
                return ProcessResult.COMPLETED
            }
            return if (integrity != null) {
                failWithIntegrity(songId, code, detail, integrity)
            } else {
                fail(songId, code, detail)
            }
        }

        setStatus(songId, DownloadStatus.RESOLVING)
        var usedReuse = false
        var audio: DownloadAudioSource? = if (allowPlaybackHint) {
            playbackHint(songId, requestedTier, baseline?.tier)
        } else null
        if (audio != null) {
            usedReuse = true
            dao.updateReused(songId, true)
        }
        var resolveRounds = 0
        var completedOutcome: FetchOutcome.Complete? = null
        var resumeEtag = task.etag
        var resumeLastModified = task.lastModified
        var resumeExpected = task.expectedBytes
        while (true) {
            if (isPaused(songId) || isWorkerStopping()) return ProcessResult.PAUSED
            var current = audio
            if (current == null) {
                if (resolveRounds >= 3) {
                    return failed(FailureCode.NO_SOURCE, "没有可用音源（或所有音源均无${requestedTier.label}档位）")
                }
                resolveRounds++
                val resolved = try {
                    resolveFromChain(task) { setStatus(songId, DownloadStatus.WAITING_QUOTA) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Timber.tag("DownloadWorker").w(
                        "Download source unavailable for %s (%s)", songId, error.javaClass.simpleName,
                    )
                    null
                }
                if (resolved == null) {
                    return failed(FailureCode.NO_SOURCE, "没有可用音源（或所有音源均无${requestedTier.label}档位）")
                }
                val base = baseline
                val offeredTier = resolved.tier
                if (base != null && offeredTier != null && !DownloadUpgrade.isImprovement(base.tier, offeredTier)) {
                    // Nothing better than the stored file is on offer; keep it untouched.
                    stagingCache.discard(songId, qualityName)
                    restoreBaseline(songId, requestedTier, base)
                    return ProcessResult.COMPLETED
                }
                audio = resolved
                current = resolved
            }
            current.sourceName?.takeIf { it.isNotBlank() }?.let { dao.updateSourceName(songId, it) }
            val source = current

            var lastPercent = -1
            var lastPersist = 0L
            val outcome = downloader.fetch(
                staging = staging,
                hint = DownloadHint(source.url, source.headers, source.fileType),
                expectedBytes = resumeExpected,
                etag = resumeEtag,
                lastModified = resumeLastModified,
                shouldStop = { songId in DownloadManager.pausedIds || isWorkerStopping() },
                onHeaders = { newEtag, newLastModified, total ->
                    lastPercent = -1
                    resumeEtag = newEtag ?: resumeEtag
                    resumeLastModified = newLastModified ?: resumeLastModified
                    resumeExpected = total ?: resumeExpected
                    dao.updateDownloadState(
                        songId, DownloadStatus.DOWNLOADING, 0, staging.length(),
                        total, newEtag ?: resumeEtag, newLastModified ?: resumeLastModified, now(),
                    )
                },
                onBytes = { bytes, total ->
                    val pct = if (total != null && total > 0) {
                        (bytes * 100 / total).toInt().coerceIn(0, 100)
                    } else 0
                    val timestamp = now()
                    if (pct != lastPercent || timestamp - lastPersist >= 1_000L) {
                        lastPercent = pct
                        lastPersist = timestamp
                        dao.updateDownloadState(
                            songId, DownloadStatus.DOWNLOADING, pct, bytes, total, null, null, timestamp,
                        )
                    }
                },
            )
            when (outcome) {
                is FetchOutcome.Complete -> {
                    dao.updateDownloadState(
                        songId, DownloadStatus.DOWNLOADING, 100, outcome.bytes,
                        outcome.totalBytes, outcome.etag, outcome.lastModified, now(),
                    )
                    completedOutcome = outcome
                    break
                }
                is FetchOutcome.Aborted -> {
                    dao.updateStatus(songId, DownloadStatus.PAUSED, now())
                    return ProcessResult.PAUSED
                }
                is FetchOutcome.NeedsResolve -> {
                    if (usedReuse) {
                        playbackStreamCache.invalidate(songId)
                        usedReuse = false
                    }
                    if (resolveRounds >= 3) {
                        return failed(FailureCode.SOURCE_EXPIRED,
                            "音源地址失效，已尝试重新解析（已保留 ${staging.length() / 1024} KB，可重试续传）",
                        )
                    }
                    audio = null
                }
                is FetchOutcome.Retryable -> {
                    val latest = dao.getBySongId(songId)
                    val retries = (latest?.retryCount ?: 0) + 1
                    val maxRetries = if (latest?.origin == "AUTO_PLAY") 4 else 5
                    if (retries > maxRetries) {
                        val code = if (outcome.failure == FetchFailure.INCOMPLETE) {
                            FailureCode.INCOMPLETE
                        } else FailureCode.HTTP_ERROR
                        return failed(code,
                            "下载中断（已保留 ${staging.length() / 1024} KB 缓存，可重试续传）",
                        )
                    }
                    val delay = backoffMs(retries)
                    dao.markRetry(
                        songId, FailureCode.INCOMPLETE.name,
                        "下载中断，${delay / 1000} 秒后自动续传（已保留 ${staging.length() / 1024} KB）",
                        now() + delay, now(),
                    )
                    return ProcessResult.WAITING_RETRY
                }
                is FetchOutcome.Fatal -> {
                    return failed(FailureCode.HTTP_ERROR, "下载失败（HTTP ${outcome.httpCode ?: "-"}）")
                }
            }
        }
        val finalOutcome = completedOutcome ?: return failed(FailureCode.HTTP_ERROR, "下载失败")
        val audioSource = audio ?: return failed(FailureCode.NO_SOURCE, "没有可用音源")
        if (isPaused(songId) || isWorkerStopping()) return ProcessResult.PAUSED

        // 2. Byte-complete: verify the staged file before anything else touches it.
        setStatus(songId, DownloadStatus.VERIFYING)
        val verifyBytes = finalOutcome.totalBytes ?: task.expectedBytes
        val report = withContext(Dispatchers.IO) {
            integrityVerifier.verify(staging, expectedBytes = verifyBytes, expectedDurationMs = expectedDurationMs)
        }
        if (!report.ok) {
            if (usedReuse && allowPlaybackHint) {
                // A reused playback URL can serve a cut-off or expired stream: drop it and go to the chain.
                playbackStreamCache.invalidate(songId)
                stagingCache.discard(songId, qualityName)
                return process(songId, allowPlaybackHint = false, isWorkerStopping = isWorkerStopping)
            }
            stagingCache.discard(songId, qualityName)
            val code = when (report.verdict) {
                IntegrityVerdict.TRUNCATED -> FailureCode.TRUNCATED
                IntegrityVerdict.SIZE_MISMATCH -> FailureCode.INCOMPLETE
                IntegrityVerdict.DURATION_MISMATCH -> FailureCode.DURATION_MISMATCH
                else -> FailureCode.QUALITY_UNKNOWN
            }
            return failed(code, report.detail, report.verdict.name)
        }
        val verifiedTier = report.tier!!
        val verdict = DownloadQualityJudge.verdict(
            requestedTier, verifiedTier, report.durationMs, expectedDurationMs,
        )
        val base = baseline
        if (base != null && !DownloadUpgrade.isImprovement(base.tier, verifiedTier)) {
            // The fetched file is not an upgrade (same or lower tier): throw it away and keep the
            // stored file, reporting the request as fallen back to what is already on disk.
            stagingCache.discard(songId, qualityName)
            Timber.tag("DownloadWorker").w(
                "Upgrade for %s not an improvement: measured=%s stored=%s",
                task.songTitle, verifiedTier, base.tier,
            )
            restoreBaseline(songId, requestedTier, base)
            return ProcessResult.COMPLETED
        }
        if (verdict == QualityVerdict.BELOW_FLOOR || verdict == QualityVerdict.DURATION_MISMATCH ||
            verdict == QualityVerdict.UNKNOWN
        ) {
            stagingCache.discard(songId, qualityName)
            if (usedReuse && allowPlaybackHint) {
                // The reused stream measured below the request; never hand it out again, and give
                // the chain one attempt at a better source instead of failing on the same URL.
                playbackStreamCache.invalidate(songId)
                return process(songId, allowPlaybackHint = false, isWorkerStopping = isWorkerStopping)
            }
            val code = when (verdict) {
                QualityVerdict.BELOW_FLOOR -> FailureCode.QUALITY_BELOW_FLOOR
                QualityVerdict.DURATION_MISMATCH -> FailureCode.DURATION_MISMATCH
                else -> FailureCode.QUALITY_UNKNOWN
            }
            val detail = buildString {
                append("实测 ").append(verifiedTier.label).append("，请求 ").append(requestedTier.label)
                if (verdict == QualityVerdict.DURATION_MISMATCH) append("，时长不符")
                if (verdict == QualityVerdict.BELOW_FLOOR) {
                    append("（低于下限 ${DownloadQualityJudge.floorFor(requestedTier).label}）")
                }
            }
            Timber.tag("DownloadWorker").w(
                "Quality %s for %s: measured=%s container=%s mime=%s rate=%s depth=%s kbps=%s durMs=%s bytes=%s",
                verdict, task.songTitle, verifiedTier, report.facts?.container, report.facts?.mime,
                report.facts?.sampleRate, report.facts?.bitDepth, report.facts?.bitrateKbps,
                report.durationMs, report.bytes,
            )
            return failed(code, detail, report.verdict.name)
        }

        // 3. Metadata, then tag a COPY so the verified original survives a tagging failure.
        val metadata = fetchMetadata(task)
        val suffix = verifiedSuffix(report, audioSource.fileType)
        val fileName = "${DownloadFileNames.songBaseName(task.songTitle, task.songArtist)}.$suffix"
        val readyFile = File(tempDir(), "ready-${staging.name}.$suffix")
        var publishSource = staging
        try {
            staging.copyTo(readyFile, overwrite = true)
            try {
                val tagStatus = AudioTagWriter.writeTagsWithCoverBytes(
                    task.songTitle, task.songArtist, task.songAlbum,
                    metadata.coverBytes, readyFile.absolutePath, metadata.lyric,
                )
                if (metadata.lyric != null && tagStatus?.hasLyric != true) {
                    Timber.w("Lyric tag verification failed for ${task.songTitle}")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.e(error, "writeTags failed for ${task.songTitle}")
            }
            val taggedReport = withContext(Dispatchers.IO) {
                integrityVerifier.verify(readyFile, expectedBytes = null, expectedDurationMs = expectedDurationMs)
            }
            if (taggedReport.ok && taggedReport.tier == verifiedTier) publishSource = readyFile
        } finally {
            // readyFile is cleaned up after publish below; keep it until then.
        }

        // 4. Publish a brand-new MediaStore entry (never adopt a same-named leftover) and verify its size.
        setStatus(songId, DownloadStatus.PUBLISHING)
        val publishBytes = publishSource.length()
        // Keep the previous download alive until the new entry is fully written; it is removed
        // right after the upgrade is recorded, and excluded from the same-name cleanup below.
        val oldPath = base?.path
            ?: existingSong?.takeIf { it.sourceType == SourceType.DOWNLOAD }
                ?.path?.takeIf { it.isNotBlank() }
        val keepUri = oldPath?.takeIf { it.startsWith("content://") }
        val mediaStoreUri = withContext(Dispatchers.IO) {
            insertToMediaStore(context, publishSource, fileName, suffix, relativePath, publishBytes, keepUri)
        }
        readyFile.delete()
        if (mediaStoreUri == null) {
            return failed(FailureCode.PUBLISH_MISMATCH,
                "写入系统媒体库失败或写入后大小不一致（缓存已保留，可重试）",
            )
        }

        val durationMs = report.durationMs ?: ((existingSong?.duration ?: 0L) * 1000L)
        if (task.saveSeparateLyrics) {
            saveLyricSidecar(songId, task, relativePath, metadata.lyric, lyricWasResolved = true)
        }
        saveDownloadedSong(
            db, songId, task, mediaStoreUri, durationMs, relativePath, suffix, publishBytes, report,
        )
        dao.completeVerified(
            songId, fileName, suffix, verifiedTier.label, audioSource.tier?.label, verdict.name,
            durationMs, publishBytes, IntegrityVerdict.OK.name, mediaStoreUri.toString(), now(),
        )
        localSourceRegistry.recordVerifiedDownload(
            songId, mediaStoreUri.toString(), report.facts, verifiedTier, durationMs,
        )
        if (oldPath != null && oldPath != mediaStoreUri.toString()) {
            deleteLocalFile(oldPath)
            // MediaStore uniquifies a display name while the old entry still exists, so the
            // replacement can land as "Title - Artist (1).m4a"; restore the clean name now that
            // the old file is gone.
            renamePublishedEntry(mediaStoreUri, fileName)
        }
        stagingCache.discard(songId, qualityName)
        return ProcessResult.COMPLETED
    }

    // region resolution

    /**
     * The suffix (and MediaStore MIME derived from it) follows the container that was actually
     * verified: a source announcing "aac" often serves an MP4/M4A stream (ftypM4A), which must
     * not be saved as a raw .aac file.
     */
    private fun verifiedSuffix(report: IntegrityReport, declared: String): String {
        val mime = report.facts?.mime?.lowercase().orEmpty()
        return when {
            mime.contains("flac") -> "flac"
            mime.contains("mp4") || mime.contains("m4a") || mime.contains("mp4a") -> "m4a"
            mime.contains("wav") -> "wav"
            mime.contains("ogg") -> "ogg"
            mime.contains("opus") -> "opus"
            mime.contains("mpeg") || mime.contains("mp3") -> "mp3"
            else -> declared
        }
    }

    /** Best tier already on disk; an upgrade has to strictly beat it before replacing it. */
    private data class UpgradeBaseline(
        val path: String,
        val tier: QualityTier,
        val durationMs: Long?,
        val bytes: Long,
    )

    /** Keeps the stored file and marks the task completed with the tier that is actually there. */
    private suspend fun restoreBaseline(
        songId: String,
        requestedTier: QualityTier,
        base: UpgradeBaseline,
    ) {
        val verdict = DownloadUpgrade.keptExistingVerdict(requestedTier, base.tier, base.durationMs)
        dao.completeExisting(
            songId, base.tier.label, verdict.name,
            base.durationMs ?: 0L, base.bytes, base.path, now(),
        )
    }

    /** Removes the replaced download (MediaStore entry or plain file) after a successful upgrade. */
    private fun deleteLocalFile(path: String) {
        runCatching {
            if (path.startsWith("content://")) {
                context.contentResolver.delete(path.toUri(), null, null)
            } else {
                File(path).delete()
            }
        }.onFailure {
            Timber.tag("DownloadWorker").w("Replace cleanup failed: %s", it.javaClass.simpleName)
        }
    }

    private fun renamePublishedEntry(uri: Uri, displayName: String) {
        runCatching {
            val resolver = context.contentResolver
            val current = resolver.query(
                uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null,
            )?.use { cursor ->
                val index = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
            }
            if (!current.isNullOrBlank() && current != displayName) {
                resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, displayName) },
                    null, null,
                )
            }
        }.onFailure {
            Timber.tag("DownloadWorker").w("Rename after replace failed: %s", it.javaClass.simpleName)
        }
    }

    private suspend fun playbackHint(
        songId: String,
        requestedTier: QualityTier,
        mustBeat: QualityTier? = null,
    ): DownloadAudioSource? {
        val accepted = QualityTier.downloadTiers(
            requestedTier, DownloadQualityJudge.floorFor(requestedTier),
        )
        val entry = playbackStreamCache.take(songId, accepted) ?: return null
        // An upgrade only makes sense with a cached stream strictly above the stored tier.
        if (mustBeat != null) {
            val entryTier = entry.tier
            if (entryTier == null || !DownloadUpgrade.isImprovement(mustBeat, entryTier)) return null
        }
        val type = entry.fileType?.takeIf { it.isNotBlank() }
            ?: audioUrlProbe.inspect(entry.url, entry.headers)?.fileType
        val ext = DownloadFileNames.audioExtension(type.orEmpty(), entry.url) ?: return null
        return DownloadAudioSource(
            url = entry.url,
            fileType = ext,
            tier = entry.tier,
            headers = entry.headers,
            sourceName = "播放复用 · ${entry.sourceName}",
        )
    }

    private suspend fun resolveFromChain(
        task: DownloadTask,
        onWaitingQuota: suspend () -> Unit,
    ): DownloadAudioSource? = resolveDownloadAudio(
        task = task,
        defaultQuality = { DownloadManager.defaultQuality(context) },
        resolveOnline = { id, quality ->
            mediaUriProvider.resolveForDownload(
                id, quality,
                quotaPolicy = QuotaPolicy.Wait(65_000L) { onWaitingQuota() },
            )
        },
        resolvePlugin = { id, quality -> mediaUriProvider.resolveMedia(id, quality, recordPlayback = false) },
        probeFileType = { url, headers -> audioUrlProbe.inspect(url, headers)?.fileType },
    )

    // endregion

    // region metadata/tagging

    private suspend fun fetchMetadata(task: DownloadTask): DownloadMetadata = coroutineScope {
        val lyric = async {
            withTimeoutOrNull(20_000L) {
                runCatching { lyricProvider.getEmbeddedLyric(task.songId) }.getOrNull()
            }
        }
        val cover = async {
            val url = task.songCover
            if (url.isBlank()) null else withTimeoutOrNull(20_000L) {
                runCatching { coverCache.get(url) }.getOrNull()
            }
        }
        DownloadMetadata(lyric.await(), cover.await())
    }

    // endregion

    // region task state helpers

    private suspend fun fail(songId: String, code: FailureCode, detail: String): ProcessResult {
        runCatching { dao.fail(songId, code.name, detail, now()) }
        return ProcessResult.FAILED
    }

    private suspend fun failWithIntegrity(
        songId: String,
        code: FailureCode,
        detail: String,
        integrity: String?,
    ): ProcessResult {
        runCatching { dao.failWithIntegrity(songId, code.name, detail, integrity, now()) }
        return ProcessResult.FAILED
    }

    private suspend fun setStatus(songId: String, status: DownloadStatus) {
        runCatching { dao.updateStatus(songId, status, now()) }
    }

    private suspend fun isPaused(songId: String): Boolean =
        songId in DownloadManager.pausedIds || dao.getBySongId(songId)?.status == DownloadStatus.PAUSED

    private fun now(): Long = System.currentTimeMillis()

    private fun backoffMs(retries: Int): Long = when (retries.coerceAtLeast(1)) {
        1 -> 3_000L
        2 -> 10_000L
        3 -> 30_000L
        4 -> 60_000L
        else -> 120_000L
    }

    private fun tempDir(): File = File(context.cacheDir, "download").apply { if (!isDirectory) mkdirs() }

    private fun fileSizeOf(path: String): Long = runCatching {
        if (path.startsWith("content://")) {
            context.contentResolver.openAssetFileDescriptor(path.toUri(), "r")?.use { it.length } ?: 0L
        } else {
            File(path).length()
        }
    }.getOrDefault(0L)

    // endregion

    // region persistence

    private suspend fun saveDownloadedSong(
        db: AppDatabase,
        songId: String,
        task: DownloadTask,
        uri: Uri,
        durationMs: Long,
        relativePath: String,
        fileType: String,
        fileSize: Long,
        report: IntegrityReport,
    ) {
        db.songDao().insertSong(
            Song(
                id = songId,
                title = task.songTitle,
                artist = task.songArtist
                    .split(Regex("[/、,;]"))
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .ifEmpty { listOf(task.songArtist.trim()) },
                album = task.songAlbum,
                cover = task.songCover,
                // Song.duration is stored in seconds (see LocalMusicScanner / toMediaMetadata).
                duration = (durationMs / 1000L).coerceAtLeast(0L),
                path = uri.toString(),
                sourceType = SourceType.DOWNLOAD,
                fileSize = fileSize,
                fileFormat = fileType,
                bitrate = report.facts?.bitrateKbps,
                sampleRate = report.facts?.sampleRate,
                folderPath = relativePath,
            ),
        )
    }

    private suspend fun repairTagsIfNeeded(
        songId: String,
        task: DownloadTask,
        path: String,
        tempDir: File,
    ) = withContext(Dispatchers.IO) {
        val contentUri = path.takeIf { it.startsWith("content://") }?.toUri()
        val workingFile = if (contentUri != null) {
            val suffix = task.fileType.ifBlank { existingAudioExtension(contentUri) }
            File(tempDir, "repair-$songId.$suffix").also { file ->
                val input = context.contentResolver.openInputStream(contentUri)
                    ?: error("Unable to open downloaded song for tag repair: $contentUri")
                input.use { source ->
                    file.outputStream().use { target -> source.copyTo(target, 64 * 1024) }
                }
            }
        } else {
            File(path)
        }
        try {
            val currentStatus = AudioTagWriter.checkTags(workingFile.absolutePath) ?: return@withContext
            val lyric = lyricProvider.getEmbeddedLyric(songId)
            if (currentStatus.isBasicComplete && lyric == null) return@withContext
            val updatedStatus = if (currentStatus.isBasicComplete) {
                AudioTagWriter.writeTagsWithCoverBytes(
                    task.songTitle, task.songArtist, task.songAlbum,
                    coverBytes = null, filePath = workingFile.absolutePath, lyric = lyric,
                )
            } else {
                AudioTagWriter.writeTags(
                    task.songTitle, task.songArtist, task.songAlbum,
                    task.songCover, workingFile.absolutePath, lyric,
                )
            } ?: return@withContext
            if (lyric != null && !updatedStatus.hasLyric) {
                Timber.w("Lyric tag verification failed while repairing ${task.songTitle}")
                return@withContext
            }
            if (contentUri != null) {
                val output = context.contentResolver.openOutputStream(contentUri, "rwt")
                    ?: error("Unable to update downloaded song after tag repair: $contentUri")
                output.use { target ->
                    workingFile.inputStream().use { source -> source.copyTo(target, 64 * 1024) }
                }
            }
        } finally {
            if (contentUri != null) workingFile.delete()
        }
    }

    private suspend fun saveLyricSidecar(
        songId: String,
        task: DownloadTask,
        relativePath: String,
        resolvedLyric: String? = null,
        lyricWasResolved: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        if (!DownloadFileNames.isSafeRelativePath(relativePath)) {
            Timber.w("Skipping lyric sidecar: invalid music directory")
            return@withContext
        }
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            Timber.w("Skipping lyric sidecar: all-files access was revoked")
            return@withContext
        }
        try {
            val lyric = lyricForSidecar(lyricWasResolved, resolvedLyric) {
                lyricProvider.getEmbeddedLyric(songId)
            }
            val usableLyric = lyric?.takeIf(String::isNotBlank) ?: return@withContext
            val fileName = lyricSidecarFileName(task.songTitle, task.songArtist, usableLyric)
            if (Build.VERSION.SDK_INT >= 30) {
                val directory = File(Environment.getExternalStorageDirectory(), relativePath)
                if (!directory.isDirectory && !directory.mkdirs()) error("Cannot create $directory")
                val temporary = File.createTempFile(".mei-lyric-", ".tmp", directory)
                try {
                    temporary.writeText(usableLyric, Charsets.UTF_8)
                    val destination = File(directory, fileName)
                    if (!temporary.renameTo(destination)) error("Cannot save $destination")
                } finally {
                    temporary.delete()
                }
            } else {
                Android10LyricTree.write(context, relativePath, fileName, usableLyric)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.e(error, "Failed to save lyric sidecar for ${task.songTitle}")
        }
    }

    private fun existingAudioExtension(uri: Uri): String {
        val displayName = runCatching {
            context.contentResolver.query(
                uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null,
            )?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                if (nameIndex >= 0 && cursor.moveToFirst()) cursor.getString(nameIndex) else null
            }
        }.getOrNull()
        displayName?.substringAfterLast('.', "")?.lowercase()
            ?.takeIf { it in setOf("mp3", "flac", "m4a", "mp4", "aac", "ogg", "wav", "opus") }
            ?.let { return it }
        return when (runCatching { context.contentResolver.getType(uri) }.getOrNull()) {
            "audio/flac" -> "flac"
            "audio/mp4" -> "m4a"
            "audio/aac" -> "aac"
            "audio/ogg" -> "ogg"
            "audio/wav", "audio/x-wav" -> "wav"
            "audio/opus" -> "opus"
            else -> "mp3"
        }
    }

    // endregion

    // region MediaStore

    /**
     * Always creates a fresh MediaStore entry and checks the bytes that actually landed there.
     * A same-named leftover (from an interrupted write or an older attempt) is removed first so
     * it can never masquerade as the freshly verified download.
     */
    private fun insertToMediaStore(
        context: Context,
        srcFile: File,
        displayName: String,
        fileType: String,
        relativePath: String,
        expectedBytes: Long,
        keepUri: String? = null,
    ): Uri? {
        val resolver = context.contentResolver
        deleteExistingMediaStoreEntries(context, displayName, relativePath, keepUri)
        val mimeType = when (fileType.lowercase()) {
            "flac" -> "audio/flac"
            "aac" -> "audio/aac"
            "ogg" -> "audio/ogg"
            "wav" -> "audio/wav"
            "m4a" -> "audio/mp4"
            "opus" -> "audio/opus"
            else -> "audio/mpeg"
        }
        val contentValues = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Audio.Media.RELATIVE_PATH, "$relativePath/")
            put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, contentValues) ?: return null
        return try {
            val output = resolver.openOutputStream(uri) ?: error("No output stream for $uri")
            output.use { os ->
                srcFile.inputStream().use { input -> input.copyTo(os, 64 * 1024) }
            }
            resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) },
                null, null,
            )
            val size = publishedSize(context, uri)
            if (size != null && size != expectedBytes) {
                Timber.tag("DownloadWorker").w("Published size %s != verified %s", size, expectedBytes)
                runCatching { resolver.delete(uri, null, null) }
                null
            } else {
                uri
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.e(error, "Failed to write to MediaStore")
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    private fun publishedSize(context: Context, uri: Uri): Long? {
        val afd = runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
        }.getOrNull()
        if (afd != null && afd > 0L) return afd
        return runCatching {
            context.contentResolver.query(
                uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0).takeIf { it > 0L } else null
            }
        }.getOrNull()
    }

    private fun deleteExistingMediaStoreEntries(
        context: Context,
        displayName: String,
        relativePath: String,
        keepUri: String? = null,
    ) {
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val selection =
            "${MediaStore.Audio.Media.DISPLAY_NAME} = ? AND ${MediaStore.Audio.Media.RELATIVE_PATH} = ?"
        val args = arrayOf(displayName, "$relativePath/")
        val ids = mutableListOf<Long>()
        runCatching {
            context.contentResolver.query(collection, arrayOf(MediaStore.Audio.Media._ID), selection, args, null)
                ?.use { cursor ->
                    val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                    while (cursor.moveToNext()) ids += cursor.getLong(idIndex)
                }
        }
        ids.forEach { id ->
            val uri = ContentUris.withAppendedId(collection, id)
            // The file being upgraded stays untouched until the replacement is safely published.
            if (keepUri != null && uri.toString() == keepUri) return@forEach
            runCatching { context.contentResolver.delete(uri, null, null) }
        }
    }

    // endregion
}
