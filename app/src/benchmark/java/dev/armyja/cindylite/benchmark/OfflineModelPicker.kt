package dev.armyja.cindylite.benchmark

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.tasks.ModelOption
import dev.armyja.cindylite.tasks.ModelFavorites
import dev.armyja.cindylite.tasks.SavedModel
import dev.armyja.cindylite.ui.BuddyModelControl
import dev.armyja.cindylite.ui.LocalBuddyModelControl
import dev.armyja.cindylite.ui.UnifiedModelPicker
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.ui.LiteModalBottomSheet
import dev.armyja.cindylite.ui.SessionModelPicker
import dev.armyja.cindylite.ui.effortName
import kotlinx.coroutines.delay
import java.io.IOException

private enum class PickerScenario(val title: String) {
    SHORT("短列表 + 当前/待生效/不可用"),
    LONG("长列表（内部滚动）"),
    MULTI("多供应商 + 多引擎 + 插件 + 重名"),
    NO_EFFORT("无思考强度"),
    MULTILINE("多行选项 / 长来源名"),
    LOADING("加载 → 实际数据切换"),
    ERROR("读取错误 → 重试")
}

private data class PickerSampleState(val scenario: PickerScenario) {
    private var attempts = 0
    suspend fun load(): List<ModelOption> {
        val attempt = attempts++
        return when (scenario) {
            PickerScenario.LOADING -> {
                delay(1100)
                pickerOptions(PickerScenario.SHORT)
            }
            PickerScenario.ERROR -> {
                if (attempt == 0) throw IOException("离线样例：读取模型失败，点底部重试重新加载")
                delay(250)
                pickerOptions(PickerScenario.SHORT)
            }
            else -> pickerOptions(scenario)
        }
    }
}

private val samplePickerTask = Task(
    id = "offline-picker",
    title = "离线模型选择",
    workingDir = null,
    agent = "codex",
    model = "gpt-current",
    updatedAt = 1_700_000_000_000L,
    running = false,
    preview = "",
    providerId = "provider-a",
    effort = "medium"
)

/**
 * --ez picker true. No-network picker comparator using the production SessionModelPicker inside
 * LiteModalBottomSheet. Pick a scenario outside the sheet; the panel stays at the same fixed
 * viewport across loading, data, errors, provider/model/effort changes.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OfflineModelPicker() {
    var scenario by remember { mutableStateOf(PickerScenario.LOADING) }
    var run by remember { mutableIntStateOf(0) }
    var open by remember { mutableStateOf(true) }
    var lastSelection by remember { mutableStateOf("尚未确认（关闭面板不会写入）") }
    val state = remember(run, scenario) { PickerSampleState(scenario) }
    val favorites = remember { memoryFavorites() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("模型选择器离线坐标样例", style = MaterialTheme.typography.titleMedium)
        Text("全部为内存假数据；选择后点底部按钮才会确认，直接关闭不会写入。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        Text(lastSelection, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(8.dp))
        Button(onClick = {
            run++
            open = true
        }, enabled = !open) { Text("打开当前样例：${scenario.title}") }
        Spacer(Modifier.height(4.dp))
        for (item in PickerScenario.entries) {
            TextButton(onClick = {
                scenario = item
                run++
                open = true
            }, enabled = !open) { Text(item.title) }
        }
    }
    if (open) {
        key(run, scenario) {
            val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
            LiteModalBottomSheet(
                onDismissRequest = { open = false },
                sheetState = sheetState
            ) {
                SessionModelPicker(
                    task = samplePickerTask,
                    favorites = favorites,
                    connected = true,
                    busy = false,
                    load = { state.load() },
                    onConfirm = { choice, effort ->
                        val level = effortName(effort).ifBlank { "—" }
                        lastSelection = "已确认：${choice.label} · $level（仅内存，不发送请求）"
                        open = false
                    },
                    errorText = { it.message ?: "离线样例读取失败" }
                )
            }
        }
    }
}

private fun pickerOption(
    providerId: String,
    providerName: String,
    agent: String,
    model: String,
    label: String,
    efforts: List<String> = emptyList(),
    defaultEffort: String = efforts.firstOrNull().orEmpty(),
    current: Boolean = false,
    pending: Boolean = false,
    pendingEffort: String? = null,
    unavailable: String? = null
) = ModelOption(
    model = model, label = label, efforts = efforts, defaultEffort = defaultEffort,
    pending = pending, pendingEffort = pendingEffort,
    providerId = providerId, providerName = providerName, current = current,
    agent = agent, unavailable = unavailable
)

private fun shortOptions(): List<ModelOption> = listOf(
    pickerOption("provider-a", "离线一号", "codex", "gpt-current", "GPT 当前模型",
        listOf("minimal", "low", "medium", "high", "xhigh", "max"), "medium", current = true),
    pickerOption("provider-a", "离线一号", "pi", "gpt-current", "GPT 当前模型", listOf("low", "high"), "low"),
    pickerOption("provider-a", "离线一号", "codex", "gpt-pending", "GPT 待生效模型",
        listOf("low", "medium", "high"), "low", pending = true, pendingEffort = "high"),
    pickerOption("provider-a", "离线一号", "codex", "gpt-fast", "GPT 快速模型",
        listOf("low", "high"), "low"),
    pickerOption("provider-a", "离线一号", "codex", "gpt-unavailable", "GPT 不可用模型",
        unavailable = "离线样例：额度已用尽，暂时不可用")
)

private fun longOptions(): List<ModelOption> = buildList {
    add(pickerOption("provider-a", "离线一号", "codex", "gpt-current", "GPT 当前模型",
        listOf("low", "medium", "high"), "medium", current = true))
    add(pickerOption("provider-b", "离线二号", "pi", "pi-fast", "Pi 快速模型"))
    repeat(22) { index ->
        val n = index + 1
        add(pickerOption("provider-a", "离线一号", "codex", "gpt-$n", "GPT 长列表模型 %02d".format(n),
            if (n % 3 == 0) emptyList() else listOf("low", "medium", "high"), "low"))
    }
    repeat(8) { index ->
        val n = index + 1
        add(pickerOption("provider-b", "离线二号", "codex", "codex-b-$n", "Codex 备用模型 %02d".format(n),
            listOf("low", "high"), "low"))
    }
}

private fun multiOptions(): List<ModelOption> = listOf(
    pickerOption("provider-a", "离线一号", "codex", "gpt-current", "GPT 当前模型",
        listOf("low", "medium", "high"), "medium", current = true),
    pickerOption("provider-a", "离线一号", "codex", "shared-a", "共享名称"),
    pickerOption("provider-a", "离线一号", "pi", "shared-a-pi", "共享名称"),
    pickerOption("provider-b", "离线二号", "claude-code", "claude-pending", "Claude 待生效",
        listOf("low", "medium", "high"), "low", pending = true, pendingEffort = "high"),
    pickerOption("provider-b", "离线二号", "codex", "shared-b", "共享名称"),
    pickerOption("provider-b", "离线二号", "pi", "pi-model", "Pi 模型"),
    pickerOption("acp-plugin:offline:demo", "离线插件", "acp", "plugin-model", "插件模型"),
    pickerOption("provider-d", "离线四号", "codex", "gpt-unavailable", "GPT 不可用模型",
        unavailable = "离线样例：当前账号未连接此供应商")
)

private fun noEffortOptions(): List<ModelOption> = listOf(
    pickerOption("provider-a", "离线一号", "codex", "gpt-current", "GPT 当前模型（无思考档位）",
        current = true),
    pickerOption("provider-a", "离线一号", "codex", "gpt-next", "GPT 无档位模型"),
    pickerOption("provider-b", "离线二号", "pi", "pi-bare", "Pi 无档位模型")
)

private fun multilineOptions(): List<ModelOption> = listOf(
    pickerOption("provider-a", "离线一号超长来源名称用于观察换行与截断", "codex", "gpt-current",
        "当前模型：面向复杂多目录代码仓库的离线长名称模型（多行选项第一行和第二行）",
        listOf("minimal", "low", "medium", "high", "xhigh", "max", "ultra", "persistent"), "medium",
        current = true),
    pickerOption("provider-a", "离线一号超长来源名称用于观察换行与截断", "codex", "gpt-long",
        "另一个非常长的模型显示名称会占据两行并且右侧仍然保持当前或待生效短标识可见",
        listOf("low", "medium", "high"), "low"),
    pickerOption("provider-a", "离线一号超长来源名称用于观察换行与截断", "codex", "gpt-broken",
        "离线不可用长名称模型", unavailable = "离线不可用原因：该模型需要电脑端更新到更新的版本后才能使用，并检查网络连接"),
    pickerOption("provider-b", "另一家同样很长的离线服务商名称", "pi", "pi-long",
        "共享名称", listOf("low", "high"), "low"),
    pickerOption("provider-c", "另一家同样很长的离线服务商名称", "pi", "pi-long-2", "共享名称")
)

private fun pickerOptions(scenario: PickerScenario): List<ModelOption> = when (scenario) {
    PickerScenario.SHORT, PickerScenario.LOADING, PickerScenario.ERROR -> shortOptions()
    PickerScenario.LONG -> longOptions()
    PickerScenario.MULTI -> multiOptions()
    PickerScenario.NO_EFFORT -> noEffortOptions()
    PickerScenario.MULTILINE -> multilineOptions()
}

private fun memoryFavorites(): ModelFavorites {
    var next = 0
    val contents = mutableListOf<SavedModel>()
    return ModelFavorites { edit ->
        if (edit != null) {
            if (edit.remove != null) contents.remove(edit.remove)
            else contents.add(SavedModel((next++).toString(), edit.config))
        }
        contents.toList()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SampleBuddyModelProvider(content: @Composable () -> Unit) {
    var selected by remember { mutableStateOf(shortOptions().first()) }
    var effort by remember { mutableStateOf("medium") }
    var open by remember { mutableStateOf(false) }
    val favorites = remember { memoryFavorites() }
    val label = selected.label + " · " + effortName(effort)
    CompositionLocalProvider(LocalBuddyModelControl provides BuddyModelControl(label) { open = true }, content = content)
    if (open) {
        val options = remember(selected) { shortOptions().map {
            it.copy(current = it.model == selected.model && it.agent == selected.agent, pending = false)
        } }
        LiteModalBottomSheet(onDismissRequest = { open = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            UnifiedModelPicker(options, effort, false, favorites, { option, value ->
                selected = option
                effort = value
                open = false
            })
        }
    }
}
