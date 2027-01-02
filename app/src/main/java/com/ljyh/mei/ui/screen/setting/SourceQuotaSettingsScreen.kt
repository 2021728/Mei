package com.ljyh.mei.ui.screen.setting

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.edit
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.ljyh.mei.playback.source.quota.QuotaKeys
import com.ljyh.mei.playback.source.quota.SourceQuotaRulesKey
import com.ljyh.mei.playback.source.quota.decodeQuotaRules
import com.ljyh.mei.playback.source.quota.encodeQuotaRules
import com.ljyh.mei.ui.component.glass.LocalMeiPageScroll
import com.ljyh.mei.ui.component.glass.MeiLargeTitle
import com.ljyh.mei.ui.component.glass.MeiPinnedPage
import com.ljyh.mei.ui.local.LocalNavController
import com.ljyh.mei.ui.screen.setting.component.ListPreference
import com.ljyh.mei.ui.screen.setting.component.PreferenceSection
import com.ljyh.mei.utils.preferences.dataStore
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Per-source request budgets: every chain node and every LX script can be limited to N requests
 * per rolling minute. Zero means unlimited (the default keeps existing behaviour).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SourceQuotaSettingsScreen(
    scrollBehavior: TopAppBarScrollBehavior,
    viewModel: LxSourcesViewModel = hiltViewModel(),
) {
    val navController = LocalNavController.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val rules by remember(context) {
        context.dataStore.data.map { it[SourceQuotaRulesKey].decodeQuotaRules() }.distinctUntilChanged()
    }.collectAsState(initial = emptyMap())
    val scripts by viewModel.scripts.collectAsState()

    fun setRule(key: String, perMinute: Int) {
        scope.launch {
            context.dataStore.edit { preferences ->
                val updated = preferences[SourceQuotaRulesKey].decodeQuotaRules().toMutableMap()
                if (perMinute <= 0) updated.remove(key) else updated[key] = perMinute
                preferences[SourceQuotaRulesKey] = updated.encodeQuotaRules()
            }
        }
    }

    MeiPinnedPage(title = "音源请求限额", onNavigateBack = navController::navigateUp) { paddingValues ->
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(paddingValues)
        ) {
            MeiLargeTitle("音源请求限额")

            PreferenceSection("每分钟请求上限") {
                QuotaRow(
                    label = "网易云",
                    description = "官方接口取流。播放时额度用尽会跳过该节点；下载时会等待额度。",
                    current = rules[QuotaKeys.NETEASE] ?: 0,
                ) { setRule(QuotaKeys.NETEASE, it) }
                QuotaRow(
                    label = "解灰",
                    description = "旧 QQ / 酷我 / 咪咕解析器。",
                    current = rules[QuotaKeys.UNBLOCK] ?: 0,
                ) { setRule(QuotaKeys.UNBLOCK, it) }
                QuotaRow(
                    label = "LX 自定义音源组",
                    description = "每次向 LX 节点发起解析计一次；组内脚本还要各自满足下方单独限额。",
                    current = rules[QuotaKeys.LX_GROUP] ?: 0,
                ) { setRule(QuotaKeys.LX_GROUP, it) }
            }

            PreferenceSection("LX 脚本单独限额") {
                val list = scripts.orEmpty()
                if (list.isEmpty()) {
                    Text(
                        "尚未导入 LX 脚本",
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                list.forEach { script ->
                    QuotaRow(
                        label = script.name.ifBlank { script.id.take(8) },
                        description = "脚本 ${script.id.take(8)} · ${if (script.enabled) "已启用" else "未启用"}",
                        current = rules[QuotaKeys.lxScript(script.id)] ?: 0,
                    ) { setRule(QuotaKeys.lxScript(script.id), it) }
                }
            }

            Text(
                "0 表示不限制（默认）。额度按进程内 60 秒滑动窗口统计，重启应用后清零。播放时超限的音源直接跳过该节点；下载时最长等待约 65 秒，期间在下载管理中显示「等待额度」。",
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun QuotaRow(
    label: String,
    description: String,
    current: Int,
    onSelect: (Int) -> Unit,
) {
    val presets = listOf(0, 5, 10, 20, 30, 60)
    val values = (presets + current).distinct().sorted()
    ListPreference(
        title = { Text(label) },
        description = "$description 当前：${if (current == 0) "不限" else "$current 次/分钟"}",
        selectedValue = current,
        values = values,
        valueText = { if (it == 0) "不限" else "$it 次/分钟" },
        onValueSelected = onSelect,
    )
}
