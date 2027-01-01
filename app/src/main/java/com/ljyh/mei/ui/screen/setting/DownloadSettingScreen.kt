package com.ljyh.mei.ui.screen.setting

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.Lyrics
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.ljyh.mei.constants.AutoDownloadOnPlayKey
import com.ljyh.mei.constants.AutoDownloadOnPlayWifiOnlyKey
import com.ljyh.mei.constants.DownloadPathKey
import com.ljyh.mei.constants.DownloadQuality
import com.ljyh.mei.constants.DownloadQualityKey
import com.ljyh.mei.constants.EmbedOriginalTtmlKey
import com.ljyh.mei.ui.screen.setting.component.EditTextPreference
import com.ljyh.mei.ui.screen.setting.component.EnumListPreference
import com.ljyh.mei.ui.screen.setting.component.PreferenceEntry
import com.ljyh.mei.di.AppDatabase
import com.ljyh.mei.ui.screen.Screen
import com.ljyh.mei.ui.component.IconButton
import com.ljyh.mei.ui.screen.setting.component.PreferenceSection
import com.ljyh.mei.ui.screen.setting.component.SwitchPreference
import com.ljyh.mei.ui.local.LocalNavController
import androidx.compose.foundation.layout.fillMaxSize
import com.ljyh.mei.ui.component.glass.LocalMeiPageScroll
import com.ljyh.mei.ui.component.glass.MeiLargeTitle
import com.ljyh.mei.ui.component.glass.MeiPinnedPage
import com.ljyh.mei.ui.local.LocalPlayerAwareWindowInsets
import com.ljyh.mei.ui.screen.backToMain
import com.ljyh.mei.download.DownloadManager
import com.ljyh.mei.utils.preferences.rememberEnumPreference
import com.ljyh.mei.utils.preferences.rememberPreference

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadSettingScreen(
    scrollBehavior: TopAppBarScrollBehavior
) {
    val navController = LocalNavController.current

    val defaultPath = DownloadManager.getDefaultDownloadPath()

    val (downloadPath, onDownloadPathChange) = rememberPreference(
        key = DownloadPathKey,
        defaultValue = defaultPath
    )

    val (downloadQuality, onDownloadQualityChange) = rememberEnumPreference(
        key = DownloadQualityKey,
        defaultValue = DownloadQuality.EXHIGH,
    )
    val (embedOriginalTtml, onEmbedOriginalTtmlChange) = rememberPreference(
        key = EmbedOriginalTtmlKey,
        defaultValue = false
    )

    MeiPinnedPage(
        title = "下载",
        onNavigateBack = navController::navigateUp,
    ) { paddingValues ->
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(LocalMeiPageScroll.current!!)
                .padding(paddingValues)
        ) {
            MeiLargeTitle("下载")

            PreferenceSection("下载文件") {

                EditTextPreference(
                    title = { Text("保存位置") },
                    icon = { Icon(Icons.Rounded.Folder, null) },
                    value = downloadPath,
                    onValueChange = onDownloadPathChange
                )

                EnumListPreference(
                    title = { Text("下载音质") },
                    icon = { Icon(Icons.Rounded.HighQuality, null) },
                    selectedValue = downloadQuality,
                    onValueSelected = onDownloadQualityChange,
                    valueText = { "${it.label} - ${it.description}" }
                )

                SwitchPreference(
                    title = { Text("保留原始 TTML 歌词") },
                    description = "有 TTML 时原样嵌入并保存 .ttml；关闭时使用普通 LRC",
                    icon = { Icon(Icons.Rounded.Lyrics, null) },
                    checked = embedOriginalTtml,
                    onCheckedChange = onEmbedOriginalTtmlChange
                )
            }

            PreferenceSection("下载队列") {
                val context = LocalContext.current
                val activeDownloads by AppDatabase.getDatabase(context)
                    .downloadDao().activeCount().collectAsState(initial = 0)
                val (autoDownloadOnPlay, onAutoDownloadOnPlayChange) = rememberPreference(
                    key = AutoDownloadOnPlayKey,
                    defaultValue = false,
                )
                val (autoDownloadWifiOnly, onAutoDownloadWifiOnlyChange) = rememberPreference(
                    key = AutoDownloadOnPlayWifiOnlyKey,
                    defaultValue = true,
                )
                SwitchPreference(
                    title = { Text("边听边下") },
                    description = "播放开始时在后台把整首完整缓存到本地，与播放进度无关（快进/切歌不影响），支持断点续传与自动恢复；完成后出现在「已下载」",
                    checked = autoDownloadOnPlay,
                    onCheckedChange = onAutoDownloadOnPlayChange,
                )
                if (autoDownloadOnPlay) {
                    SwitchPreference(
                        title = { Text("边听边下仅 Wi-Fi") },
                        description = "关闭后移动网络下也会自动缓存正在播放的歌曲",
                        checked = autoDownloadWifiOnly,
                        onCheckedChange = onAutoDownloadWifiOnlyChange,
                    )
                }
                PreferenceEntry(
                    title = { Text("音源请求限额") },
                    description = "为网易云、解灰与各 LX 脚本分别设置每分钟请求上限",
                    onClick = { Screen.SourceQuota.navigate(navController) },
                )
                PreferenceEntry(
                    title = { Text("已下载音乐") },
                    description = "查看、播放和管理已完整下载的歌曲",
                    onClick = { Screen.DownloadedLibrary.navigate(navController) },
                )
                PreferenceEntry(
                    title = { Text("下载管理") },
                    description = if (activeDownloads > 0) {
                        "$activeDownloads 个任务进行中 · 查看进度、音质校验与失败原因"
                    } else {
                        "查看下载进度、音质校验与失败原因"
                    },
                    onClick = { Screen.DownloadManage.navigate(navController) },
                )
            }
        }
    }
}
