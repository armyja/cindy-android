package dev.armyja.cindylite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.QuestionAnswer
import dev.armyja.cindylite.tasks.QuestionBatch
import dev.armyja.cindylite.tasks.TaskQuestion
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.trCount

/** Display only a vetted batch of ordinary questions. Collapsing never resolves the request. */
@Composable
internal fun QuestionPrompt(
    request: QuestionBatch, enabled: Boolean, submitting: Boolean,
    onSubmit: (QuestionBatch, Map<String, QuestionAnswer>) -> Unit,
    onBegin: (QuestionBatch) -> Unit = {}, error: String? = null, visible: Boolean = true
) {
    val questions = request.questions
    if (questions.isEmpty()) return
    key(request) {
        // Keep drafts only in this composition, including when the dialog is collapsed.
        val answers = remember { mutableStateMapOf<String, QuestionAnswer>() }
        var index by remember { mutableIntStateOf(0) }
        var shown by remember { mutableStateOf(true) }
        var began by remember { mutableStateOf(false) }
        val page = index
        val question = questions[page]
        val answer = answers[question.key] ?: QuestionAnswer()
        val last = index == questions.lastIndex
        val valid = remember(question, answer) { question.canSubmit(answer) }
        if (visible) QuestionBar(question.question, index + 1, questions.size) { shown = true }
        if (visible && shown) LiteDialog(onDismissRequest = { shown = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            val colors = MaterialTheme.colorScheme
            val focus = LocalFocusManager.current
            Surface(Modifier.safeDrawingPadding().imePadding().padding(horizontal = 14.dp, vertical = 8.dp)
                .widthIn(max = 520.dp).fillMaxWidth(),
                shape = RoundedCornerShape(22.dp), color = colors.surface) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.AutoMirrored.Rounded.HelpOutline, null, Modifier.size(20.dp), tint = colors.primary)
                        Text(tr(R.string.question_title), Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium)
                        if (questions.size > 1) Text(tr(R.string.question_index, index + 1, questions.size),
                            style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                        IconButton(onClick = { shown = false }) {
                            Icon(Icons.Rounded.KeyboardArrowDown, tr(R.string.question_collapse))
                        }
                    }
                    key(question.key) {
                        Column(Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState())
                            .padding(top = 4.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            QuestionBody(question, answer, !submitting, valid) { change ->
                                if (!submitting && change != answer) {
                                    answers[question.key] = change
                                    if (request.nonBlocking && enabled && !began) {
                                        began = true
                                        onBegin(request)
                                    }
                                }
                            }
                        }
                    }
                    if (!submitting && !error.isNullOrBlank()) {
                        Text(error, style = MaterialTheme.typography.bodySmall, color = colors.error,
                            maxLines = 3, overflow = TextOverflow.Ellipsis)
                    } else if (!enabled && !submitting) {
                        Text(tr(R.string.question_unavailable), color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = {
                            focus.clearFocus()
                            if (page == 0) shown = false else index = page - 1
                        }, enabled = !submitting) {
                            Text(tr(if (index == 0) R.string.question_later else R.string.question_previous))
                        }
                        Button(onClick = {
                            focus.clearFocus()
                            if (!last) {
                                index = page + 1
                            } else if (enabled && !submitting) {
                                // No option press, text-field action or IME event can send an answer.
                                val snapshot = questions.associate { it.key to (answers[it.key] ?: QuestionAnswer()) }
                                val missing = questions.indexOfFirst { !it.canSubmit(snapshot.getValue(it.key)) }
                                if (missing >= 0) index = missing else onSubmit(request, snapshot)
                            }
                        }, enabled = valid && !submitting && (!last || enabled)) {
                            Text(tr(when {
                                submitting -> R.string.question_submitting
                                last -> R.string.question_submit
                                else -> R.string.question_next
                            }))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuestionBody(
    item: TaskQuestion, answer: QuestionAnswer, enabled: Boolean, valid: Boolean,
    update: (QuestionAnswer) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val multiple = item.multiSelect
    val mode = when {
        item.options.isEmpty() -> null
        multiple -> tr(R.string.question_multi)
        else -> tr(R.string.question_single)
    }
    val caption = listOfNotNull(item.header?.takeIf { it.isNotBlank() }, mode,
        tr(if (item.required) R.string.question_required else R.string.question_optional)).joinToString(" · ")
    Text(caption, color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
    Text(item.question, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    if (item.options.isNotEmpty()) {
        Column(if (multiple) Modifier else Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (option in item.options) {
                val checked = option.label in answer.selected
                val title = if (option.recommended) tr(R.string.question_recommended, option.label) else option.label
                AnswerOption(title, option.description, checked, multiple, enabled) {
                    val selected = when {
                        checked -> answer.selected - option.label
                        multiple -> answer.selected + option.label
                        else -> setOf(option.label)
                    }
                    update(answer.copy(selected = selected))
                }
            }
        }
    }
    val invalid = !valid && (answer.selected.isNotEmpty() || answer.text.isNotBlank())
    if (item.allowText) {
        OutlinedTextField(answer.text, { update(answer.copy(text = it)) }, Modifier.fillMaxWidth(),
            label = {
                Text(tr(when {
                    answer.selected.isNotEmpty() -> R.string.question_note
                    item.options.isEmpty() -> R.string.question_answer
                    else -> R.string.question_other
                }))
            }, enabled = enabled, minLines = if (item.options.isEmpty()) 3 else 1, maxLines = 5,
            isError = invalid, shape = RoundedCornerShape(12.dp))
    }
    val hint = when {
        item.minLength != null && item.maxLength != null -> trCount(R.plurals.question_length, item.maxLength, item.minLength)
        item.minLength != null -> trCount(R.plurals.question_min, item.minLength)
        item.maxLength != null -> trCount(R.plurals.question_max, item.maxLength)
        invalid -> tr(R.string.question_invalid)
        else -> null
    }
    if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall,
        color = if (invalid) colors.error else colors.onSurfaceVariant)
    if (item.allowText) Text(tr(R.string.question_privacy), style = MaterialTheme.typography.bodySmall,
        color = colors.onSurfaceVariant)
}

@Composable
private fun QuestionBar(text: String, position: Int, count: Int, reopen: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp),
        color = colors.primaryContainer, shape = RoundedCornerShape(14.dp)) {
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = reopen,
            onClickLabel = tr(R.string.question_open)).heightIn(min = 48.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.AutoMirrored.Rounded.HelpOutline, null, Modifier.size(18.dp), tint = colors.primary)
            if (count > 1) Text(tr(R.string.question_index, position, count),
                style = MaterialTheme.typography.labelMedium)
            Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp))
        }
    }
}

@Composable
private fun AnswerOption(
    label: String, description: String?, checked: Boolean, multiple: Boolean,
    enabled: Boolean, select: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    val touch = if (multiple) Modifier.toggleable(checked, enabled, role = Role.Checkbox,
        onValueChange = { select() })
    else Modifier.selectable(checked, enabled, role = Role.RadioButton, onClick = select)
    Row(Modifier.fillMaxWidth().clip(shape)
        .background(if (checked) colors.primaryContainer else colors.surfaceContainerHigh)
        .then(touch).heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (multiple) Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        else RadioButton(selected = checked, onClick = null, enabled = enabled)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                color = if (checked) colors.onPrimaryContainer else colors.onSurface)
            if (!description.isNullOrBlank()) Text(description, style = MaterialTheme.typography.bodySmall,
                color = if (checked) colors.onPrimaryContainer else colors.onSurfaceVariant)
        }
    }
}
