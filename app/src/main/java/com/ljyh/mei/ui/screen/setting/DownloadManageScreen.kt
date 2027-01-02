package com.ljyh.mei.ui.screen.setting

import com.ljyh.mei.ui.component.glass.MeiTopAppBar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.Pending
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.ljyh.mei.data.model.room.DownloadStatus
import com.ljyh.mei.data.model.room.DownloadTask
import com.ljyh.mei.data.model.room.SourceType
import com.ljyh.mei.di.AppDatabase
import com.ljyh.mei.ui.local.LocalNavController
import com.ljyh.mei.ui.component.glass.MeiPinnedLazyPage
import dev.chrisbanes.haze.rememberHazeState
import dev.chrisbanes.haze.hazeSource
import com.ljyh.mei.ui.local.LocalPlayerAwareWindowInsets
import com.ljyh.mei.ui.screen.backToMain
import com.ljyh.mei.download.DownloadManager
import com.ljyh.mei.download.FailureCode
import com.ljyh.mei.download.QualityVerdict
import com.ljyh.mei.playback.queue.QueueSource
import com.ljyh.mei.ui.local.LocalPlayerConnection
import com.ljyh.mei.ui.screen.Screen
import com.ljyh.mei.ui.screen.local.buildDownloadedQueue
import com.ljyh.mei.constants.DownloadQuality
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.ljyh.mei.ui.component.glass.MeiGlassIconButton
import com.ljyh.mei.ui.component.layout.meiPageGutter
import android.widget.Toast

private enum class DownloadFilter(val label: String, val icon: ImageVector) {
    ALL("全部", Icons.Rounded.Download),
    ACTIVE("进行中", Icons.Rounded.Download),
    PAUSED("已暂停", Icons.Rounded.Pause),
    COMPLETED("已完成", Icons.Rounded.CheckCircle),
    FAILED("失败", Icons.Rounded.Error),
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun DownloadManageScreen(
    scrollBehavior: TopAppBarScrollBehavior
) {
    val navController = LocalNavController.current
    val pageHaze = rememberHazeState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val db = AppDatabase.getDatabase(context)
    val playerConnection = LocalPlayerConnection.current
    val allTasks by db.downloadDao().getAll().collectAsState(initial = emptyList())
    val downloadedSongs by db.songDao().getSongsBySource(SourceType.DOWNLOAD)
        .collectAsState(initial = emptyList())
    val downloadedIds = remember(downloadedSongs) { downloadedSongs.map { it.id }.toSet() }
    var selectedFilter by remember { mutableStateOf(DownloadFilter.ALL) }

    val filteredTasks = remember(allTasks, selectedFilter) {
        when (selectedFilter) {
            DownloadFilter.ALL -> allTasks
            DownloadFilter.ACTIVE -> allTasks.filter {
                it.status.isActive
            }
            DownloadFilter.PAUSED -> allTasks.filter { it.status == DownloadStatus.PAUSED }
            DownloadFilter.COMPLETED -> allTasks.filter { it.status == DownloadStatus.COMPLETED }
            DownloadFilter.FAILED -> allTasks.filter { it.status == DownloadStatus.FAILED }
        }
    }

    val statusCounts = remember(allTasks) {
        DownloadFilter.entries.associateWith { filter ->
            when (filter) {
                DownloadFilter.ALL -> allTasks.size
                DownloadFilter.ACTIVE -> allTasks.count {
                    it.status.isActive
                }
                DownloadFilter.PAUSED -> allTasks.count { it.status == DownloadStatus.PAUSED }
                DownloadFilter.COMPLETED -> allTasks.count { it.status == DownloadStatus.COMPLETED }
                DownloadFilter.FAILED -> allTasks.count { it.status == DownloadStatus.FAILED }
            }
        }
    }

    MeiPinnedLazyPage(
        title = "下载管理",
        onNavigateBack = navController::navigateUp,
        actions = {
            MeiGlassIconButton(onClick = {
                scope.launch {
                    val summary = DownloadManager.scanLocalSources(context)
                    Toast.makeText(
                        context,
                        "扫描完成：正常 ${summary.ok} · 丢失 ${summary.missing} · 损坏 ${summary.corrupt}",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }) {
                Icon(Icons.Rounded.Refresh, "扫描本地音源")
            }
            MeiGlassIconButton(onClick = { Screen.DownloadedLibrary.navigate(navController) }) {
                Icon(Icons.Rounded.CheckCircle, "已下载")
            }
            if (allTasks.isNotEmpty()) {
                MeiGlassIconButton(onClick = { DownloadManager.deleteAll(context) }) {
                    Icon(Icons.Rounded.Delete, "清空")
                }
            }
        },
    ) {
        item(key = "download-filters") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = meiPageGutter(), vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DownloadFilter.entries.forEach { filter ->
                    val count = statusCounts[filter] ?: 0
                    FilterChip(
                        selected = selectedFilter == filter,
                        onClick = { selectedFilter = filter },
                        label = { Text("${filter.label} $count") },
                        leadingIcon = { Icon(filter.icon, null, modifier = Modifier.size(16.dp)) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    )
                }
            }
        }

        if (filteredTasks.isEmpty()) {
            item(key = "download-empty") {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(top = 64.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "没有${selectedFilter.label}的任务",
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                    )
                }
            }
        } else {
            items(filteredTasks, key = { it.songId }) { task ->
                val isLocalIssue = task.failureCode?.startsWith("LOCAL_FILE_") == true
                val canPlay = task.songId in downloadedIds &&
                    (task.status == DownloadStatus.COMPLETED || isLocalIssue)
                DownloadTaskItem(
                    task = task,
                    canPlay = canPlay,
                    onPlay = {
                        playerConnection?.onTrackClicked(
                            trackId = task.songId,
                            buildQueue = {
                                buildDownloadedQueue(downloadedSongs, task.songId, "manage")
                            },
                            fallbackSource = QueueSource(QueueSource.Type.LOCAL, "downloaded_manage", "已下载"),
                        )
                    },
                    onPause = { DownloadManager.pauseSong(context, task.songId) },
                    onResume = {
                        scope.launch {
                            DownloadManager.resumeSong(context, task.songId, "恢复下载")
                        }
                    },
                    onDelete = {
                        if (task.status == DownloadStatus.COMPLETED || isLocalIssue) {
                            scope.launch { DownloadManager.deleteDownloaded(context, task.songId) }
                        } else {
                            DownloadManager.deleteTask(context, task.songId)
                        }
                    },
                    onRetry = { scope.launch { DownloadManager.retrySong(context, task.songId) } },
                )
            }
        }
    }
}

@Composable
private fun DownloadTaskItem(
    task: DownloadTask,
    canPlay: Boolean,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onDelete: () -> Unit,
    onRetry: () -> Unit,
) {
    val (statusIcon, statusColor) = when (task.status) {
        DownloadStatus.DOWNLOADING, DownloadStatus.VERIFYING, DownloadStatus.PUBLISHING ->
            Icons.Rounded.Download to MaterialTheme.colorScheme.primary
        DownloadStatus.RESOLVING, DownloadStatus.WAITING_QUOTA,
        DownloadStatus.WAITING_NETWORK, DownloadStatus.WAITING_RETRY ->
            Icons.Rounded.Pending to MaterialTheme.colorScheme.primary
        DownloadStatus.COMPLETED -> Icons.Rounded.CheckCircle to Color(0xFF4CAF50)
        DownloadStatus.FAILED -> Icons.Rounded.Error to MaterialTheme.colorScheme.error
        DownloadStatus.PENDING -> Icons.Rounded.Pending to MaterialTheme.colorScheme.onSurfaceVariant
        DownloadStatus.PAUSED -> Icons.Rounded.Pause to Color(0xFFFFA726)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = canPlay, onClick = onPlay)
            .padding(horizontal = meiPageGutter(), vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(modifier = Modifier.size(44.dp)) {
            AsyncImage(
                model = task.songCover.ifEmpty { null },
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(6.dp))
            )
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(18.dp)
                    .background(Color.Black.copy(alpha = 0.55f), CircleShape)
            ) {
                Icon(
                    statusIcon, null,
                    tint = statusColor,
                    modifier = Modifier.size(12.dp)
                )
            }
        }

        Spacer(Modifier.width(10.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                task.songTitle.ifEmpty { task.songId },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                task.songArtist,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            qualitySummary(task)?.let { line ->
                Text(
                    line,
                    style = MaterialTheme.typography.labelSmall,
                    color = when {
                        task.status == DownloadStatus.FAILED -> MaterialTheme.colorScheme.error
                        task.qualityVerdict == QualityVerdict.FALLBACK.name -> Color(0xFFFFA726)
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (task.status.isActive) {
                Spacer(Modifier.height(4.dp))
                if (task.status == DownloadStatus.DOWNLOADING) {
                    LinearProgressIndicator(
                        progress = { task.progress / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }

        Spacer(Modifier.width(4.dp))

        Text(
            when (task.status) {
                DownloadStatus.PENDING -> "等待"
                DownloadStatus.WAITING_QUOTA -> "等待额度"
                DownloadStatus.WAITING_NETWORK -> "等待网络"
                DownloadStatus.WAITING_RETRY -> "等待重试"
                DownloadStatus.RESOLVING -> "解析音源"
                DownloadStatus.DOWNLOADING -> "${task.progress}%"
                DownloadStatus.VERIFYING -> "校验"
                DownloadStatus.PUBLISHING -> "写入"
                DownloadStatus.PAUSED -> "已暂停"
                DownloadStatus.COMPLETED ->
                    if (task.qualityVerdict == QualityVerdict.FALLBACK.name) "已回退" else "完成"
                DownloadStatus.FAILED -> "失败"
            },
            style = MaterialTheme.typography.labelSmall,
            color = statusColor
        )

        Spacer(Modifier.width(4.dp))

        when (task.status) {
            DownloadStatus.PENDING, DownloadStatus.WAITING_QUOTA, DownloadStatus.WAITING_NETWORK,
            DownloadStatus.WAITING_RETRY, DownloadStatus.RESOLVING,
            DownloadStatus.DOWNLOADING, DownloadStatus.VERIFYING, DownloadStatus.PUBLISHING -> {
                IconButton(onClick = onPause) {
                    Icon(Icons.Rounded.Pause, "暂停", modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Rounded.Delete, "删除", modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.error.copy(alpha = 0.7f))
                }
            }
            DownloadStatus.PAUSED -> {
                IconButton(onClick = onResume) {
                    Icon(Icons.Rounded.PlayArrow, "恢复", modifier = Modifier.size(18.dp),
                        tint = Color(0xFF4CAF50))
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Rounded.Delete, "删除", modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.error.copy(alpha = 0.7f))
                }
            }
            DownloadStatus.FAILED -> {
                IconButton(onClick = onRetry) {
                    Icon(Icons.Rounded.Refresh, "重试", modifier = Modifier.size(18.dp),
                        tint = Color(0xFF4CAF50))
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Rounded.Delete, "删除", modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.error.copy(alpha = 0.7f))
                }
            }
            DownloadStatus.COMPLETED -> {
                IconButton(onClick = onDelete) {
                    Icon(Icons.Rounded.Delete, "删除", modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.error.copy(alpha = 0.7f))
                }
            }
        }
    }
}

private fun requestedLabel(task: DownloadTask): String =
    DownloadQuality.entries.firstOrNull { it.name == task.requestedQuality }?.label
        ?: task.requestedQuality.orEmpty().ifBlank { "未知" }

/** One line that always states requested vs delivered quality, fallback or failure reason. */
private fun qualitySummary(task: DownloadTask): String? {
    val requested = requestedLabel(task)
    val verdict = task.qualityVerdict
    val verified = task.verifiedQuality?.takeIf { it.isNotBlank() } ?: task.quality.takeIf { it.isNotBlank() }
    val source = task.sourceName?.takeIf { it.isNotBlank() }
    return when (task.status) {
        DownloadStatus.FAILED -> {
            val detail = task.failureDetail?.takeIf { it.isNotBlank() } ?: failureLabel(task.failureCode)
            "请求 $requested · $detail"
        }
        DownloadStatus.COMPLETED -> {
            val extras = listOfNotNull(
                if (task.reusedFromPlayback == true && source?.startsWith("播放复用") != true) {
                    "复用播放流"
                } else null,
                if (task.origin == "AUTO_PLAY") "边听边下" else null,
            )
            if (verdict == QualityVerdict.FALLBACK.name) {
                "请求 $requested → 实际 ${verified ?: "更低档"}（已回退）" +
                    if (extras.isEmpty()) "" else " · " + extras.joinToString(" · ")
            } else {
                listOfNotNull(verified, "已校验", *extras.toTypedArray(), source)
                    .joinToString(" · ").ifBlank { null }
            }
        }
        DownloadStatus.VERIFYING -> "请求 $requested · 正在校验文件完整性"
        DownloadStatus.PUBLISHING -> "请求 $requested · 写入系统媒体库"
        DownloadStatus.RESOLVING, DownloadStatus.WAITING_QUOTA,
        DownloadStatus.WAITING_NETWORK -> "请求 $requested"
        DownloadStatus.WAITING_RETRY ->
            task.failureDetail?.takeIf { it.isNotBlank() } ?: "请求 $requested · 等待自动重试"
        else -> task.requestedQuality?.takeIf { it.isNotBlank() }?.let { "请求 $requested" }
    }
}

private fun failureLabel(code: String?): String = when (code) {
    FailureCode.NO_SOURCE.name -> "无可用音源或该档位不可得"
    FailureCode.QUALITY_BELOW_FLOOR.name -> "实测音质低于下限"
    FailureCode.QUALITY_UNKNOWN.name -> "无法识别文件音质"
    FailureCode.DURATION_MISMATCH.name -> "音频时长不符"
    FailureCode.HTTP_ERROR.name -> "下载失败或连接中断"
    FailureCode.IO_ERROR.name -> "写入媒体库失败"
    FailureCode.INTERRUPTED.name -> "任务中断"
    FailureCode.QUOTA_TIMEOUT.name -> "等待额度超时"
    FailureCode.LOCAL_FILE_MISSING.name -> "本地文件已丢失，可重新下载"
    FailureCode.LOCAL_FILE_UNPLAYABLE.name -> "本地文件无法使用，可重新下载"
    FailureCode.INCOMPLETE.name -> "下载不完整（已保留缓存，可续传）"
    FailureCode.TRUNCATED.name -> "文件不完整（尾部校验失败）"
    FailureCode.LENGTH_UNKNOWN.name -> "无法确认文件总大小"
    FailureCode.SOURCE_EXPIRED.name -> "音源地址失效，重新解析未成功"
    FailureCode.PUBLISH_MISMATCH.name -> "写入媒体库后校验不一致"
    else -> "失败"
}

