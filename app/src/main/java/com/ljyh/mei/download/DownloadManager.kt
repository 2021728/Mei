package com.ljyh.mei.download

import android.content.Context
import androidx.core.net.toUri
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.ljyh.mei.AppContext
import com.ljyh.mei.constants.DownloadPathKey
import com.ljyh.mei.constants.DownloadQuality
import com.ljyh.mei.constants.DownloadQualityKey
import dagger.hilt.android.EntryPointAccessors
import com.ljyh.mei.data.model.domain.MediaMetadata
import com.ljyh.mei.data.model.room.DownloadStatus
import com.ljyh.mei.data.model.room.DownloadTask
import com.ljyh.mei.di.AppDatabase
import com.ljyh.mei.utils.preferences.dataStore
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber

object DownloadManager {
    private const val WORK_NAME_PREFIX = "download_playlist_"

    fun getDefaultDownloadPath(): String {
        return "Music/Mei"
    }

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
        playlistId = playlistId,
        downloadPath = downloadPath,
        saveSeparateLyrics = saveSeparateLyrics,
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
        playlistId: String = "",
        downloadPath: String = getDefaultDownloadPath(),
        saveSeparateLyrics: Boolean = false,
        origin: String = "MANUAL",
    ) {
        DownloadWorker.createNotificationChannel(context)

        withContext(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(context)

            val uniqueWorkName = WORK_NAME_PREFIX + playlistId.ifEmpty { System.currentTimeMillis().toString() }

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
                    createdAt = System.currentTimeMillis(),
                    updatedAt = System.currentTimeMillis()
                )
            }

            db.downloadDao().insertAll(tasks)

            val songIdsJson = DownloadSongIdsCodec.encode(songs.map { it.songId })

            val workRequest = OneTimeWorkRequestBuilder<DownloadWorker>()
                .addTag("download")
                .addTag(uniqueWorkName)
                .setInputData(
                    androidx.work.Data.Builder()
                        .putString(DownloadWorker.KEY_SONG_IDS, songIdsJson)
                        .putString(DownloadWorker.KEY_PLAYLIST_NAME, playlistName)
                        .putString(DownloadWorker.KEY_DOWNLOAD_PATH, downloadPath)
                        .putBoolean(DownloadWorker.KEY_SAVE_SEPARATE_LYRICS, saveSeparateLyrics)
                        .build()
                )
                .build()

            val wm = WorkManager.getInstance(context)
            // Return only after WorkManager has persisted the operation. Callers may clear saved
            // confirmation state after success, so acknowledging the queued operation early loses intent.
            wm.enqueueUniqueWork(uniqueWorkName, ExistingWorkPolicy.REPLACE, workRequest).result.get()
            Timber.tag("DownloadManager").d("Work enqueued: name=$uniqueWorkName, songs=${songs.size}")
        }
    }

    fun pauseSong(context: Context, songId: String) {
        kotlinx.coroutines.runBlocking {
            AppDatabase.getDatabase(context).downloadDao().updateStatus(songId, DownloadStatus.PAUSED)
        }
    }

    suspend fun resumeSong(
        context: Context,
        songId: String,
        playlistName: String,
        downloadPath: String = getDefaultDownloadPath()
    ) {
        val db = AppDatabase.getDatabase(context)
        val task = db.downloadDao().getBySongId(songId) ?: return
        db.downloadDao().updateStatus(songId, DownloadStatus.PENDING)
        enqueue(
            context = context,
            songs = listOf(
                SongDownloadInfo(
                    songId = task.songId,
                    url = task.url,
                    songTitle = task.songTitle,
                    songArtist = task.songArtist.split("/").map { it.trim() }.filter { it.isNotBlank() },
                    songAlbum = task.songAlbum,
                    songCover = task.songCover,
                    duration = task.durationMs ?: 0,
                    fileType = task.fileType,
                )
            ),
            playlistName = playlistName,
            quality = DownloadQuality.entries.firstOrNull { it.name == task.requestedQuality }
                ?: defaultQuality(context),
            playlistId = "resume_${System.currentTimeMillis()}",
            downloadPath = downloadPath,
            saveSeparateLyrics = task.saveSeparateLyrics,
        )
    }

    fun deleteTask(context: Context, songId: String) {
        kotlinx.coroutines.runBlocking {
            AppDatabase.getDatabase(context).downloadDao().delete(songId)
        }
    }

    /** Re-queue a failed task with its original requested quality and metadata. */
    suspend fun retrySong(
        context: Context,
        songId: String,
        playlistName: String = "重试下载",
    ) {
        val db = AppDatabase.getDatabase(context)
        val task = db.downloadDao().getBySongId(songId) ?: return
        db.downloadDao().retryReset(songId, System.currentTimeMillis())
        enqueue(
            context = context,
            songs = listOf(
                SongDownloadInfo(
                    songId = task.songId,
                    url = null,
                    songTitle = task.songTitle,
                    songArtist = task.songArtist.split("/").map { it.trim() }.filter { it.isNotBlank() },
                    songAlbum = task.songAlbum,
                    songCover = task.songCover,
                    duration = task.durationMs ?: 0,
                    fileType = "",
                )
            ),
            playlistName = playlistName,
            quality = DownloadQuality.entries.firstOrNull { it.name == task.requestedQuality }
                ?: defaultQuality(context),
            playlistId = "retry_${songId}_${System.currentTimeMillis()}",
            saveSeparateLyrics = task.saveSeparateLyrics,
        )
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
        }
    }

    fun cancelAll(context: Context) {
        WorkManager.getInstance(context).cancelAllWorkByTag("download")
    }

    fun isSongDownloaded(songId: String): Boolean {
        val db = AppDatabase.getDatabase(AppContext.instance)
        val song = kotlinx.coroutines.runBlocking { db.songDao().getSong(songId).first() }
        val path = song?.path ?: return false
        if (path.startsWith("content://")) {
            return runCatching {
                AppContext.instance.contentResolver.openInputStream(path.toUri())?.use { true } ?: false
            }.getOrDefault(false)
        }
        return File(path).isFile
    }

    /** Existing app-library files can have their lyrics repaired without an audio URL. */
    suspend fun existingLocalSongIds(context: Context, songIds: Collection<String>): Set<String> =
        withContext(Dispatchers.IO) {
            if (songIds.isEmpty()) return@withContext emptySet()
            val wanted = songIds.toHashSet()
            AppDatabase.getDatabase(context).songDao().getLocalSongs().first()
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
                }
                .map { it.id }
                .toSet()
        }

    /**
     * "边听边下": enqueue the currently playing stream with its metadata. The worker checks
     * [com.ljyh.mei.playback.source.PlaybackStreamCache] first, so the URL just resolved for
     * playback is reused without spending another source request.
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
        if (isSongDownloaded(songId) || isSongDownloading(songId)) return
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
                    duration = durationMs,
                    fileType = "",
                )
            ),
            playlistName = "边听边下",
            quality = quality,
            playlistId = "autoplay_${System.currentTimeMillis()}",
            downloadPath = path,
            saveSeparateLyrics = false,
            origin = "AUTO_PLAY",
        )
    }

    suspend fun isSongDownloading(songId: String): Boolean {
        val db = AppDatabase.getDatabase(AppContext.instance)
        val task = db.downloadDao().getBySongId(songId)
        return task?.status?.isActive == true
    }
}
