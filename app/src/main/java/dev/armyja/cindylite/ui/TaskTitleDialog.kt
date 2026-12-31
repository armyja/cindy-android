package dev.armyja.cindylite.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.LoginRequired
import dev.armyja.cindylite.tasks.TASK_TITLE_LIMIT
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.TaskRpc
import dev.armyja.cindylite.tasks.TaskTitleConflict
import dev.armyja.cindylite.tasks.TaskTitleIssue
import dev.armyja.cindylite.tasks.isTaskTitle
import dev.armyja.cindylite.tasks.renameTask
import dev.armyja.cindylite.tasks.suggestTaskTitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private enum class TitleAction { GENERATE, SAVE }

private fun selectedTitle(text: String) = TextFieldValue(text, selection = TextRange(0, text.length))

@Composable
internal fun TaskTitleDialog(task: Task, rpc: TaskRpc, onSaved: (String) -> Unit, dismiss: () -> Unit) {
    key(task.id, rpc) {
        // A refresh may replace the Task during editing. Keep the original title as the write guard.
        var original by remember { mutableStateOf(task) }
        var draft by remember { mutableStateOf(selectedTitle(task.title)) }
        var action by remember { mutableStateOf<TitleAction?>(null) }
        var problem by remember { mutableStateOf<String?>(null) }
        var conflict by remember { mutableStateOf<String?>(null) }
        val scope = rememberCoroutineScope()
        val focus = remember { FocusRequester() }
        val saved by rememberUpdatedState(onSaved)
        val close by rememberUpdatedState(dismiss)
        val colors = MaterialTheme.colorScheme
        val invalid = draft.text.isNotEmpty() && !draft.text.isTaskTitle()
        val canSave = draft.text.isTaskTitle() && draft.text.trim() != original.title &&
            action == null && conflict == null

        fun runRequest(request: TitleAction) {
            if (action != null || conflict != null || request == TitleAction.SAVE && !canSave) return
            action = request
            problem = null
            val text = draft.text
            scope.launch {
                val title = try {
                    when (request) {
                        TitleAction.GENERATE -> rpc.suggestTaskTitle(original)
                        TitleAction.SAVE -> rpc.renameTask(original, text)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: TaskTitleConflict) {
                    conflict = e.current
                    return@launch
                } catch (e: Exception) {
                    problem = titleError(e, request)
                    return@launch
                } finally {
                    action = null
                }
                ensureActive()
                if (request == TitleAction.GENERATE) {
                    draft = selectedTitle(title)
                    focus.requestFocus()
                } else {
                    saved(title)
                    close()
                }
            }
        }
        val saving = action == TitleAction.SAVE
        val generating = action == TitleAction.GENERATE
        AlertDialog(
            onDismissRequest = { if (action != TitleAction.SAVE) close() },
            containerColor = colors.surface,
            title = { Text("修改任务标题") },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { value ->
                            if (action == null) {
                                draft = value
                                problem = null
                            }
                        },
                        modifier = Modifier.fillMaxWidth().focusRequester(focus),
                        singleLine = true,
                        readOnly = action != null,
                        isError = invalid,
                        placeholder = { Text("输入任务标题") },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { runRequest(TitleAction.SAVE) })
                    )
                    LaunchedEffect(focus) { focus.requestFocus() }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { runRequest(TitleAction.GENERATE) },
                            enabled = action == null && conflict == null) {
                            if (generating) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            else Icon(Icons.Rounded.AutoAwesome, null, Modifier.size(17.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (generating) "正在生成…" else "AI 生成")
                        }
                        Spacer(Modifier.weight(1f))
                        Text("${draft.text.length}/$TASK_TITLE_LIMIT", style = MaterialTheme.typography.labelMedium,
                            color = if (invalid) colors.error else colors.onSurfaceVariant)
                    }
                    val changed = conflict
                    if (changed != null) {
                        Text("其他设备已改名为「$changed」", color = colors.error,
                            maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                        Row {
                            TextButton(onClick = {
                                original = original.copy(title = changed)
                                draft = selectedTitle(changed)
                                conflict = null
                                focus.requestFocus()
                            }) { Text("载入新标题") }
                            TextButton(onClick = {
                                original = original.copy(title = changed)
                                conflict = null
                                focus.requestFocus()
                            }) { Text("保留草稿") }
                        }
                    } else {
                        val error = problem ?: if (invalid) "请输入不超过 $TASK_TITLE_LIMIT 个字符的单行标题" else null
                        Text(error ?: "电脑会根据任务对话生成建议，保存后生效。",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (error == null) colors.onSurfaceVariant else colors.error)
                    }
                }
            },
            dismissButton = { TextButton(onClick = { close() }, enabled = !saving) { Text("取消") } },
            confirmButton = {
                Button(onClick = { runRequest(TitleAction.SAVE) }, enabled = canSave) {
                    if (saving) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(if (saving) "保存中…" else "保存")
                }
            }
        )
    }
}

private fun titleError(error: Exception, action: TitleAction): String {
    if (error is TaskTitleIssue) return error.message ?: "请刷新任务后重试"
    if (error is LoginRequired) return "登录已过期，请重新登录"
    val generating = action == TitleAction.GENERATE
    return when ((error as? LinkError)?.code) {
        "CHANNEL_NOT_ALLOWED", "VERSION_MISMATCH", "UNSUPPORTED_CAPABILITY" ->
            if (generating) "电脑端暂不支持生成标题，可手动编辑" else "电脑端暂不支持改名"
        "DEVICE_OFFLINE", "LINK_NOT_OPEN", "NOT_CONNECTED" -> "电脑已断开，请重新连接"
        "NOT_FOUND" -> "找不到当前任务，请刷新"
        "PERMISSION_DENIED", "ACCESS_REVOKED", "REMOTE_DISABLED" -> "当前连接没有这项操作的权限"
        else -> if (generating) "生成失败，请检查电脑端的辅助模型或手动编辑"
            else "未能确认保存结果，请刷新任务查看"
    }
}
