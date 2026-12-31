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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.tasks.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private enum class Menu { ADD, PLUGINS, MODEL }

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
    val picked: (TaskAttachment) -> Unit = { if (vm?.selected?.id == task.id) vm.addAttachment(it) }
    val report: (String) -> Unit = { Toast.makeText(ctx, it, Toast.LENGTH_SHORT).show() }
    val attach = rememberAttachmentPicker(remaining, picked, report, allowVideo = true)
    val camera = rememberTaskCamera(remaining, picked, report)
    val rpc = vm?.sessionRpc
    val modes = remember(rpc) { rpc?.let(::TaskModes) }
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
        if (LocalMotion.current) tween(130) else snap(), label = "Composer")
    Surface(modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
        shape = RoundedCornerShape(23.dp), color = colors.surfaceContainerHigh, border = BorderStroke(1.dp, border)) {
        Column(Modifier.padding(horizontal = 5.dp)) {
            if (files.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()).padding(start = 7.dp, top = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (file in files) if (file.isImagePreview()) {
                    AttachmentPreview(file, if (sending) null else ({ vm?.removeAttachment(file) }))
                } else InputChip(selected = true, onClick = { vm?.removeAttachment(file) },
                    enabled = !sending, label = { Text(file.name, Modifier.widthIn(max = 135.dp), maxLines = 1,
                        overflow = TextOverflow.Ellipsis) },
                    leadingIcon = { Icon(if (file.mime.startsWith("image/")) Icons.Rounded.Image else Icons.Rounded.AttachFile,
                        null, Modifier.size(16.dp)) },
                    trailingIcon = { Icon(Icons.Rounded.Close, tr(R.string.chat_remove_attachment), Modifier.size(16.dp)) })
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
                val style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 21.sp,
                    letterSpacing = 0.sp, color = colors.onSurface)
                BasicTextField(draft, onDraft, Modifier.weight(1f).onFocusChanged { focus = it.isFocused },
                    textStyle = style, maxLines = 5, cursorBrush = SolidColor(colors.primary),
                    decorationBox = { field ->
                        Box(Modifier.fillMaxWidth().padding(start = 12.dp, top = 11.dp, end = 8.dp, bottom = 5.dp)) {
                            if (draft.isEmpty()) Text(if (task.running) tr(R.string.chat_follow_up) else tr(R.string.chat_task_prompt),
                                style = style, color = colors.onSurfaceVariant)
                            field()
                        }
                    })
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton({ menu = Menu.ADD }) { Icon(Icons.Rounded.Add, tr(R.string.chat_more_actions), Modifier.size(23.dp)) }
                Row(Modifier.weight(1f).wrapContentWidth(Alignment.Start).clip(CircleShape)
                    .clickable(enabled = vm != null && connected && !sending) { menu = Menu.MODEL }
                    .background(colors.background.copy(alpha = .68f))
                    .padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(listOfNotNull(task.model.ifBlank { task.agent }, task.effort?.let(::effortName))
                        .joinToString(" · "), Modifier.weight(1f, fill = false), fontSize = 12.sp, lineHeight = 16.sp,
                        fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (vm != null) Icon(Icons.Rounded.ExpandMore, tr(R.string.chat_model_settings), Modifier.size(16.dp))
                }
                if (task.running) IconButton(stop, enabled = connected && !sending) {
                    Icon(Icons.Rounded.StopCircle, tr(R.string.chat_stop), tint = colors.error)
                } else if (voiceAvailable) IconButton({ runCatching { voice.launch(dictation) }
                    .onFailure { Toast.makeText(ctx, tr(R.string.chat_voice_unavailable), Toast.LENGTH_SHORT).show() } }) {
                    Icon(Icons.Rounded.MicNone, tr(R.string.chat_voice_input), Modifier.size(22.dp))
                }
                FilledIconButton(submit, enabled = sendable, modifier = Modifier.size(40.dp),
                    colors = sendButtonColors()) {
                    if (sending) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    else Icon(Icons.Rounded.ArrowUpward, tr(R.string.chat_send), Modifier.size(21.dp))
                }
            }
        }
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
                    Command(Icons.Rounded.Image, tr(R.string.chat_photos_videos)) { menu = null; attach(true) }
                    Command(Icons.Rounded.PhotoCamera, tr(R.string.chat_camera)) { menu = null; camera() }
                    Command(Icons.Rounded.Folder, tr(R.string.chat_files)) { menu = null; attach(false) }
                } else {
                    Text(if (vm?.encrypted != true) tr(R.string.chat_files_unsupported) else tr(R.string.chat_files_busy),
                        Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                if (vm != null && modes != null && connected && !sending) {
                    TaskModesMenu(modes, task, { vm.refreshHistory(quiet = true) }) { menu = null }
                    TeamMenu(checkNotNull(rpc), task, vm.computer?.id, vm::readTeamModels) { vm.refreshHistory(quiet = true) }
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
        Spacer(Modifier.height(12.dp))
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
private fun Command(icon: ImageVector, label: String, next: Boolean = false, action: () -> Unit) {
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
internal fun EffortChips(levels: List<String>, selected: String, choose: (String) -> Unit) {
    key(levels) {
        FlowRow(
            modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp).verticalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            levels.forEach { level ->
                FilterChip(selected == level, { choose(level) }, { Text(effortName(level)) })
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
    var options by remember { mutableStateOf(emptyList<ModelOption>()) }
    var error by remember { mutableStateOf<String?>(null) }
    var choice by remember { mutableStateOf<ModelOption?>(null) }
    var effort by remember { mutableStateOf("") }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt) {
        error = null
        if (!vm.connected) {
            error = tr(R.string.chat_model_reconnect)
            return@LaunchedEffect
        }
        try {
            options = vm.models()
            choice = options.firstOrNull { it.pending } ?: options.firstOrNull { it.current }
            val selected = choice
            val level = if (selected?.pending == true) selected.pendingEffort else task.effort
            effort = level?.takeIf { selected?.efforts?.contains(it) == true } ?: selected?.defaultEffort.orEmpty()
            if (options.isEmpty()) error = tr(R.string.chat_model_empty)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            error = (e as? ModelIssue)?.message ?: tr(R.string.chat_model_incompatible)
        }
    }
    val active = options.firstOrNull { it.current }
    val pending = options.firstOrNull { it.pending }
    val previous = pending ?: active
    val providers = remember(options) {
        options.distinctBy { it.providerId }.sortedByDescending { it.providerId == previous?.providerId }
    }
    var provider by remember(options) {
        mutableStateOf(previous?.providerId ?: providers.firstOrNull()?.providerId)
    }
    val visible = remember(options, provider) {
        options.filter { it.providerId == provider }
            .sortedByDescending { it.agent == (previous?.agent ?: task.agent) }
    }
    val alternatives = visible.map { it.agent }.distinct().size > 1
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp)) {
        Text(tr(R.string.chat_model_settings), fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge)
        Text(listOfNotNull(modelEngine(task.agent), active?.label ?: task.model, task.effort?.let(::effortName)).joinToString(" · "),
            Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.bodySmall,
            maxLines = 1, overflow = TextOverflow.Ellipsis, color = colors.onSurfaceVariant)
        if (pending != null) {
            val target = listOfNotNull(modelEngine(pending.agent),
                pending.label, pending.pendingEffort?.let(::effortName)).joinToString(" · ")
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ProviderIcon(pending, Modifier.size(16.dp).semantics { contentDescription = pending.providerName })
                Text(tr(R.string.chat_model_pending, target), color = colors.primary, style = MaterialTheme.typography.labelLarge,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (task.running || pending != null) {
            Text(tr(R.string.chat_model_pending_hint),
                Modifier.padding(vertical = 4.dp), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        when {
            error != null -> {
                Text(error.orEmpty(), color = colors.error, style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = { attempt++ }, enabled = vm.connected) { Text(tr(R.string.chat_reload)) }
            }
            options.isEmpty() -> Text(tr(R.string.chat_model_loading), style = MaterialTheme.typography.bodySmall)
            else -> {
                val sourceName = visible.firstOrNull()?.providerName.orEmpty()
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(tr(R.string.chat_provider), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                    Text(sourceName, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                ProviderStrip(providers, provider) { source ->
                    if (provider != source.providerId) {
                        provider = source.providerId
                        choice = previous?.takeIf { it.providerId == provider }
                            ?: active?.takeIf { it.providerId == provider }
                        val selected = choice
                        val level = if (selected?.pending == true) selected.pendingEffort else task.effort
                        effort = level?.takeIf { selected?.efforts?.contains(it) == true }
                            ?: selected?.defaultEffort.orEmpty()
                    }
                }
                visible.firstOrNull()?.unavailable?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = colors.error)
                }
                LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 255.dp),
                    state = key(provider) { androidx.compose.foundation.lazy.rememberLazyListState() }) {
                    items(visible, key = { "${it.agent}/${it.providerId.length}:${it.providerId}${it.model}" }) { option ->
                        Row(Modifier.fillMaxWidth().clickable(enabled = option.unavailable == null) {
                            if (choice != option) {
                                val preferred = when {
                                    option.pending -> option.pendingEffort
                                    option.current -> task.effort
                                    else -> effort
                                }
                                choice = option
                                effort = preferred?.takeIf { it in option.efforts } ?: option.defaultEffort
                            }
                        }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(option.label, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                                color = if (option.unavailable == null) colors.onSurface else colors.outline)
                            if (alternatives || option.agent != task.agent) {
                                Text(modelEngine(option.agent), Modifier.padding(horizontal = 6.dp),
                                    color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                            }
                            if (choice == option) Icon(Icons.Rounded.Check, tr(R.string.chat_model_selected), tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
                val current = choice
                if (current != null && current.efforts.isNotEmpty()) {
                    HorizontalDivider()
                    Text(tr(R.string.chat_effort), Modifier.padding(top = 8.dp), color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium)
                    EffortChips(current.efforts, effort) { effort = it }
                }
                val previousEffort = if (pending != null) pending.pendingEffort else task.effort
                val changed = current != null && current.unavailable == null && current.providerId == provider &&
                    (current != previous || effort.isNotEmpty() && effort != previousEffort)
                Button(onClick = { current?.let { vm.selectModel(it, effort) }; dismiss() },
                    enabled = changed && vm.connected && !vm.sending && !vm.readingBuddy,
                    modifier = Modifier.fillMaxWidth()) {
                    Text(when {
                        visible.none { it.unavailable == null } -> tr(R.string.chat_model_unavailable)
                        current == null -> tr(R.string.chat_model_choose)
                        current.agent == "acp" && current.providerId != task.providerId -> tr(R.string.chat_model_plugin)
                        current.agent != task.agent -> tr(R.string.chat_model_switch, modelEngine(current.agent))
                        task.running || pending != null -> tr(R.string.chat_model_submit)
                        else -> tr(R.string.chat_model_apply)
                    })
                }
            }
        }
    }
}


@Composable
internal fun ProviderStrip(providers: List<ModelOption>, provider: String?, choose: (ModelOption) -> Unit) {
    val colors = MaterialTheme.colorScheme
    LazyRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        items(providers, key = { it.providerId }) { source ->
            val picked = provider == source.providerId
            val tint by animateColorAsState(if (picked) colors.primaryContainer else colors.surface,
                if (LocalMotion.current) tween(110) else snap(), label = "Provider selection")
            Box(Modifier.size(48.dp).clip(CircleShape).semantics { contentDescription = source.providerName }
                .selectable(picked, role = Role.Tab) {
                choose(source)
            }.padding(3.dp).background(tint, CircleShape)
                .then(if (picked) Modifier.border(1.dp, colors.primary, CircleShape) else Modifier),
                contentAlignment = Alignment.Center) { ProviderIcon(source) }
        }
    }
}
