package com.ljyh.mei.download

import android.content.Context
import androidx.core.net.toUri
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.ljyh.mei.constants.AutoDownloadOnPlayWifiOnlyKey
import com.ljyh.mei.constants.DownloadPathKey
import com.ljyh.mei.constants.DownloadQuality
import com.ljyh.mei.constants.DownloadQualityKey
import com.ljyh.mei.data.model.domain.MediaMetadata
import com.ljyh.mei.data.model.room.DownloadStatus
import com.ljyh.mei.data.model.room.DownloadTask
import com.ljyh.mei.data.model.room.LocalSourceState
import com.ljyh.mei.di.AppDatabase
import com.ljyh.mei.playback.source.QualityTier
import com.ljyh.mei.utils.preferences.dataStore
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object DownloadManager {
    const val QUEUE_WORK_NAME = "mei_download_queue"
    private const val QUEUE_RETRY_WORK_NAME = "mei_download_queue_retry"
    const val ORIGIN_MANUAL = "MANUAL"
    const val ORIGIN_AUTO_PLAY = "AUTO_PLAY"

    /** Paused by the user; checked by the downloader from any thread to stop mid-stream. */
    internal val pausedIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Songs the user deleted this session; save-while-playing must not immediately re-add them. */
    internal val suppressedAutoSave: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun getDefaultDownloadPath(): String = "Music/Mei"

    private fun staging(context: Context): DownloadStagingCache =
        EntryPointAccessors.fromApplication(
            context.applicationContext, DownloadWorkerEntryPoint::class.java,
        ).stagingCache()

    suspend fun enqueueTracks(
        context: Context,
        tracks: List<MediaMetadata>,
        playlistName: String,
        quality: DownloadQuality,
        playlistId: String = "",
        downloadPath: String = getDefaultDownloadPath(),
        saveSeparateLyrics: Boolean = false,
    ) = enqueue(
        context = context,
        songs = tracks.map { track ->
            SongDownloadInfo(
                songId = track.id.toString(),
                url = null,
                songTitle = track.title,
                songArtist = track.artists.map { it.name },
                songAlbum = track.album.title,
                songCover = track.coverUrl,
                duration = track.duration,
            )
        },
        playlistName = playlistName,
        quality = quality,
        saveSeparateLyrics = saveSeparateLyrics,
        origin = ORIGIN_MANUAL,
    )

    internal suspend fun defaultQuality(context: Context): DownloadQuality {
        val saved = context.dataStore.data.first()[DownloadQualityKey]
        return DownloadQuality.entries.firstOrNull { it.name == saved } ?: DownloadQuality.EXHIGH
    }

    private suspend fun enqueue(
        context: Context,
        songs: List<SongDownloadInfo>,
        playlistName: String,
        quality: DownloadQuality,
        saveSeparateLyrics: Boolean = false,
        origin: String = ORIGIN_MANUAL,
        relativePathOverride: String? = null,
    ) {
        DownloadWorker.createNotificationChannel(context)
        val app = context.applicationContext
        val relativePath = relativePathOverride
            ?.takeIf { DownloadFileNames.isSafeRelativePath(it) }
            ?: "Music/Mei/${DownloadFileNames.playlistName(playlistName)}"
        withContext(Dispatchers.IO) {
            val dao = AppDatabase.getDatabase(app).downloadDao()
            val now = System.currentTimeMillis()
            val tasks = songs.map { info ->
                DownloadTask(
                    songId = info.songId,
                    url = info.url ?: "",
                    fileName = "",
                    fileType = info.fileType.ifBlank {
                        val pathWithoutQuery = (info.url ?: "").substringBefore("?")
                        val lastSegment = pathWithoutQuery.substringAfterLast("/")
                        lastSegment.substringAfterLast(".", "")
                    },
                    status = DownloadStatus.PENDING,
                    progress = 0,
                    songTitle = info.songTitle,
                    songArtist = info.songArtist.joinToString("/"),
                    songAlbum = info.songAlbum,
                    songCover = info.songCover,
                    quality = "",
                    requestedQuality = quality.name,
                    durationMs = info.duration.takeIf { it > 0 },
                    origin = origin,
                    saveSeparateLyrics = saveSeparateLyrics,
                    relativePath = relativePath,
                    createdAt = now,
                    updatedAt = now,
                )
            }
            dao.insertAll(tasks)
            tasks.forEach { pausedIds.remove(it.songId) }
            if (origin == ORIGIN_MANUAL) {
                tasks.forEach { suppressedAutoSave.remove(it.songId) }
            }
        }
        ensureQueueRunning(app)
    }

    // region queue scheduling

    /** Trigger the single download queue worker; safe to call from anywhere. */
    fun ensureQueueRunning(context: Context, delayMs: Long = 0L) {
        runCatching {
            DownloadWorker.createNotificationChannel(context)
            val app = context.applicationContext
            val request = OneTimeWorkRequestBuilder<DownloadWorker>()
                .addTag("download")
                .addTag(QUEUE_WORK_NAME)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
                )
                .apply { if (delayMs > 0L) setInitialDelay(delayMs, TimeUnit.MILLISECONDS) }
                .build()
            WorkManager.getInstance(app).enqueueUniqueWork(
                QUEUE_WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request,
            )
        }.onFailure { error ->
            Timber.tag("DownloadManager").w("queue scheduling failed: %s", error.javaClass.simpleName)
        }
    }

    internal fun scheduleQueueRetry(context: Context, delayMs: Long) {
        runCatching {
            DownloadWorker.createNotificationChannel(context)
            val app = context.applicationContext
            val request = OneTimeWorkRequestBuilder<DownloadWorker>()
                .addTag("download")
                .addTag(QUEUE_RETRY_WORK_NAME)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
                )
                .setInitialDelay(delayMs.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
                .build()
            WorkManager.getInstance(app).enqueueUniqueWork(
                QUEUE_RETRY_WORK_NAME, ExistingWorkPolicy.REPLACE, request,
            )
        }.onFailure { error ->
            Timber.tag("DownloadManager").w("retry scheduling failed: %s", error.javaClass.simpleName)
        }
    }

    /** Network is back: re-queue tasks that were waiting for an unmetered connection. */
    suspend fun onNetworkAvailable(context: Context) {
        withContext(Dispatchers.IO) {
            AppDatabase.getDatabase(context).downloadDao()
                .releaseWaitingNetwork(System.currentTimeMillis())
        }
        ensureQueueRunning(context)
    }

    // endregion

    // region task controls

    fun pauseSong(context: Context, songId: String) {
        pausedIds += songId
        kotlinx.coroutines.runBlocking {
            AppDatabase.getDatabase(context).downloadDao()
                .updateStatus(songId, DownloadStatus.PAUSED, System.currentTimeMillis())
        }
    }

    suspend fun resumeSong(
        context: Context,
        songId: String,
        playlistName: String = "恢复下载",
        downloadPath: String = getDefaultDownloadPath(),
    ) {
        pausedIds.remove(songId)
        val db = AppDatabase.getDatabase(context)
        db.downloadDao().updateStatus(songId, DownloadStatus.PENDING, System.currentTimeMillis())
        ensureQueueRunning(context)
    }

    fun deleteTask(context: Context, songId: String) {
        kotlinx.coroutines.runBlocking {
            val db = AppDatabase.getDatabase(context)
            val task = db.downloadDao().getBySongId(songId)
            db.downloadDao().delete(songId)
            if (task != null) {
                task.requestedQuality?.let { staging(context).discard(songId, it) }
            }
        }
    }

    /** Re-queue a failed task with its original requested quality and metadata. */
    suspend fun retrySong(
        context: Context,
        songId: String,
        playlistName: String = "重试下载",
    ) {
        pausedIds.remove(songId)
        val db = AppDatabase.getDatabase(context)
        db.downloadDao().getBySongId(songId) ?: return
        db.downloadDao().retryReset(songId, System.currentTimeMillis())
        ensureQueueRunning(context)
    }

    /**
     * Deletes a downloaded song from the device: MediaStore entry, song row, ledger row, task
     * and any staged bytes. It also suppresses auto-save for the rest of this session.
     */
    suspend fun deleteDownloaded(context: Context, songId: String) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val db = AppDatabase.getDatabase(app)
        val task = db.downloadDao().getBySongId(songId)
        val song = db.songDao().getSongOnce(songId)
        val uris = listOfNotNull(task?.publishedUri, song?.path).filter { it.isNotBlank() }.toSet()
        for (path in uris) {
            if (path.startsWith("content://")) {
                runCatching { app.contentResolver.delete(path.toUri(), null, null) }
                    .onFailure { Timber.tag("DownloadManager").w("delete media failed: %s", it.javaClass.simpleName) }
            } else {
                runCatching { File(path).delete() }
            }
        }
        db.songDao().deleteById(songId)
        db.localSourceDao().delete(songId)
        db.downloadDao().delete(songId)
        task?.requestedQuality?.let { staging(app).discard(songId, it) }
        pausedIds.remove(songId)
        suppressedAutoSave += songId
    }

    /** Re-download a completed but missing/corrupt file, or a failed task, keeping its quality. */
    suspend fun redownloadTask(context: Context, songId: String) {
        val app = context.applicationContext
        val db = AppDatabase.getDatabase(app)
        db.downloadDao().getBySongId(songId) ?: return
        pausedIds.remove(songId)
        suppressedAutoSave.remove(songId)
        db.downloadDao().retryReset(songId, System.currentTimeMillis())
        ensureQueueRunning(app)
    }

    /** Full ledger + header scan of locally stored downloads; returns the counters for UI feedback. */
    suspend fun scanLocalSources(context: Context): LocalSourceRegistry.ScanSummary =
        EntryPointAccessors.fromApplication(
            context.applicationContext,
            DownloadWorkerEntryPoint::class.java,
        ).localSourceRegistry().scanAll()

    fun deleteAll(context: Context) {
        kotlinx.coroutines.runBlocking {
            AppDatabase.getDatabase(context).downloadDao().deleteAll()
            runCatching { staging(context).discardAll() }
            pausedIds.clear()
        }
    }

    fun cancelAll(context: Context) {
        pausedIds.clear()
        runCatching { WorkManager.getInstance(context).cancelAllWorkByTag("download") }
    }

    // endregion

    fun isSongDownloaded(songId: String): Boolean {
        val db = AppDatabase.getDatabase(AppContextHolder.context)
        val song = kotlinx.coroutines.runBlocking { db.songDao().getSong(songId).first() }
        val path = song?.path ?: return false
        if (path.startsWith("content://")) {
            return runCatching {
                AppContextHolder.context.contentResolver.openInputStream(path.toUri())?.use { true } ?: false
            }.getOrDefault(false)
        }
        return File(path).isFile
    }

    /** Existing app-library files (local scan or finished downloads) can be kept without re-fetching. */
    suspend fun existingLocalSongIds(context: Context, songIds: Collection<String>): Set<String> =
        withContext(Dispatchers.IO) {
            if (songIds.isEmpty()) return@withContext emptySet()
            val wanted = songIds.toHashSet()
            AppDatabase.getDatabase(context).songDao().getAllSong().first()
                .asSequence()
                .filter { it.id in wanted }
                .filter { song ->
                    val path = song.path ?: return@filter false
                    if (path.startsWith("content://")) {
                        runCatching {
                            context.contentResolver.openInputStream(path.toUri())?.use { true } ?: false
                        }.getOrDefault(false)
                    } else {
                        File(path).isFile
                    }
                }.map { it.id }.toSet()
        }

    /**
     * "边听边下": register ONE download intent for the song that just started playing. The
     * worker checks [PlaybackStreamCache] first so the URL just resolved for playback can be
     * used without another source request; playback position / seeking never touches this task.
     *
     * If the song is already downloaded at a lower tier and the playback stream is a higher
     * tier, a fresh task is queued to upgrade the stored file; a lower or equal tier is ignored.
     */
    suspend fun autoSaveFromPlayback(
        context: Context,
        songId: String,
        title: String,
        artist: String,
        album: String,
        cover: String,
        durationMs: Long,
        quality: DownloadQuality,
    ) {
        if (songId in suppressedAutoSave) return
        if (songId in pausedIds) return
        val db = AppDatabase.getDatabase(context)
        val existing = db.downloadDao().getBySongId(songId)
        val requestedTier = QualityTier.fromDownloadQuality(quality)
        var upgrading = false
        if (existing != null) {
            // An in-flight, waiting or paused task already covers this song.
            if (existing.status.isActive || existing.status == DownloadStatus.PAUSED) return
            if (existing.status == DownloadStatus.COMPLETED) {
                val path = db.songDao().getSongOnce(songId)?.path
                val ledger = db.localSourceDao().get(songId)
                val healthy = ledger == null || ledger.state == LocalSourceState.OK.name
                if (healthy && !path.isNullOrBlank() && fileOpenable(context, path)) {
                    val existingTier = QualityTier.parse(ledger?.tier)
                        ?: QualityTier.entries.firstOrNull { it.label == existing.verifiedQuality }
                        ?: QualityTier.parse(existing.requestedQuality)
                    // Only a strictly higher playback tier is worth fetching again.
                    if (!DownloadUpgrade.isUpgrade(existingTier, requestedTier)) return
                    upgrading = true
                }
            }
        }
        val path = context.dataStore.data.first()[DownloadPathKey] ?: getDefaultDownloadPath()
        enqueue(
            context = context,
            songs = listOf(
                SongDownloadInfo(
                    songId = songId,
                    url = null,
                    songTitle = title,
                    songArtist = artist.split("/").map { it.trim() }.filter { it.isNotBlank() },
                    songAlbum = album,
                    songCover = cover,
                    duration = if (durationMs > 0) durationMs else existing?.durationMs ?: 0L,
                    fileType = "",
                ),
            ),
            playlistName = "边听边下",
            quality = quality,
            saveSeparateLyrics = if (upgrading) existing?.saveSeparateLyrics == true else false,
            origin = ORIGIN_AUTO_PLAY,
            relativePathOverride = if (upgrading) existing?.relativePath else null,
        )
    }

    private fun fileOpenable(context: Context, path: String): Boolean =
        if (path.startsWith("content://")) {
            runCatching {
                context.contentResolver.openInputStream(path.toUri())?.use { true } ?: false
            }.getOrDefault(false)
        } else {
            File(path).isFile
        }

    suspend fun isSongDownloading(songId: String): Boolean {
        val db = AppDatabase.getDatabase(AppContextHolder.context)
        val task = db.downloadDao().getBySongId(songId)
        return task?.status?.isActive == true
    }
}

/** Keeps the old [AppContext.instance] access without an import cycle in tests. */
internal object AppContextHolder {
    val context: Context get() = com.ljyh.mei.AppContext.instance
}
