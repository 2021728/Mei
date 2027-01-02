package com.ljyh.mei.ui.screen.local

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import android.widget.Toast
import coil3.compose.AsyncImage
import com.ljyh.mei.constants.DownloadQuality
import com.ljyh.mei.data.model.domain.toMediaItem
import com.ljyh.mei.data.model.domain.toMediaMetadata
import com.ljyh.mei.data.model.room.DownloadStatus
import com.ljyh.mei.data.model.room.DownloadTask
import com.ljyh.mei.data.model.room.LocalSource
import com.ljyh.mei.data.model.room.LocalSourceState
import com.ljyh.mei.data.model.room.Song
import com.ljyh.mei.data.model.room.SourceType
import com.ljyh.mei.di.AppDatabase
import com.ljyh.mei.download.DownloadManager
import com.ljyh.mei.download.QualityVerdict
import com.ljyh.mei.playback.queue.ListQueue
import com.ljyh.mei.playback.queue.QueueSource
import com.ljyh.mei.ui.component.glass.MeiGlassIconButton
import com.ljyh.mei.ui.component.glass.MeiPinnedLazyPage
import com.ljyh.mei.ui.component.layout.meiPageGutter
import com.ljyh.mei.ui.local.LocalNavController
import com.ljyh.mei.ui.local.LocalPlayerConnection
import kotlinx.coroutines.launch

private enum class DownloadedFilter(val label: String) {
    RECENT("最近"), ALBUM("专辑"), ARTIST("艺术家"), BATCH("批次")
}

private data class DownloadedItem(
    val task: DownloadTask,
    val song: Song,
    val source: LocalSource?,
) {
    val active: Boolean get() = task.status.isActive
    val missing: Boolean get() = !active && (task.status == DownloadStatus.FAILED ||
        source?.state == LocalSourceState.MISSING.name)
    val corrupt: Boolean get() = !active && source?.state == LocalSourceState.CORRUPT.name
    val broken: Boolean get() = missing || corrupt
    val batchLabel: String
        get() = if (task.origin == DownloadManager.ORIGIN_AUTO_PLAY) "边听边下"
        else task.relativePath?.substringAfterLast('/')?.ifBlank { "未分类" } ?: "未分类"
}

/** Builds the local playback queue for the downloaded library (ids are the original NetEase ids). */
internal fun buildDownloadedQueue(songs: List<Song>, startSongId: String?, suffix: String): ListQueue {
    val items = songs.map { it.id to it.toMediaMetadata().toMediaItem() }
    val startIndex = startSongId?.let { id -> songs.indexOfFirst { it.id == id } }
        ?.takeIf { it >= 0 } ?: 0
    return ListQueue(
        id = "downloaded_$suffix",
        title = "已下载",
        items = items,
        startIndex = startIndex,
        source = QueueSource(QueueSource.Type.LOCAL, "downloaded_$suffix", "已下载"),
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun DownloadedLibraryScreen(
    scrollBehavior: TopAppBarScrollBehavior,
) {
    val navController = LocalNavController.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val playerConnection = LocalPlayerConnection.current
    val db = AppDatabase.getDatabase(context)

    val tasks by db.downloadDao().getDownloadedLibrary().collectAsState(initial = emptyList())
    val songs by db.songDao().getSongsBySource(SourceType.DOWNLOAD).collectAsState(initial = emptyList())
    val sources by db.localSourceDao().observeAll().collectAsState(initial = emptyList())

    val songsById = remember(songs) { songs.associateBy { it.id } }
    val sourcesById = remember(sources) { sources.associateBy { it.songId } }
    val items = remember(tasks, songsById, sourcesById) {
        tasks.mapNotNull { task ->
            val song = songsById[task.songId] ?: return@mapNotNull null
            DownloadedItem(task, song, sourcesById[task.songId])
        }
    }

    var filter by remember { mutableStateOf(DownloadedFilter.RECENT) }
    var query by remember { mutableStateOf("") }
    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf(setOf<String>()) }
    var pendingDelete by remember { mutableStateOf<List<DownloadedItem>>(emptyList()) }

    val visibleItems = remember(items, query) {
        if (query.isBlank()) items
        else items.filter { item ->
            item.song.title.contains(query, ignoreCase = true) ||
                item.song.artist.any { it.contains(query, ignoreCase = true) } ||
                item.song.album.contains(query, ignoreCase = true)
        }
    }
    val grouped: List<Pair<String?, List<DownloadedItem>>> = remember(visibleItems, filter) {
        when (filter) {
            DownloadedFilter.RECENT -> listOf(null to visibleItems)
            DownloadedFilter.ALBUM -> visibleItems
                .groupBy { it.song.album.ifBlank { "未知专辑" } }
                .toSortedMap().map { it.key to it.value }
            DownloadedFilter.ARTIST -> visibleItems
                .groupBy { it.song.artist.joinToString(" / ").ifBlank { "未知艺术家" } }
                .toSortedMap().map { it.key to it.value }
            DownloadedFilter.BATCH -> visibleItems
                .groupBy { it.batchLabel }
                .toSortedMap().map { it.key to it.value }
        }
    }
    val totalBytes = remember(items) {
        items.sumOf { it.task.actualBytes ?: it.source?.sizeBytes ?: it.song.fileSize }
    }

    fun play(list: List<DownloadedItem>, startId: String?, shuffle: Boolean) {
        if (list.isEmpty()) return
        val connection = playerConnection ?: return
        val songsInOrder = list.map { it.song }
        if (startId == null) {
            connection.playQueue(
                buildDownloadedQueue(songsInOrder, null, filter.name),
                startInShuffleMode = shuffle,
            )
        } else {
            connection.onTrackClicked(
                trackId = startId,
                buildQueue = { buildDownloadedQueue(songsInOrder, startId, filter.name) },
                fallbackSource = QueueSource(QueueSource.Type.LOCAL, "downloaded", "已下载"),
            )
        }
    }

    if (pendingDelete.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { pendingDelete = emptyList() },
            title = { Text("删除本地文件") },
            text = {
                Text(
                    if (pendingDelete.size == 1) {
                        "将从设备删除《${pendingDelete.first().song.title}》的音频文件、下载记录与本地台账。"
                    } else {
                        "将删除选中的 ${pendingDelete.size} 首已下载歌曲及其本地文件。"
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val targets = pendingDelete
                    pendingDelete = emptyList()
                    scope.launch {
                        targets.forEach { DownloadManager.deleteDownloaded(context, it.song.id) }
                        selectedIds = emptySet()
                        selectionMode = false
                    }
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = emptyList() }) { Text("取消") }
            },
        )
    }

    MeiPinnedLazyPage(
        title = "已下载",
        onNavigateBack = navController::navigateUp,
        actions = {
            MeiGlassIconButton(onClick = {
                scope.launch {
                    val summary = DownloadManager.scanLocalSources(context)
                    Toast.makeText(
                        context,
                        "检查完成：正常 ${summary.ok} · 丢失 ${summary.missing} · 损坏 ${summary.corrupt}",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }) {
                Icon(Icons.Rounded.Refresh, "检查本地文件")
            }
            if (selectionMode) {
                MeiGlassIconButton(
                    onClick = {
                        if (selectedIds.isNotEmpty()) {
                            pendingDelete = items.filter { it.song.id in selectedIds }
                        }
                    },
                    enabled = selectedIds.isNotEmpty(),
                ) {
                    Icon(Icons.Rounded.Delete, "删除所选")
                }
                MeiGlassIconButton(onClick = {
                    selectionMode = false
                    selectedIds = emptySet()
                }) {
                    Icon(Icons.Rounded.Close, "退出选择")
                }
            } else if (items.isNotEmpty()) {
                MeiGlassIconButton(onClick = { selectionMode = true }) {
                    Icon(Icons.Rounded.CheckCircle, "管理")
                }
            }
        },
    ) {
        item(key = "downloaded-header") {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = meiPageGutter(), vertical = 8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${items.size} 首 · ${formatBytes(totalBytes)}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    if (!selectionMode) {
                        TextButton(onClick = { play(visibleItems, null, false) }, enabled = visibleItems.isNotEmpty()) {
                            Text("播放全部")
                        }
                        TextButton(onClick = { play(visibleItems, null, true) }, enabled = visibleItems.isNotEmpty()) {
                            Text("随机播放")
                        }
                    }
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    placeholder = { Text("搜索标题 / 艺术家 / 专辑") },
                )
            }
        }
        item(key = "downloaded-filters") {
            Row(
                modifier = Modifier.fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = meiPageGutter(), vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DownloadedFilter.entries.forEach { entry ->
                    FilterChip(
                        selected = filter == entry,
                        onClick = { filter = entry },
                        label = { Text(entry.label) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                    )
                }
            }
        }
        if (items.isEmpty()) {
            item(key = "downloaded-empty") {
                Box(
                    Modifier.fillMaxWidth().padding(top = 64.dp, start = 24.dp, end = 24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            "还没有已下载的歌曲",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "可在播放页点下载，或在 设置 → 下载 打开「边听边下」自动缓存整首",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                        )
                    }
                }
            }
        } else if (visibleItems.isEmpty()) {
            item(key = "downloaded-no-match") {
                Box(Modifier.fillMaxWidth().padding(top = 48.dp), contentAlignment = Alignment.Center) {
                    Text("没有匹配的已下载歌曲", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else {
            grouped.forEach { (header, groupItems) ->
                if (header != null) {
                    item(key = "downloaded-header-${filter.name}-$header") {
                        Text(
                            header,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth()
                                .padding(horizontal = meiPageGutter())
                                .padding(top = 12.dp, bottom = 4.dp),
                        )
                    }
                }
                items(groupItems, key = { it.song.id }) { item ->
                    DownloadedItemRow(
                        item = item,
                        selectionMode = selectionMode,
                        selected = item.song.id in selectedIds,
                        onClick = {
                            if (selectionMode) {
                                selectedIds = if (item.song.id in selectedIds) {
                                    selectedIds - item.song.id
                                } else {
                                    selectedIds + item.song.id
                                }
                            } else {
                                play(listOf(item), item.song.id, false)
                            }
                        },
                        onLongClick = {
                            if (!selectionMode) selectionMode = true
                            selectedIds = if (item.song.id in selectedIds) {
                                selectedIds - item.song.id
                            } else {
                                selectedIds + item.song.id
                            }
                        },
                        onDelete = { pendingDelete = listOf(item) },
                        onRedownload = { scope.launch { DownloadManager.redownloadTask(context, item.song.id) } },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DownloadedItemRow(
    item: DownloadedItem,
    selectionMode: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onDelete: () -> Unit,
    onRedownload: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = meiPageGutter(), vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selectionMode) {
            Checkbox(checked = selected, onCheckedChange = { onClick() })
            Spacer(Modifier.width(4.dp))
        }
        AsyncImage(
            model = item.song.cover.ifEmpty { null },
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                item.song.title.ifBlank { item.task.songTitle },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                item.song.artist.joinToString(" / "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            when {
                item.missing -> {
                    val detail = item.task.failureDetail?.takeIf { it.isNotBlank() }
                    val label = when {
                        detail == null -> "本地文件已丢失 · 可重新下载"
                        item.task.failureCode?.startsWith("LOCAL_FILE_") == true -> detail
                        else -> "下载失败：$detail · 可重新下载"
                    }
                    Text(
                        label,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                item.corrupt -> Text(
                    "本地文件已损坏或不完整 · 可重新下载",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
                else -> Text(
                    qualityLabel(item.task),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (item.task.qualityVerdict == QualityVerdict.FALLBACK.name) {
                        Color(0xFFFFA726)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            Text(
                "${item.batchLabel} · ${formatSeconds(item.song.duration)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!selectionMode) {
            if (item.broken) {
                IconButton(onClick = onRedownload) {
                    Icon(
                        Icons.Rounded.Refresh, "重新下载",
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            IconButton(onClick = onDelete) {
                Icon(
                    Icons.Rounded.Delete, "删除",
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.error.copy(alpha = 0.7f),
                )
            }
        }
    }
}

private fun qualityLabel(task: DownloadTask): String {
    if (task.status.isActive) return activeStatusLabel(task)
    val verified = task.verifiedQuality?.takeIf { it.isNotBlank() }
        ?: task.quality.takeIf { it.isNotBlank() } ?: "未知音质"
    return if (task.qualityVerdict == QualityVerdict.FALLBACK.name) {
        val requested = DownloadQuality.entries.firstOrNull { it.name == task.requestedQuality }?.label ?: "目标档"
        "实测 $verified · 已回退（请求 $requested）"
    } else {
        "实测 $verified · 已校验"
    }
}

/** In-place progress line for a re-download / quality upgrade of a track already in the list. */
private fun activeStatusLabel(task: DownloadTask): String {
    val requested = DownloadQuality.entries.firstOrNull { it.name == task.requestedQuality }?.label ?: "目标音质"
    return when (task.status) {
        DownloadStatus.PENDING -> "等待升级至 $requested"
        DownloadStatus.WAITING_QUOTA -> "等待音源额度 · $requested"
        DownloadStatus.WAITING_NETWORK -> "等待 Wi‑Fi · $requested"
        DownloadStatus.WAITING_RETRY -> "下载中断，稍后自动续传 · $requested"
        DownloadStatus.RESOLVING -> "正在查找 $requested 音源…"
        DownloadStatus.DOWNLOADING -> "正在下载 $requested · ${task.progress}%"
        DownloadStatus.VERIFYING -> "正在校验 $requested 音质…"
        DownloadStatus.PUBLISHING -> "正在写入媒体库…"
        else -> "正在下载 $requested…"
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.2f GB".format(bytes / 1_073_741_824.0)
    bytes >= 1L shl 20 -> "%.1f MB".format(bytes / 1_048_576.0)
    bytes >= 1024L -> "%d KB".format(bytes / 1024L)
    else -> "$bytes B"
}

private fun formatSeconds(seconds: Long): String {
    val safe = seconds.coerceAtLeast(0L)
    return "%d:%02d".format(safe / 60, safe % 60)
}
