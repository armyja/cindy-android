package dev.armyja.cindylite.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.Page
import dev.armyja.cindylite.R
import dev.armyja.cindylite.Tab
import dev.armyja.cindylite.im.CHAT_MARKDOWN
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.*
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
import java.util.Base64
import kotlinx.coroutines.*

private val pluginColors @Composable get() = MaterialTheme.colorScheme
private val pluginType @Composable get() = MaterialTheme.typography
private val pluginShape = RoundedCornerShape(14.dp)
private val iconDecoder = Dispatchers.Default.limitedParallelism(2)

// The icon is embedded in the authorized inventory. Never use a supplied URL as a source.
internal fun pluginIconBytes(data: String): ByteArray? {
    if (data.length !in 1..128 * 1024 || data.substringBefore(',') !in
        setOf("data:image/png;base64", "data:image/jpeg;base64", "data:image/webp;base64")) return null
    return try {
        Base64.getDecoder().decode(data.substringAfter(',', "")).takeIf { it.size in 1..128 * 1024 }
    } catch (_: IllegalArgumentException) {
        null
    }
}

@Composable
internal fun PluginIcon(plugin: InstalledPlugin, size: Dp) {
    val image = plugin.iconDataUrl?.let { data ->
        key(data) {
            val decoded by produceState<ImageBitmap?>(null) {
                value = withContext(iconDecoder) { pluginIconBytes(data)?.let { decodePreview(it, 144) } }
            }
            decoded
        }
    }
    Surface(Modifier.size(size), shape = RoundedCornerShape(11.dp),
        color = if (plugin.enabled && image == null) pluginColors.primaryContainer else pluginColors.surfaceContainer) {
        if (image != null) Image(image, null, Modifier.fillMaxSize())
        else Icon(Icons.Rounded.Extension, null, Modifier.padding(size * .22f),
            tint = if (plugin.enabled) pluginColors.primary else pluginColors.onSurfaceVariant)
    }
}

// Only named host surfaces can be opened. No action ID or label from the host is executable UI.
internal enum class PluginSurface(val id: String, val label: Int) {
    PANEL("panel", R.string.plugin_page_panel),
    MAIN("mainView", R.string.plugin_page_main),
    SETTINGS("settings", R.string.plugin_page_settings)
}

internal fun pluginSurfaces(plugin: InstalledPlugin, page: PluginPage?): List<PluginSurface> {
    if (page == null || !plugin.enabled || !plugin.approved || plugin.pageRestricted ||
        plugin.computerId != page.computerId || plugin.instanceKey != page.instanceKey ||
        plugin.version != page.version) return emptyList()
    return PluginSurface.entries.filter { it.id in page.surfaces }
}

private data class PluginRead<T>(val value: T? = null, val failure: String? = null) {
    val loading get() = value == null && failure == null
}

// For read-only resources only. Opening a plugin has a separate, single-use confirmation below.
@Composable
private fun <T : Any> pluginRead(
    vm: LiteModel, pc: Computer, plugin: InstalledPlugin, revision: Int, load: suspend (TaskRpc) -> T
): PluginRead<T> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val language = uiLanguageTag()
    var read by remember(pc.id, plugin.instanceKey, revision, language) { mutableStateOf(PluginRead<T>()) }
    LaunchedEffect(pc.id, plugin.instanceKey, revision, language, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (!read.loading) return@repeatOnLifecycle
            try {
                val value = withTimeoutOrNull(30_000L) { vm.readProfileDevice(pc, load) }
                ensureActive()
                read = if (value == null) PluginRead(failure = tr(R.string.lite_link_timeout)) else PluginRead(value)
            } catch (e: Exception) {
                ensureActive()
                read = PluginRead(failure = pluginReadMessage(e))
            }
        }
    }
    return read
}

@Composable
internal fun InstalledPluginPage(vm: LiteModel, pc: Computer, plugin: InstalledPlugin, close: () -> Unit) {
    var revision by remember { mutableIntStateOf(0) }
    val read = pluginRead(vm, pc, plugin, revision) { it.pluginPage(pc, plugin) }
    val page = read.value
    var manual by remember(page) { mutableStateOf(false) }
    var confirm by remember(page) { mutableStateOf<PluginSurface?>(null) }
    var preview by remember(page) { mutableStateOf<PluginSurface?>(null) }
    val scroll = rememberLazyListState()
    var showTools by remember { mutableStateOf(false) }
    var showPermissions by remember { mutableStateOf(false) }
    val computerName = pc.name.ifBlank { pc.platform }
    val refresh: () -> Unit = { revision++ }
    val back: () -> Unit = {
        when {
            manual -> manual = false
            preview != null -> preview = null
            else -> close()
        }
    }
    BackHandler(onBack = back)
    if (manual && page?.readme == true) {
        PageArrival(forward = true) { PluginManual(vm, pc, plugin, back) }
        return
    }
    val targets = pluginSurfaces(plugin, page)
    confirm?.takeIf { it in targets }?.let { surface ->
        LiteAlertDialog(onDismissRequest = { confirm = null },
            title = { Text(tr(R.string.plugin_page_confirm_title, tr(surface.label))) },
            text = { Text(tr(R.string.plugin_page_confirm, computerName, plugin.name)) },
            confirmButton = {
                TextButton({
                    if (confirm == surface) {
                        confirm = null
                        preview = surface
                    }
                }) { Text(tr(R.string.plugin_page_preview)) }
            },
            dismissButton = { TextButton({ confirm = null }) { Text(tr(R.string.wb_cancel)) } })
    }
    val surface = preview
    if (page != null && surface != null && surface in targets) {
        PageArrival(forward = true) {
            PluginPreviewPage(vm, pc, plugin, page, surface, back) { preview == surface }
        }
        return
    }
    Column(Modifier.fillMaxSize()) {
        Header(tr(R.string.plugin_page_title), computerName, close) {
            IconButton(refresh, enabled = !read.loading) { Icon(Icons.Rounded.Refresh, tr(R.string.wb_refresh)) }
        }
        LazyColumn(Modifier.fillMaxSize(), state = scroll,
            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item("identity") { PluginIdentity(plugin, page) }
            if (read.loading) item("loading") { LoadingNote(R.string.plugin_page_loading) }
            read.failure?.let { message -> item("issue") { Issue(message, refresh) } }
            if (page?.readme == true) item("readme") {
                PluginLink(Icons.Rounded.Description, tr(R.string.plugin_page_manual)) { manual = true }
            }
            if (targets.isNotEmpty()) {
                items(targets, key = { it.id }) { target ->
                    val icon = when (target) {
                        PluginSurface.PANEL -> Icons.Rounded.Dashboard
                        PluginSurface.MAIN -> Icons.Rounded.Web
                        PluginSurface.SETTINGS -> Icons.Rounded.Settings
                    }
                    PluginLink(icon, tr(target.label)) { confirm = target }
                }
                item("note") { PreviewNote() }
            } else if (page != null && plugin.enabled && plugin.approved) {
                item("unavailable") {
                    Text(tr(R.string.plugin_page_unavailable), Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        color = pluginColors.onSurfaceVariant, style = pluginType.bodySmall)
                }
            }
            if (page != null) {
                pluginFacts("tools", R.string.plugin_page_tools, page.tools, showTools) { showTools = !showTools }
                pluginFacts("access", R.string.plugin_page_permissions, page.permissions, showPermissions) {
                    showPermissions = !showPermissions
                }
            }
            item("metadata") { PluginMetadata(plugin, page) }
        }
    }
}

@Composable
private fun PluginIdentity(plugin: InstalledPlugin, page: PluginPage?) {
    Surface(shape = pluginShape) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PluginIcon(plugin, 44.dp)
                Column(Modifier.weight(1f)) {
                    Text(plugin.name, Modifier.semantics { heading() }, style = pluginType.titleMedium,
                        maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(tr(R.string.plugin_list_version) + " " + (page?.version ?: plugin.version),
                        if (plugin.builtin) tr(R.string.plugin_list_builtin) else null).joinToString(" · "),
                        style = pluginType.bodySmall, color = pluginColors.onSurfaceVariant)
                }
                PluginState(plugin.enabled)
            }
            if (!plugin.approved) Text(tr(R.string.plugin_list_pending), color = pluginColors.tertiary,
                style = pluginType.bodyMedium)
            (page?.description ?: plugin.description)?.let { Description(it) }
        }
    }
}

@Composable
private fun Description(value: String) {
    var expanded by remember(value) { mutableStateOf(false) }
    var overflow by remember(value) { mutableStateOf(false) }
    val expand = tr(if (expanded) R.string.wb_collapse else R.string.wb_expand)
    Column(Modifier.fillMaxWidth().then(if (overflow) Modifier.clickable(role = Role.Button, onClickLabel = expand) {
        expanded = !expanded
    } else Modifier)) {
        Text(value, style = pluginType.bodyMedium, color = pluginColors.onSurfaceVariant,
            maxLines = if (expanded) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis,
            onTextLayout = { if (!expanded) overflow = it.hasVisualOverflow })
        if (overflow) Text(expand, color = pluginColors.primary, style = pluginType.labelMedium)
    }
}

@Composable
private fun PluginLink(icon: ImageVector, title: String, onClick: () -> Unit) {
    Surface(onClick, shape = pluginShape) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(19.dp), tint = pluginColors.primary)
            Text(title, Modifier.weight(1f), style = pluginType.titleSmall)
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(19.dp),
                tint = pluginColors.onSurfaceVariant)
        }
    }
}

private fun LazyListScope.pluginFacts(
    group: String, title: Int, facts: List<PluginFact>, expanded: Boolean, toggle: () -> Unit
) {
    if (facts.isEmpty()) return
    val collapsible = facts.size > 4
    item(group) {
        Row(Modifier.fillMaxWidth().heightIn(min = 38.dp).padding(start = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(tr(title, facts.size), Modifier.weight(1f).semantics { heading() },
                style = pluginType.titleSmall, color = pluginColors.onSurfaceVariant)
            if (collapsible) TextButton(toggle) { Text(tr(if (expanded) R.string.wb_collapse else R.string.wb_expand)) }
        }
    }
    items(if (collapsible && !expanded) 3 else facts.size, key = { "$group/$it" }) { index ->
        val fact = facts[index]
        Surface(shape = pluginShape) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)) {
                SelectionContainer { Text(fact.title, style = pluginType.titleSmall) }
                if (fact.description.isNotBlank()) Description(fact.description)
            }
        }
    }
}

@Composable
private fun PluginMetadata(plugin: InstalledPlugin, page: PluginPage?) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr(R.string.plugin_page_information), Modifier.padding(start = 4.dp, top = 8.dp).semantics { heading() },
            style = pluginType.titleSmall, color = pluginColors.onSurfaceVariant)
        Surface(shape = pluginShape) {
            SelectionContainer {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    plugin.author?.let { PluginField(tr(R.string.plugin_list_author), it) }
                    PluginField(tr(R.string.plugin_list_id), plugin.id)
                    plugin.namespace?.let { PluginField(tr(R.string.plugin_list_namespace), it) }
                    for (fact in page?.details.orEmpty()) {
                        if (fact.description !in listOf(plugin.id, plugin.namespace, plugin.author, plugin.version, page?.version)) {
                            PluginField(fact.title, fact.description)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PluginField(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, Modifier.weight(.4f), style = pluginType.bodyMedium, color = pluginColors.onSurfaceVariant)
        Text(value, Modifier.weight(.6f), style = pluginType.bodyMedium, textAlign = TextAlign.End)
    }
}

@Composable
private fun LoadingNote(label: Int) {
    Text(tr(label), Modifier.fillMaxWidth().padding(16.dp), color = pluginColors.onSurfaceVariant,
        style = pluginType.bodyMedium, textAlign = TextAlign.Center)
}

internal fun pluginManualParts(source: String): List<Part>? =
    TaskAttachment("README.md", CHAT_MARKDOWN, source.toByteArray()).documentParts("README.md")

@Composable
private fun PluginManual(vm: LiteModel, pc: Computer, plugin: InstalledPlugin, back: () -> Unit) {
    var revision by remember { mutableIntStateOf(0) }
    val read = pluginRead(vm, pc, plugin, revision) { rpc ->
        val source = rpc.pluginReadme(pc, plugin)
        withContext(Dispatchers.Default) { source?.let(::pluginManualParts).orEmpty() }
    }
    val refresh: () -> Unit = { revision++ }
    Column(Modifier.fillMaxSize()) {
        Header(tr(R.string.plugin_page_manual), plugin.name, back) {
            IconButton(refresh, enabled = !read.loading) { Icon(Icons.Rounded.Refresh, tr(R.string.wb_refresh)) }
        }
        when {
            read.loading -> LoadingNote(R.string.chat_markdown_loading)
            read.failure != null -> Issue(read.failure, refresh)
            read.value.isNullOrEmpty() -> Issue(tr(R.string.plugin_page_manual_missing), refresh)
            else -> DocumentBody(read.value)
        }
    }
}

@Composable
private fun PreviewNote() {
    Text(tr(R.string.plugin_page_note), Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        color = pluginColors.onSurfaceVariant, style = pluginType.bodySmall)
}

@Composable
private fun PluginPreviewPage(
    vm: LiteModel, pc: Computer, plugin: InstalledPlugin, page: PluginPage,
    surface: PluginSurface, back: () -> Unit, visible: () -> Boolean
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var request by remember { mutableStateOf(PluginRead<PluginBundle>()) }
    // The explicit confirmation is consumed once. Returning from the background or a
    // failed load cannot start the desktop plugin a second time.
    LaunchedEffect(Unit) {
        val account = vm.account
        val encrypted = vm.encrypted
        if (!visible() || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            request = PluginRead(failure = tr(R.string.plugin_page_interrupted))
            return@LaunchedEffect
        }
        var consumed = false
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (consumed) return@repeatOnLifecycle
            consumed = true
            try {
                val bundle = vm.readProfileDevice(pc) { rpc ->
                    rpc.pluginDocument(pc, plugin, page, surface.id, current = {
                        isActive && visible() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                            vm.account == account && vm.encrypted == encrypted &&
                            vm.page == Page.TASKS && vm.tab == Tab.PROFILE &&
                            vm.computers.any { it.id == pc.id && it.enabled && it.online }
                    })
                }
                ensureActive()
                if (visible()) request = PluginRead(bundle)
            } catch (e: CancellationException) {
                request = PluginRead(failure = tr(R.string.plugin_page_interrupted))
                throw e
            } catch (e: Exception) {
                ensureActive()
                request = PluginRead(failure = pluginReadMessage(e))
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        Header(tr(surface.label), plugin.name, back)
        PreviewNote()
        val result = request
        when {
            result.value != null -> PluginDocument(result.value, Modifier.fillMaxWidth().weight(1f))
            result.failure != null -> Column(Modifier.fillMaxWidth().padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text(result.failure, color = pluginColors.error, style = pluginType.bodyMedium)
                TextButton(back) { Text(tr(R.string.plugin_page_return)) }
            }
            else -> LoadingNote(R.string.plugin_page_opening)
        }
    }
}
