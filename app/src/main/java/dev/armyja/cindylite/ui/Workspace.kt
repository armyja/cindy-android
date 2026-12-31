package dev.armyja.cindylite.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.LiteModel

private val colors @Composable get() = MaterialTheme.colorScheme
private val type @Composable get() = MaterialTheme.typography

@Composable
fun Issue(text: String, retry: () -> Unit) {
    Surface(color = colors.errorContainer, shape = RoundedCornerShape(14.dp),
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, Modifier.weight(1f).padding(vertical = 10.dp), style = type.bodySmall)
            TextButton(onClick = retry) { Text("重试", color = colors.onErrorContainer) }
        }
    }
}

@Composable
private fun Header(title: String, detail: String, back: (() -> Unit)? = null,
                   actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(start = if (back == null) 22.dp else 6.dp,
        end = 8.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (back != null) IconButton(onClick = back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回") }
        Column(Modifier.weight(1f)) {
            Text(title, style = type.titleLarge, fontWeight = FontWeight.Bold, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            Text(detail, style = type.bodySmall, color = colors.onSurfaceVariant, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
        }
        actions()
    }
}

private val engines = mapOf("codex" to "Codex", "claude-code" to "Claude Code", "pi" to "Pi")
@Composable
fun CreateTask(vm: LiteModel) {
    var dir by rememberSaveable { mutableStateOf("") }
    var text by rememberSaveable { mutableStateOf("") }
    var agent by rememberSaveable { mutableStateOf(vm.tasks.firstOrNull { it.agent in engines }?.agent ?: "codex") }
    var picker by remember { mutableStateOf(false) }
    Header("新建任务", vm.computer?.name.orEmpty(), vm::back)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("使用电脑端的模型配置", style = type.titleMedium, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            engines.forEach { (key, label) ->
                FilterChip(selected = agent == key, onClick = { agent = key }, label = { Text(label) })
            }
        }
        OutlinedTextField(dir, { dir = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("电脑上的工作目录（可选）") },
            placeholder = { Text("留空以创建普通对话") },
            shape = RoundedCornerShape(16.dp),
            trailingIcon = {
                IconButton(onClick = { picker = true }, enabled = vm.projects.isNotEmpty()) {
                    Icon(Icons.Rounded.FolderOpen, "选择最近项目")
                }
            })
        OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), minLines = 4, maxLines = 12,
            label = { Text("任务内容") }, placeholder = { Text("描述你想让电脑完成的工作…") },
            shape = RoundedCornerShape(16.dp))
        Text("新任务使用自动权限模式。若电脑请求审批，请在官方客户端处理。", style = type.bodySmall,
            color = colors.onSurfaceVariant)
        Button(onClick = { vm.create(text, dir, agent) }, shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth().height(48.dp),
            enabled = text.isNotBlank() && vm.connected && !vm.sending) {
            Text(if (vm.sending) "正在创建…" else "开始任务")
        }
    }
    if (picker) RecentProjectSheet(vm.projects, dir, { picker = false }) {
        dir = it
        picker = false
    }
}
