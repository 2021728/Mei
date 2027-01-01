package com.ljyh.mei.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.ljyh.mei.MainActivity
import com.ljyh.mei.R
import com.ljyh.mei.constants.AutoDownloadOnPlayWifiOnlyKey
import com.ljyh.mei.data.model.room.DownloadStatus
import com.ljyh.mei.data.model.room.DownloadTask
import com.ljyh.mei.di.AppDatabase
import com.ljyh.mei.playback.source.MediaUriProvider
import com.ljyh.mei.playback.source.PlaybackStreamCache
import com.ljyh.mei.playback.source.lx.AudioUrlProbe
import com.ljyh.mei.utils.image.CoverImageDownloader
import com.ljyh.mei.utils.lyric.DownloadLyricProvider
import com.ljyh.mei.utils.preferences.dataStore
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import timber.log.Timber
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@EntryPoint
@InstallIn(SingletonComponent::class)
interface DownloadWorkerEntryPoint {
    fun downloadLyricProvider(): DownloadLyricProvider
    fun mediaUriProvider(): MediaUriProvider
    fun audioUrlProbe(): AudioUrlProbe
    fun localSourceRegistry(): LocalSourceRegistry
    fun downloadedAudioVerifier(): DownloadedAudioVerifier
    fun playbackStreamCache(): PlaybackStreamCache
    fun stagingCache(): DownloadStagingCache
    fun integrityVerifier(): AudioIntegrityVerifier
}

/** Whether the active network is unmetered (Wi-Fi / Ethernet / unmetered cellular). */
internal object DownloadNetwork {
    fun isUnmetered(context: Context): Boolean {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) return true
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }
}

/**
 * Drains `download_task` as a queue: manual tasks first, automatic (save-while-playing) tasks at
 * most two at a time and never ahead of manual ones. A task interrupted by a process death is
 * reset to PENDING by the reconciler and resumes from its staged bytes; retryable failures are
 * re-queued with back-off through a delayed worker.
 */
open class DownloadWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    companion object {
        // Retained for compatibility with work requests persisted by older builds.
        const val KEY_SONG_IDS = "song_ids_json"
        const val KEY_PLAYLIST_NAME = "playlist_name"
        const val KEY_DOWNLOAD_PATH = "download_path"
        const val KEY_SAVE_SEPARATE_LYRICS = "save_separate_lyrics"
        const val CHANNEL_ID = "download_channel"
        const val NOTIFICATION_ID = 1001
        private const val CONCURRENCY = 3
        private const val AUTO_CONCURRENCY = 2

        /** Serialises queue runs across duplicate/old work requests in this process. */
        private val queueLock = Mutex()

        @Volatile
        private var sharedClient: OkHttpClient? = null

        fun getDownloadClient(): OkHttpClient {
            return sharedClient ?: synchronized(this) {
                sharedClient ?: OkHttpClient.Builder()
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .readTimeout(300, TimeUnit.SECONDS)
                    .writeTimeout(30, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .build().also { sharedClient = it }
            }
        }

        fun createNotificationChannel(context: Context) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "音乐下载",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "歌曲下载进度通知"
            }
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private val entryPoint: DownloadWorkerEntryPoint by lazy {
        EntryPointAccessors.fromApplication(applicationContext, DownloadWorkerEntryPoint::class.java)
    }

    override suspend fun doWork(): Result {
        if (isStopped) return Result.success()
        createNotificationChannel(applicationContext)
        return queueLock.withLock {
            try {
                runQueue()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.tag("DownloadWorker").w("queue run failed: %s", error.javaClass.simpleName)
                Result.retry()
            }
        }
    }

    private suspend fun runQueue(): Result {
        val db = AppDatabase.getDatabase(applicationContext)
        val dao = db.downloadDao()
        val now = System.currentTimeMillis()
        // Anything left mid-flight by a killed process resumes as PENDING from its staged bytes.
        dao.resetStaleActive(now)

        val prefs = applicationContext.dataStore.data.first()
        val wifiOnly = prefs[AutoDownloadOnPlayWifiOnlyKey] ?: true
        val unmetered = DownloadNetwork.isUnmetered(applicationContext)

        val queue = dao.getQueue()
        val runnable = ArrayList<DownloadTask>()
        for (task in queue) {
            if (task.status == DownloadStatus.WAITING_RETRY && (task.nextRetryAt ?: 0L) > now) continue
            if (task.origin == "AUTO_PLAY" && wifiOnly && !unmetered) {
                if (task.status != DownloadStatus.WAITING_NETWORK) dao.markWaitingNetwork(task.songId, now)
                continue
            }
            if (task.status == DownloadStatus.WAITING_NETWORK) {
                dao.updateStatus(task.songId, DownloadStatus.PENDING, now)
            }
            runnable += task
        }

        val total = runnable.size
        val completed = AtomicInteger(0)
        val failed = AtomicInteger(0)
        if (total > 0) {
            val processor = createProcessor(db)
            showNotification("准备下载...", 0)
            val totalSemaphore = Semaphore(CONCURRENCY)
            val autoSemaphore = Semaphore(AUTO_CONCURRENCY)
            coroutineScope {
                runnable.map { task ->
                    async(Dispatchers.IO) {
                        val isAuto = task.origin == "AUTO_PLAY"
                        if (isAuto) autoSemaphore.acquire()
                        try {
                            totalSemaphore.withPermit {
                                if (isStopped) return@withPermit
                                when (processor.process(task.songId, isWorkerStopping = { isStopped })) {
                                    ProcessResult.COMPLETED -> completed.incrementAndGet()
                                    ProcessResult.FAILED -> failed.incrementAndGet()
                                    else -> Unit
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } finally {
                            if (isAuto) autoSemaphore.release()
                        }
                        val done = completed.get() + failed.get()
                        showNotification(
                            "正在下载 ($done/$total)",
                            (done * 100 / total).coerceIn(0, 100),
                        )
                    }
                }.awaitAll()
            }
            val text = if (failed.get() > 0) {
                "完成 ${completed.get()}，失败 ${failed.get()}"
            } else {
                "下载完成"
            }
            showNotification(text, 100, ongoing = false)
        }

        val remaining = dao.getQueue()
        val earliestRetry = remaining
            .filter { it.status == DownloadStatus.WAITING_RETRY }
            .mapNotNull { it.nextRetryAt }
            .minOrNull()
        if (earliestRetry != null) {
            DownloadManager.scheduleQueueRetry(
                applicationContext,
                maxOf(1_000L, earliestRetry - System.currentTimeMillis()),
            )
        }
        return Result.success()
    }

    private fun createProcessor(db: AppDatabase): SongDownloadProcessor = SongDownloadProcessor(
        context = applicationContext,
        db = db,
        mediaUriProvider = entryPoint.mediaUriProvider(),
        audioUrlProbe = entryPoint.audioUrlProbe(),
        playbackStreamCache = entryPoint.playbackStreamCache(),
        stagingCache = entryPoint.stagingCache(),
        integrityVerifier = entryPoint.integrityVerifier(),
        localSourceRegistry = entryPoint.localSourceRegistry(),
        lyricProvider = entryPoint.downloadLyricProvider(),
        coverCache = DownloadCoverCache(fetch = { url -> CoverImageDownloader.downloadImageBytes(url) }),
        callFactory = getDownloadClient(),
    )

    private fun showNotification(title: String, progress: Int, ongoing: Boolean = progress < 100) {
        try {
            val intent = Intent(applicationContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                applicationContext, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText("Mei 音乐下载")
                .setSmallIcon(R.drawable.baseline_download_24)
                .setOngoing(ongoing)
                .setProgress(100, progress, !ongoing)
                .setContentIntent(pendingIntent)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
            NotificationManagerCompat.from(applicationContext).notify(NOTIFICATION_ID, notification)
        } catch (error: SecurityException) {
            Timber.w(error, "Notification permission not granted")
        }
    }
}

data class SongDownloadInfo(
    val songId: String,
    val url: String?,
    val songTitle: String,
    val songArtist: List<String>,
    val songAlbum: String,
    val songCover: String,
    val duration: Long,
    val fileType: String = "",
    val lyric: String = "",
)
