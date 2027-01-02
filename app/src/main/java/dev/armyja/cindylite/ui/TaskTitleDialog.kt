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
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.trCount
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

@OptIn(ExperimentalLayoutApi::class)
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
        LiteAlertDialog(
            onDismissRequest = { if (action != TitleAction.SAVE) close() },
            containerColor = colors.surface,
            title = { Text(tr(R.string.chat_edit_title)) },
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
                        placeholder = { Text(tr(R.string.chat_title_prompt)) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { runRequest(TitleAction.SAVE) })
                    )
                    LaunchedEffect(focus) { focus.requestFocus() }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = { runRequest(TitleAction.GENERATE) }, modifier = Modifier.weight(1f, fill = false),
                            enabled = action == null && conflict == null) {
                            if (generating) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            else Icon(Icons.Rounded.AutoAwesome, null, Modifier.size(17.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (generating) tr(R.string.chat_title_generating) else tr(R.string.chat_title_generate))
                        }
                        Text("${draft.text.length}/$TASK_TITLE_LIMIT", Modifier.padding(start = 6.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (invalid) colors.error else colors.onSurfaceVariant)
                    }
                    val changed = conflict
                    if (changed != null) {
                        Text(tr(R.string.chat_title_conflict, changed), color = colors.error,
                            maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                        FlowRow {
                            TextButton(onClick = {
                                original = original.copy(title = changed)
                                draft = selectedTitle(changed)
                                conflict = null
                                focus.requestFocus()
                            }) { Text(tr(R.string.chat_title_load)) }
                            TextButton(onClick = {
                                original = original.copy(title = changed)
                                conflict = null
                                focus.requestFocus()
                            }) { Text(tr(R.string.chat_title_keep)) }
                        }
                    } else {
                        val error = problem ?: if (invalid) trCount(R.plurals.chat_title_invalid, TASK_TITLE_LIMIT) else null
                        Text(error ?: tr(R.string.chat_title_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (error == null) colors.onSurfaceVariant else colors.error)
                    }
                }
            },
            dismissButton = { TextButton(onClick = { close() }, enabled = !saving) { Text(tr(R.string.chat_cancel)) } },
            confirmButton = {
                Button(onClick = { runRequest(TitleAction.SAVE) }, enabled = canSave) {
                    if (saving) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(if (saving) tr(R.string.chat_title_saving) else tr(R.string.chat_title_save))
                }
            }
        )
    }
}

private fun titleError(error: Exception, action: TitleAction): String {
    if (error is TaskTitleIssue) return error.message ?: tr(R.string.chat_title_refresh)
    if (error is LoginRequired) return tr(R.string.chat_title_login)
    val generating = action == TitleAction.GENERATE
    return when ((error as? LinkError)?.code) {
        "CHANNEL_NOT_ALLOWED", "VERSION_MISMATCH", "UNSUPPORTED_CAPABILITY" ->
            if (generating) tr(R.string.chat_title_ai_unsupported) else tr(R.string.chat_title_unsupported)
        "DEVICE_OFFLINE", "LINK_NOT_OPEN", "NOT_CONNECTED" -> tr(R.string.chat_title_disconnected)
        "NOT_FOUND" -> tr(R.string.chat_title_missing)
        "PERMISSION_DENIED", "ACCESS_REVOKED", "REMOTE_DISABLED" -> tr(R.string.chat_title_denied)
        else -> if (generating) tr(R.string.chat_title_ai_error)
            else tr(R.string.chat_title_unconfirmed)
    }
}
