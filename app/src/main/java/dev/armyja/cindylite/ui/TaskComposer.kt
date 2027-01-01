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
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.*
import dev.armyja.cindylite.tr
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private enum class Menu { ADD, PLUGINS, MODEL }

internal fun composerModelLabel(model: String, effort: String?) =
    listOfNotNull(model, effort?.takeIf { it.isNotBlank() }?.let(::effortName)).joinToString(" · ")

@Composable
internal fun ModelComposer(
    draft: String, connected: Boolean, sending: Boolean, running: Boolean, placeholder: String,
    model: String, showModels: (() -> Unit)?, files: List<TaskAttachment>, remove: (TaskAttachment) -> Unit,
    voiceTarget: () -> Boolean, onDraft: (String) -> Unit, submit: () -> Unit, stop: () -> Unit,
    providerId: String? = null, editable: Boolean = true, mentions: BuddyInput? = null,
    sendLabel: String = tr(R.string.chat_send), stopLabel: String = tr(R.string.chat_stop), busyLabel: String? = null,
    add: @Composable () -> Unit
) {
    var focus by remember { mutableStateOf(false) }
    val editor = rememberComposerEditor(draft, mentions)
    val provider = remember(providerId) { providerId?.let { providerIconInfo(it, "").takeIf { info -> info.kind != null } } }
    if (focus && editable && connected && !sending && mentions != null) BuddySuggestions(editor, mentions)
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val voice = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val words = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (result.resultCode == Activity.RESULT_OK && !words.isNullOrBlank() && voiceTarget()) {
            val next = draft + words
            editor.edit(TextFieldValue(next, TextRange(next.length)), mentions, onDraft)
        }
    }
    val dictation = remember { Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM) }
    val voiceAvailable = remember(ctx) { dictation.resolveActivity(ctx.packageManager) != null }
    val sendable = editable && connected && !sending && (draft.isNotBlank() || files.isNotEmpty())
    val fieldStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 21.sp,
        letterSpacing = 0.sp, color = colors.onSurface)
    val resizeSpec = rememberComposerResizeSpec(
        lineHeight = fieldStyle.lineHeight,
        verticalPadding = 16.dp,
        minimumRowHeight = 40.dp
    )
    var resizeReset by remember { mutableIntStateOf(0) }
    var toolbarHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val toolbarHeight = if (toolbarHeightPx > 0) with(density) { toolbarHeightPx.toDp() } else 48.dp
    val border by animateColorAsState(if (focus) colors.primary.copy(alpha = .62f) else colors.outlineVariant,
        if (LocalMotion.current) tween(130) else snap(), label = "Composer")
    Surface(modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
        shape = RoundedCornerShape(23.dp), color = colors.surfaceContainerHigh, border = BorderStroke(1.dp, border)) {
        Column(Modifier.padding(horizontal = 5.dp)) {
            if (files.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()).padding(start = 7.dp, top = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (file in files) if (file.isImagePreview()) {
                    AttachmentPreview(file, if (sending) null else ({ remove(file) }))
                } else InputChip(selected = true, onClick = { remove(file) },
                    enabled = !sending, label = { Text(file.name, Modifier.widthIn(max = 135.dp), maxLines = 1,
                        overflow = TextOverflow.Ellipsis) },
                    leadingIcon = { Icon(if (file.mime.startsWith("image/")) Icons.Rounded.Image else Icons.Rounded.AttachFile,
                        null, Modifier.size(16.dp)) },
                    trailingIcon = { Icon(Icons.Rounded.Close, tr(R.string.chat_remove_attachment), Modifier.size(16.dp)) })
            }
            ResizableComposerInput(
                spec = resizeSpec,
                draft = draft,
                sending = sending,
                resetTick = resizeReset,
                fixedChromeHeight = toolbarHeight,
                modifier = Modifier.fillMaxWidth()
            ) { field ->
                Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
                    BasicTextField(editor.value, { editor.edit(it, mentions, onDraft) },
                        Modifier.weight(1f).then(field.modifier).onFocusChanged { focus = it.isFocused }, enabled = editable,
                        visualTransformation = editor.transformation(colors.primary),
                        textStyle = fieldStyle, maxLines = field.maxLines, cursorBrush = SolidColor(colors.primary),
                        decorationBox = { fieldContent ->
                            Box(Modifier.fillMaxWidth().padding(start = 12.dp, top = 11.dp, end = 8.dp, bottom = 5.dp)) {
                                if (draft.isEmpty()) Text(placeholder,
                                    style = fieldStyle, color = colors.onSurfaceVariant)
                                fieldContent()
                            }
                        })
                }
            }
            Row(Modifier.fillMaxWidth().onSizeChanged { toolbarHeightPx = it.height },
                verticalAlignment = Alignment.CenterVertically) {
                add()
                Row(Modifier.weight(1f).wrapContentWidth(Alignment.Start).clip(CircleShape)
                    .clickable(enabled = showModels != null && !sending) { showModels?.invoke() }
                    .background(colors.background.copy(alpha = .68f))
                    .padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (provider != null) {
                        ProviderIcon(provider, providerId.orEmpty(), Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                    }
                    Text(model, Modifier.weight(1f, fill = false), fontSize = 12.sp, lineHeight = 16.sp,
                        fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (showModels != null) Icon(Icons.Rounded.ExpandMore, tr(R.string.chat_model_settings), Modifier.size(16.dp))
                }
                if (running) IconButton(stop, enabled = connected && !sending) {
                    Icon(Icons.Rounded.StopCircle, stopLabel, tint = colors.error)
                } else if (voiceAvailable) IconButton({ runCatching { voice.launch(dictation) }
                    .onFailure { Toast.makeText(ctx, tr(R.string.chat_voice_unavailable), Toast.LENGTH_SHORT).show() } },
                    enabled = editable && !sending) {
                    Icon(Icons.Rounded.MicNone, tr(R.string.chat_voice_input), Modifier.size(22.dp))
                }
                FilledIconButton(onClick = {
                    resizeReset++
                    submit()
                }, enabled = sendable, modifier = Modifier.size(40.dp),
                    colors = sendButtonColors()) {
                    if (sending) CircularProgressIndicator(Modifier.size(16.dp).semantics {
                        if (busyLabel != null) contentDescription = busyLabel
                    }, strokeWidth = 2.dp)
                    else Icon(Icons.Rounded.ArrowUpward, sendLabel, Modifier.size(21.dp))
                }
            }
        }
    }
}

@Composable
internal fun BuddyComposer(group: Conversations, connected: Boolean, sending: Boolean, submit: () -> Unit) {
    val actor = group.target?.actor ?: return
    val control = LocalBuddyModelControl.current
    key(actor.id, actor.homeDeviceId) {
        GroupComposerContext(group)
        ModelComposer(group.draft, connected, sending, running = false, placeholder = tr(R.string.chat_prompt),
            model = control?.label ?: tr(R.string.task_info_model), showModels = control?.open, providerId = control?.providerId,
            files = listOfNotNull(group.image), remove = { if (group.image === it) group.image = null },
            voiceTarget = { group.target?.actor == actor && !group.readOnly },
            onDraft = { group.draft = it }, submit = submit, stop = {}) {
            GroupMediaPicker(group)
        }
    }
}

@Composable
internal fun AttachmentCommands(attach: (Boolean) -> Unit, camera: () -> Unit, dismiss: () -> Unit) {
    Command(Icons.Rounded.Image, tr(R.string.chat_photos_videos)) { dismiss(); attach(true) }
    Command(Icons.Rounded.PhotoCamera, tr(R.string.chat_camera)) { dismiss(); camera() }
    Command(Icons.Rounded.Folder, tr(R.string.chat_files)) { dismiss(); attach(false) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TaskComposer(
    vm: LiteModel?, task: Task, draft: String, connected: Boolean, sending: Boolean,
    onDraft: (String) -> Unit, submit: () -> Unit, stop: () -> Unit
) {
    var menu by remember { mutableStateOf<Menu?>(null) }
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val files = vm?.attachments.orEmpty()
    val remaining = TaskAttachment.MAX_BYTES - files.sumOf { it.bytes.size }
    val picked: (TaskAttachment) -> Unit = { if (vm?.selected?.id == task.id) vm.addAttachment(it) }
    val report: (String) -> Unit = { Toast.makeText(ctx, it, Toast.LENGTH_SHORT).show() }
    val attach = rememberAttachmentPicker(remaining, picked, report, allowVideo = true)
    val camera = rememberTaskCamera(remaining, picked, report)
    val rpc = vm?.sessionRpc
    val modes = remember(rpc) { rpc?.let(::TaskModes) }
    val label = composerModelLabel(task.model.ifBlank { task.agent }, task.effort)
    val mentions = vm?.let {
        BuddyInput(task.id to rpc, it.taskReferences(task.id), { it.mentionBuddies(requireNotNull(rpc), task.id) }) { text, tags ->
            it.editTaskInput(task.id, text, tags)
        }
    }
    ModelComposer(draft, connected, sending, task.running,
        tr(if (task.running) R.string.chat_follow_up else R.string.chat_task_prompt), label,
        showModels = if (vm != null && connected) ({ menu = Menu.MODEL }) else null,
        files = files, remove = { vm?.removeAttachment(it) }, voiceTarget = { vm?.selected?.id == task.id },
        onDraft = onDraft, submit = submit, stop = stop, providerId = task.providerId, mentions = mentions) {
        IconButton({ menu = Menu.ADD }) { Icon(Icons.Rounded.Add, tr(R.string.chat_more_actions), Modifier.size(23.dp)) }
    }
    if (menu != null) LiteModalBottomSheet(onDismissRequest = { menu = null },
        containerColor = colors.surface, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        when (menu) {
            Menu.ADD -> Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(tr(R.string.chat_context), Modifier.padding(horizontal = 20.dp),
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                val canAttach = vm?.encrypted == true && remaining > 0 && files.size < TaskAttachment.MAX_COUNT && !sending
                Text(tr(R.string.chat_add), Modifier.padding(start = 20.dp, top = 8.dp, bottom = 2.dp),
                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                if (canAttach) {
                    AttachmentCommands(attach, camera) { menu = null }
                } else {
                    Text(if (vm?.encrypted != true) tr(R.string.chat_files_unsupported) else tr(R.string.chat_files_busy),
                        Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                if (vm != null && modes != null && connected && !sending) {
                    TaskModesMenu(modes, task, { vm.refreshHistory(quiet = true) }) { menu = null }
                    TeamMenu(checkNotNull(rpc), task, vm.computer?.id, vm::readTeamModels, vm::teamFavorites) { vm.refreshHistory(quiet = true) }
                    HorizontalDivider(Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
                    Command(Icons.Rounded.Power, tr(R.string.chat_plugins), next = true) { menu = Menu.PLUGINS }
                }
            }
            Menu.PLUGINS -> if (rpc != null && connected) {
                PluginPicker(rpc, task, { menu = Menu.ADD }) { plugin, roster ->
                    vm.usePlugin(task, plugin, roster)
                    menu = null
                }
            } else Text(tr(R.string.chat_disconnected), Modifier.padding(horizontal = 20.dp))
            Menu.MODEL -> if (vm != null) ModelPicker(vm, task) { menu = null }
            null -> Unit
        }
        if (menu != Menu.MODEL) Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun PluginPicker(
    rpc: TaskRpc, task: Task, back: () -> Unit, pick: (ComposerPlugin, List<ComposerPlugin>) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var plugins by remember(rpc) { mutableStateOf<List<ComposerPlugin>?>(null) }
    var error by remember(rpc) { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(rpc, attempt) {
        error = false
        try {
            plugins = rpc.composerPlugins(task.workingDir)
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            error = true
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.chat_back_to_context)) }
        Text(tr(R.string.chat_plugins), style = MaterialTheme.typography.titleMedium)
    }
    val rows = plugins.orEmpty()
    if (rows.isEmpty()) {
        Text(when {
            error -> tr(R.string.chat_plugin_load_error)
            plugins == null -> tr(R.string.chat_plugin_loading)
            else -> tr(R.string.chat_plugin_empty)
        }, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), color = colors.onSurfaceVariant)
        if (error) TextButton({ attempt++ }, Modifier.padding(horizontal = 12.dp)) { Text(tr(R.string.chat_retry)) }
    } else LazyColumn(Modifier.heightIn(max = 340.dp)) {
        items(rows, key = { it.token }) { plugin ->
            Row(Modifier.fillMaxWidth().clickable { pick(plugin, rows) }
                .heightIn(min = 48.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(plugin.title, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(plugin.token, Modifier.widthIn(max = 160.dp), maxLines = 1,
                    overflow = TextOverflow.Ellipsis, color = colors.primary, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
internal fun Command(icon: ImageVector, label: String, next: Boolean = false, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = action).heightIn(min = 48.dp).padding(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(21.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        if (next) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

internal fun effortName(value: String) = when (value) {
    "minimal" -> tr(R.string.chat_effort_minimal)
    "low" -> tr(R.string.chat_effort_low)
    "medium" -> tr(R.string.chat_effort_medium)
    "high" -> tr(R.string.chat_effort_high)
    "xhigh" -> tr(R.string.chat_effort_xhigh)
    "max" -> tr(R.string.chat_effort_max)
    else -> value
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EffortChips(
    levels: List<String>, selected: String, modifier: Modifier = Modifier, enabled: Boolean = true,
    choose: (String) -> Unit
) {
    key(levels) {
        FlowRow(
            modifier = modifier.fillMaxWidth().heightIn(max = 160.dp).verticalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            levels.forEach { level ->
                FilterChip(selected == level, { choose(level) }, {
                    Text(effortName(level), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }, enabled = enabled)
            }
        }
    }
}

internal fun modelEngine(agent: String) = when (agent) {
    "claude-code" -> "Claude Code"
    "codex" -> "Codex"
    "pi" -> "Pi"
    "acp" -> tr(R.string.chat_plugin)
    else -> agent
}

@Composable
internal fun ModelPicker(vm: LiteModel, task: Task, dismiss: () -> Unit) = key(
    vm.computer?.id, vm.connected, task.id, task.agent, task.providerId, task.model, task.effort
) {
    SessionModelPicker(
        task = task,
        connected = vm.connected,
        busy = vm.sending || vm.readingBuddy,
        load = { vm.models() },
        favorites = vm.sessionRpc?.let { rpc -> ModelFavorites { change ->
            check(vm.connected && !vm.signingOut && vm.sessionRpc === rpc && vm.selected?.id == task.id)
            rpc.modelFavorites(change)
        } },
        onConfirm = { choice, effort ->
            vm.selectModel(choice, effort)
            dismiss()
        }
    )
}
