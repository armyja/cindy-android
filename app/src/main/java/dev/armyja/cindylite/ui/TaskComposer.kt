package dev.armyja.cindylite.ui

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.tasks.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private enum class Menu { ADD, PROMPTS, MODEL, EDIT }
private val prompts = listOf(
    "总结进度" to "请总结目前的进度、尚未解决的问题和下一步计划。",
    "审查改动" to "请审查当前改动，按影响列出具体问题和对应位置。",
    "解释报错" to "请解释下面的报错，给出排查步骤。\n",
    "补充测试" to "请为这次改动补充回归测试并运行，报告结果。"
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TaskComposer(
    vm: LiteModel?, task: Task, draft: String, connected: Boolean, sending: Boolean,
    onDraft: (String) -> Unit, submit: () -> Unit, stop: () -> Unit
) {
    var menu by remember { mutableStateOf<Menu?>(null) }
    var focus by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val files = vm?.attachments.orEmpty()
    val remaining = TaskAttachment.MAX_BYTES - files.sumOf { it.bytes.size }
    val attach = rememberAttachmentPicker(remaining,
        { file -> if (vm?.selected?.id == task.id) vm.addAttachment(file) },
        { Toast.makeText(ctx, it, Toast.LENGTH_SHORT).show() })
    val voice = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val words = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (result.resultCode == Activity.RESULT_OK && !words.isNullOrBlank() && vm?.selected?.id == task.id) {
            onDraft(draft + words)
        }
    }
    val dictation = remember { Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM) }
    val voiceAvailable = remember(ctx) { dictation.resolveActivity(ctx.packageManager) != null }
    val sendable = connected && !sending && (draft.isNotBlank() || files.isNotEmpty())
    val border by animateColorAsState(if (focus) colors.primary.copy(alpha = .62f) else colors.outlineVariant,
        if (LocalMotion.current) tween(130) else snap(), label = "输入框")
    Surface(modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
        shape = RoundedCornerShape(23.dp), color = colors.surfaceContainerHigh, border = BorderStroke(1.dp, border)) {
        Column(Modifier.padding(horizontal = 5.dp)) {
            if (files.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()).padding(start = 7.dp, top = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (file in files) InputChip(selected = true, onClick = { vm?.removeAttachment(file) },
                    enabled = !sending, label = { Text(file.name, Modifier.widthIn(max = 135.dp), maxLines = 1,
                        overflow = TextOverflow.Ellipsis) },
                    leadingIcon = { Icon(if (file.mime.startsWith("image/")) Icons.Rounded.Image else Icons.Rounded.AttachFile,
                        null, Modifier.size(16.dp)) },
                    trailingIcon = { Icon(Icons.Rounded.Close, "移除附件", Modifier.size(16.dp)) })
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
                val style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 21.sp,
                    letterSpacing = 0.sp, color = colors.onSurface)
                BasicTextField(draft, onDraft, Modifier.weight(1f).onFocusChanged { focus = it.isFocused },
                    textStyle = style, maxLines = 5, cursorBrush = SolidColor(colors.primary),
                    decorationBox = { field ->
                        Box(Modifier.fillMaxWidth().padding(start = 12.dp, top = 11.dp, end = 8.dp, bottom = 5.dp)) {
                            if (draft.isEmpty()) Text(if (task.running) "追加消息…" else "给任务发消息…",
                                style = style, color = colors.onSurfaceVariant)
                            field()
                        }
                    })
                if (draft.length > 72 || '\n' in draft) IconButton({ menu = Menu.EDIT }) {
                    Icon(Icons.Rounded.OpenInFull, "展开输入框", Modifier.size(18.dp))
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton({ menu = Menu.ADD }) { Icon(Icons.Rounded.Add, "更多操作", Modifier.size(23.dp)) }
                Row(Modifier.weight(1f).wrapContentWidth(Alignment.Start).clip(CircleShape)
                    .clickable(enabled = vm != null && connected && !sending) { menu = Menu.MODEL }
                    .background(colors.background.copy(alpha = .68f))
                    .padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(listOfNotNull(task.model.ifBlank { task.agent }, task.effort?.let(::effortName))
                        .joinToString(" · "), Modifier.weight(1f, fill = false), fontSize = 12.sp, lineHeight = 16.sp,
                        fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (vm != null) Icon(Icons.Rounded.ExpandMore, "模型与思考强度", Modifier.size(16.dp))
                }
                if (task.running) IconButton(stop, enabled = connected && !sending) {
                    Icon(Icons.Rounded.StopCircle, "停止执行", tint = colors.error)
                } else if (voiceAvailable) IconButton({ runCatching { voice.launch(dictation) }
                    .onFailure { Toast.makeText(ctx, "语音输入不可用", Toast.LENGTH_SHORT).show() } }) {
                    Icon(Icons.Rounded.MicNone, "语音输入", Modifier.size(22.dp))
                } else IconButton({ menu = Menu.PROMPTS }) {
                    Icon(Icons.Rounded.AutoAwesome, "常用提示", Modifier.size(19.dp))
                }
                FilledIconButton(submit, enabled = sendable, modifier = Modifier.size(40.dp),
                    colors = IconButtonDefaults.filledIconButtonColors(
                        disabledContainerColor = colors.primary.copy(alpha = .20f),
                        disabledContentColor = colors.primary)) {
                    if (sending) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    else Icon(Icons.Rounded.ArrowUpward, "发送消息", Modifier.size(21.dp))
                }
            }
        }
    }
    if (menu == Menu.EDIT) {
        AlertDialog(onDismissRequest = { menu = null }, title = { Text("编辑消息") },
            text = { OutlinedTextField(draft, onDraft, Modifier.fillMaxWidth(), minLines = 7, maxLines = 16) },
            confirmButton = { TextButton({ menu = null }) { Text("完成") } })
    } else if (menu != null) ModalBottomSheet(onDismissRequest = { menu = null },
        containerColor = colors.surface, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        when (menu) {
            Menu.ADD -> {
                val canAttach = vm?.encrypted == true && remaining > 0 && files.size < TaskAttachment.MAX_COUNT && !sending
                if (canAttach) {
                    Command(Icons.Rounded.Image, "选择图片") { menu = null; attach(true) }
                    Command(Icons.Rounded.AttachFile, "添加文件") { menu = null; attach(false) }
                }
                Command(Icons.Rounded.AutoAwesome, "常用提示") { menu = Menu.PROMPTS }
                Command(Icons.Rounded.Code, "插入代码块") {
                    onDraft(draft + (if (draft.isBlank()) "" else "\n") + "```\n\n```")
                    menu = null
                }
                Command(Icons.Rounded.OpenInFull, "展开输入框") { menu = Menu.EDIT }
                if (vm != null) Text(when {
                    !vm.encrypted -> "当前连接不支持传输附件"
                    !canAttach -> "已达到附件上限或正在发送"
                    else -> "最多 ${TaskAttachment.MAX_COUNT} 个附件，合计 ${TaskAttachment.MAX_BYTES / 1048576} MiB。发送时上传到当前电脑。"
                }, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
            }
            Menu.PROMPTS -> for ((title, body) in prompts) Command(Icons.Rounded.AutoAwesome, title) {
                onDraft(if (draft.isBlank()) body else draft + "\n" + body)
                menu = null
            }
            Menu.MODEL -> if (vm != null) ModelPicker(vm, task) { menu = null }
            else -> Unit
        }
        Spacer(Modifier.height(14.dp))
    }
}

@Composable
private fun Command(icon: ImageVector, label: String, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = action).heightIn(min = 48.dp).padding(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(21.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

private fun effortName(value: String) = when (value) {
    "minimal" -> "极低"
    "low" -> "低"
    "medium" -> "中"
    "high" -> "高"
    "xhigh" -> "极高"
    "max" -> "最高"
    else -> value
}

@Composable
private fun ModelPicker(vm: LiteModel, task: Task, dismiss: () -> Unit) {
    var options by remember { mutableStateOf(emptyList<ModelOption>()) }
    var error by remember { mutableStateOf<String?>(null) }
    var choice by remember { mutableStateOf<ModelOption?>(null) }
    var effort by remember { mutableStateOf("") }
    LaunchedEffect(task.id) {
        try {
            options = vm.models()
            choice = options.firstOrNull { it.model == task.model }
            val selected = choice
            effort = task.effort?.takeIf { selected?.efforts?.contains(it) == true } ?: selected?.defaultEffort.orEmpty()
            if (options.isEmpty()) error = "这台电脑没有返回可切换的模型"
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            error = "无法读取当前服务商的可用模型"
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp)) {
        Text("模型与思考强度", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge)
        Text(task.agent + " · " + task.model, Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        when {
            task.running -> Text("任务运行中，结束后可以切换模型。")
            error != null -> Text(error.orEmpty())
            options.isEmpty() -> Text("正在读取电脑上的模型…", style = MaterialTheme.typography.bodySmall)
            else -> {
                LazyColumn(Modifier.heightIn(max = 290.dp)) {
                    items(options, key = { it.model }) { option ->
                        Row(Modifier.fillMaxWidth().clickable {
                            choice = option
                            effort = option.defaultEffort
                        }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(option.label, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (choice == option) Icon(Icons.Rounded.Check, "已选择", tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
                val current = choice
                if (current != null && current.efforts.isNotEmpty()) {
                    HorizontalDivider()
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        current.efforts.forEach { e -> FilterChip(effort == e, { effort = e }, { Text(effortName(e)) }) }
                    }
                }
                Button(onClick = { current?.let { vm.selectModel(it, effort) }; dismiss() },
                    enabled = current != null && (current.model != task.model || effort != task.effort.orEmpty()),
                    modifier = Modifier.fillMaxWidth()) { Text("应用到当前任务") }
            }
        }
    }
}
