package dev.armyja.cindylite.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.InstalledPlugin
import dev.armyja.cindylite.tasks.installedPlugins
import dev.armyja.cindylite.tasks.pluginReadMessage
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

@Composable
internal fun InstalledPlugins(vm: LiteModel, back: () -> Unit) {
    BackHandler(onBack = back)
    val computers = vm.computers.filter { it.online && it.enabled }.distinctBy { it.id }
    var chosen by remember(vm.account, vm.encrypted) { mutableStateOf(vm.computer?.id) }
    val pc = computers.firstOrNull { it.id == chosen } ?: computers.firstOrNull()
    val deviceScroll = rememberLazyListState()
    LaunchedEffect(pc?.id) {
        val index = computers.indexOfFirst { it.id == pc?.id }
        if (index >= 0 && deviceScroll.layoutInfo.visibleItemsInfo.none { it.index == index })
            deviceScroll.scrollToItem(index)
    }
    var refresh by remember { mutableIntStateOf(0) }
    var requested by remember(vm.account, vm.encrypted) { mutableStateOf(false) }
    LaunchedEffect(vm.account, vm.encrypted) {
        vm.refreshComputers()
        requested = true
    }
    val loadingDevices = !requested || vm.devicesLoading
    val directoryError = vm.devicesIssue
    fun reload() {
        refresh++
        vm.refreshComputers()
    }

    // A different computer or a lost directory grant invalidates both the list and the open dialog.
    key(vm.account, vm.encrypted, pc?.id, refresh, loadingDevices, directoryError) {
        var entries by remember { mutableStateOf<List<InstalledPlugin>?>(null) }
        var selected by remember { mutableStateOf<InstalledPlugin?>(null) }
        var failure by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) {
            if (loadingDevices || directoryError != null || pc == null) return@LaunchedEffect
            try {
                val list = vm.readProfileDevice(pc) { rpc -> rpc.installedPlugins(pc) }
                ensureActive()
                entries = list
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                failure = pluginReadMessage(error)
            }
        }
        val plugins = entries
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxSize()) {
            Header(tr(R.string.plugin_list_title), plugins?.let {
                tr(R.string.plugin_list_counts, it.size, it.count { item -> item.enabled })
            } ?: tr(R.string.plugin_list_detail), back) {
                IconButton(onClick = ::reload, enabled = !loadingDevices) {
                    Icon(Icons.Rounded.Refresh, tr(R.string.wb_refresh))
                }
            }
            if (computers.isNotEmpty() && directoryError == null) {
                LazyRow(Modifier.fillMaxWidth(), state = deviceScroll, contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(computers, key = { it.id }) { computer ->
                        FilterChip(selected = computer.id == pc?.id, onClick = { chosen = computer.id },
                            leadingIcon = { Icon(Icons.Rounded.Computer, null, Modifier.size(18.dp)) },
                            label = {
                                Text(computer.name.ifBlank { computer.platform }, Modifier.widthIn(max = 190.dp),
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            })
                    }
                }
            }
            when {
                loadingDevices -> PluginNotice(tr(R.string.plugin_list_loading), loading = true)
                directoryError != null -> Issue(directoryError, ::reload)
                pc == null -> PluginNotice(tr(if (vm.computers.any { it.online })
                    R.string.plugin_list_denied else R.string.lite_source_unavailable))
                failure != null -> Issue(failure.orEmpty(), ::reload)
                plugins == null -> PluginNotice(tr(R.string.plugin_list_loading), loading = true)
                plugins.isEmpty() -> PluginNotice(tr(R.string.plugin_list_empty))
                else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(
                    start = 14.dp, end = 14.dp, top = 10.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(plugins) { plugin ->
                        Surface(onClick = { selected = plugin }, shape = RoundedCornerShape(16.dp)) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Surface(shape = RoundedCornerShape(12.dp), color = if (plugin.enabled)
                                    colors.primaryContainer else colors.surfaceContainerHigh) {
                                    Icon(Icons.Rounded.Extension, null, Modifier.padding(9.dp).size(20.dp),
                                        tint = if (plugin.enabled) colors.primary else colors.onSurfaceVariant)
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(plugin.name, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.titleSmall)
                                    val secondary = listOfNotNull(plugin.version, plugin.author ?: plugin.namespace,
                                        if (plugin.builtin) tr(R.string.plugin_list_builtin) else null)
                                    Text(secondary.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                PluginState(plugin.enabled)
                                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(17.dp),
                                    tint = colors.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
        selected?.let { plugin -> PluginDetails(plugin) { selected = null } }
    }
}

@Composable
private fun PluginState(enabled: Boolean) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(8.dp),
        color = if (enabled) colors.secondaryContainer else colors.surfaceContainerHigh) {
        Text(tr(if (enabled) R.string.plugin_list_enabled else R.string.plugin_list_disabled),
            Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall,
            color = if (enabled) colors.onSecondaryContainer else colors.onSurfaceVariant)
    }
}

@Composable
private fun PluginNotice(message: String, loading: Boolean = false) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 60.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (loading) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
        else Icon(Icons.Rounded.Extension, null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(message, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun PluginDetails(plugin: InstalledPlugin, dismiss: () -> Unit) {
    LiteAlertDialog(onDismissRequest = dismiss, title = {
        Text(plugin.name, maxLines = 3, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
    }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PluginState(plugin.enabled)
                if (plugin.builtin) Text(tr(R.string.plugin_list_builtin), style = MaterialTheme.typography.labelMedium)
            }
            if (!plugin.approved) Text(tr(R.string.plugin_list_pending), color = MaterialTheme.colorScheme.tertiary)
            plugin.description?.let { Text(it) }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            PluginField(R.string.plugin_list_version, plugin.version)
            plugin.author?.let { PluginField(R.string.plugin_list_author, it) }
            PluginField(R.string.plugin_list_id, plugin.id)
            plugin.namespace?.let { PluginField(R.string.plugin_list_namespace, it) }
        }
    }, confirmButton = { TextButton(onClick = dismiss) { Text(tr(R.string.lite_close)) } })
}

@Composable
private fun PluginField(label: Int, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(tr(label), Modifier.weight(.4f), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, Modifier.weight(.6f), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End)
    }
}
