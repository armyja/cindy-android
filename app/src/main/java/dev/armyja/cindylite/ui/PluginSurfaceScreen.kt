package dev.armyja.cindylite.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.repeatOnLifecycle
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.PluginPageSession
import dev.armyja.cindylite.tasks.pluginReadMessage
import dev.armyja.cindylite.tr
import kotlinx.coroutines.*

/** One explicit open owns one host handle. Resuming can wake its view, never reopen it. */
@Composable
internal fun PluginSurfaceScreen(
    heading: String,
    source: String,
    drafts: PluginDrafts,
    current: () -> Boolean,
    exit: () -> Unit,
    openTask: suspend (String) -> Unit,
    open: suspend (active: () -> Boolean, use: suspend (PluginPageSession) -> Unit) -> Unit
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateAsState()
    val resumed = state.isAtLeast(Lifecycle.State.RESUMED)
    var revision by remember { mutableIntStateOf(0) }
    key(revision) {
        var connection by remember { mutableStateOf<PluginPageBridge?>(null) }
        var failure by remember { mutableStateOf<String?>(null) }
        val bound by rememberUpdatedState(current)
        val interrupted = tr(R.string.plugin_page_interrupted)
        val valid = bound()
        val enabled = valid && failure == null
        LaunchedEffect(enabled, lifecycle) {
            if (!enabled) return@LaunchedEffect
            val owner = coroutineContext.job
            fun attached() = owner.isActive && failure == null && bound()
            fun active() = attached() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            try {
                if (!active()) {
                    failure = interrupted
                    return@LaunchedEffect
                }
                open(::active) { session ->
                    if (!active()) return@open
                    val page = PluginPageBridge(session, drafts, ::attached)
                    connection = page
                    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { page.runVisible() }
                }
                ensureActive()
                failure = interrupted
            } catch (error: Exception) {
                ensureActive()
                failure = if (error is CancellationException) interrupted else pluginReadMessage(error)
            } finally {
                connection = null
            }
        }

        val page = connection
        val ready = page?.ready == true
        LaunchedEffect(enabled, resumed, page, ready, page?.failed) {
            if (!enabled || !resumed) return@LaunchedEffect
            when {
                page?.failed == true -> failure = interrupted
                !ready -> {
                    delay(if (page == null) 45_000L else 12_000L)
                    failure = interrupted
                }
            }
        }

        val back = {
            if (!enabled || !resumed || page?.back() != true) exit()
        }
        BackHandler(onBack = back)
        Column(Modifier.fillMaxSize().imePadding()) {
            Header(if (enabled) page?.title ?: heading else heading, source, back) {
                if (enabled && page?.canGoBack == true) {
                    IconButton(exit) { Icon(Icons.Rounded.Close, tr(R.string.plugin_page_return)) }
                }
            }
            if (!enabled) {
                Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(failure ?: interrupted, color = MaterialTheme.colorScheme.error)
                    Row {
                        TextButton(exit) { Text(tr(R.string.plugin_page_return)) }
                        if (valid && resumed) TextButton({ revision++ }) { Text(tr(R.string.wb_retry)) }
                    }
                }
            } else {
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    if (page != null) {
                        PluginDocument(page.session, page, resumed, Modifier.fillMaxSize())
                        if (resumed && ready) {
                            PluginPageActions(page, source, openTask, Modifier.align(Alignment.BottomCenter))
                        }
                    }
                    if (!ready) Surface(Modifier.matchParentSize()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(tr(R.string.plugin_page_opening), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PluginPageActions(
    page: PluginPageBridge, source: String, openTask: suspend (String) -> Unit, modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()
    val browser = LocalUriHandler.current
    var openFailure by remember { mutableStateOf<String?>(null) }
    var resolving by remember { mutableStateOf(false) }
    val confirmation = page.confirmation
    val destination = page.destination
    val busy = resolving || page.submitting
    fun resolve(target: PluginDestination, accept: Boolean) {
        if (busy) return
        page.resolve(target, accept) { request ->
            resolving = true
            scope.launch {
                try {
                    when (request) {
                        is PluginDestination.External -> browser.openUri(request.httpsUrl)
                        is PluginDestination.Task -> openTask(request.sessionId)
                    }
                } catch (e: Exception) {
                    ensureActive()
                    openFailure = tr(if (request is PluginDestination.Task) R.string.lite_link_missing
                        else R.string.plugin_page_link_failed)
                } finally {
                    resolving = false
                }
            }
        }
    }
    if (confirmation != null) {
        key(confirmation.id) {
            PluginPrompt(
                source, tr(if (confirmation.danger) R.string.plugin_page_danger else R.string.plugin_page_request),
                listOf(confirmation.title, confirmation.body).filter { it.isNotBlank() }.joinToString("\n\n"),
                tr(R.string.plugin_page_approve), tr(R.string.plugin_page_decline), busy, confirmation.danger
            ) { if (!busy) page.answer(confirmation, it) }
        }
    } else if (destination != null) {
        val url = (destination as? PluginDestination.External)?.httpsUrl
        key(destination) {
            PluginPrompt(
                source, tr(if (url == null) R.string.plugin_page_open_task else R.string.plugin_page_open_link),
                url ?: (destination as PluginDestination.Task).sessionId,
                tr(R.string.plugin_page_go), tr(R.string.wb_cancel), busy, false
            ) { resolve(destination, it) }
        }
    }

    var dismissed by remember(page.unsupported) { mutableStateOf(false) }
    val notice = openFailure ?: page.notice ?: if (page.unsupported && !dismissed) tr(R.string.plugin_page_unsupported) else null
    if (notice != null) {
        Surface(modifier.padding(12.dp), shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.inverseSurface) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(notice, Modifier.weight(1f).padding(start = 14.dp, top = 8.dp, bottom = 8.dp),
                    maxLines = 4, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                IconButton({
                    when {
                        openFailure != null -> openFailure = null
                        page.notice != null -> page.clearNotice()
                        else -> dismissed = true
                    }
                }) { Icon(Icons.Rounded.Close, tr(R.string.wb_close)) }
            }
        }
    }
}

/** Native source and decision labels stay outside the plugin's document. */
@Composable
private fun PluginPrompt(
    source: String, title: String, detail: String, accept: String, reject: String,
    busy: Boolean, danger: Boolean, decide: (Boolean) -> Unit
) {
    val color = MaterialTheme.colorScheme
    LiteAlertDialog(
        onDismissRequest = { if (!busy) decide(false) },
        title = { Text(title, color = if (danger) color.error else color.onSurface) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(source, style = MaterialTheme.typography.labelMedium, color = color.onSurfaceVariant)
                Text(detail)
            }
        },
        confirmButton = {
            TextButton({ decide(true) }, enabled = !busy && detail.isNotBlank()) {
                Text(accept, color = if (danger) color.error else color.primary)
            }
        },
        dismissButton = { TextButton({ decide(false) }, enabled = !busy) { Text(reject) } }
    )
}
