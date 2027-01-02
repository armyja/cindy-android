package dev.armyja.cindylite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.repeatOnLifecycle
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.Page
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.*
import dev.armyja.cindylite.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Parse only visible cards. Reuse the final tree across recycling and the stream-to-history handoff. */
internal class CardLayoutCache {
    private val cards = LinkedHashMap<String, AnswerCard>(12, .75f, true)
    private var latest: Pair<String, AnswerCard>? = null
    operator fun get(source: String) = latest?.takeIf { it.first == source }?.second ?: cards[source]
    fun preview(source: String, value: AnswerCard) {
        latest = source to value
    }
    fun save(source: String, value: AnswerCard) {
        if (value.incomplete || source.length > 64000) return
        cards[source] = value
        while (cards.size > 12 || cards.keys.sumOf { it.length } > 192000) cards.remove(cards.keys.first())
    }
}

/** No WebView or plugin execution. Media reads are scoped to the committed answer. Only a verified foreground task can send text. */
@Composable
internal fun InlineAnswer(
    part: CardSegment, live: Boolean, vm: LiteModel?, messageId: String = "", ordinal: Int = -1,
    cache: CardLayoutCache? = null, liveCard: StateFlow<String?>? = null,
    mediaOverride: AnswerMedia? = null
) {
    val colors = MaterialTheme.colorScheme
    val partial = part.open && live
    val source = if (partial) part.text.substring(0, part.text.lastIndexOf('\n') + 1) else part.text
    // A live card receives the controller only for a host-provided, unoccupied message ID.
    // Its local field values can survive persistence. Sending still requires persisted text.
    val address = vm?.cardAddress(messageId, ordinal)
    var parsed by remember(address, cache) {
        mutableStateOf<Pair<String, AnswerCard?>?>(if (partial) null else cache?.get(source)?.let { source to it })
    }
    val parser = remember(address, cache) { CardStreamParser() }
    val lifecycle = if (partial && liveCard != null) LocalLifecycleOwner.current.lifecycle else null
    LaunchedEffect(source, partial, address, cache, liveCard, lifecycle) {
        suspend fun accept(body: String, open: Boolean) {
            if (body.isEmpty()) {
                parsed = null
                return
            }
            val previous = parsed
            if (previous?.first == body && previous.second?.incomplete == false) return
            val next = cache?.get(body) ?: withContext(Dispatchers.Default) {
                // The feed contains only complete JSON lines. Cache the last full operation so
                // closing the fence and persisting the reply can reuse its exact tree.
                parser.advance(body, open && !body.endsWith('\n'))?.takeIf { renderableCard(it.roots) }
            }
            if (next != null && !next.incomplete) {
                if (open) cache?.preview(body, next) else cache?.save(body, next)
            }
            parsed = body to next
        }
        if (lifecycle != null && liveCard != null) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                // StateFlow supplies the latest complete snapshot when the chat returns.
                liveCard.filterNotNull().collect { accept(it, true) }
            }
        } else accept(source, partial)
    }
    val result = parsed
    val card = result?.second
    val density = LocalDensity.current
    var width by remember { mutableIntStateOf(0) }
    val fields = remember(vm, address) {
        if (vm == null || address == null) AnswerFields() else vm.cardActions.fields(address)
    }
    val input = remember(fields, width) { derivedStateOf { fields.values + (widthKey to width) } }
    val task = vm?.selected
    val canSend = !live && !part.open && result?.first == source && card?.incomplete == false &&
        address != null && vm.cardActions.ready && task != null && vm.connected && !vm.sending &&
        !vm.readingBuddy && !task.archived && !vm.verifyingLink && vm.attachments.isEmpty() && vm.draft.isEmpty()
    var send by remember(address, source, canSend) { mutableStateOf<String?>(null) }
    Surface(Modifier.fillMaxWidth().padding(vertical = 5.dp), shape = RoundedCornerShape(16.dp),
        color = colors.surfaceContainerLow, tonalElevation = 1.dp) {
        Column(Modifier.fillMaxWidth().padding(12.dp).onSizeChanged {
            width = with(density) { it.width.toDp().value.toInt() }
        }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (card == null || card.roots.isEmpty()) {
                Text(tr(if (live && part.open || result == null) R.string.card_receiving else R.string.chat_card_fallback),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            } else {
                val values = input.value
                val hasMediaNodes = remember(card) { cardHasMedia(card.roots) }
                val remainingRepeatMedia = remember(card, hasMediaNodes) {
                    if (hasMediaNodes) (MAX_CARD_MEDIA_TOTAL - countCardMedia(card.roots)).coerceAtLeast(0)
                    else 0
                }
                val taskWorkdir = if (hasMediaNodes) task?.workingDir else null
                val accountId = if (hasMediaNodes) address?.task?.owner else null
                val hasMessage = if (hasMediaNodes && vm != null && address != null) {
                    remember(vm.messages, messageId) { vm.messages.any { it.id == messageId } }
                } else false
                val isForeground = if (hasMediaNodes && mediaOverride == null) {
                    LocalLifecycleOwner.current.lifecycle.currentStateAsState().value
                        .isAtLeast(Lifecycle.State.STARTED) && !LocalConversationCovered.current
                } else true
                val readyForMedia = hasMediaNodes && !live && !part.open && result?.first == source &&
                    address != null && !vm.readingBuddy && !vm.verifyingLink &&
                    !vm.signingOut && isForeground && vm.page == Page.CHAT && vm.connected &&
                    vm.workerPreview == null && !accountId.isNullOrBlank() && hasMessage
                val media = remember(
                    hasMediaNodes, mediaOverride, vm, vm?.visit, vm?.sessionRpc, accountId,
                    address, source, card, width, taskWorkdir, readyForMedia
                ) {
                    when {
                        !hasMediaNodes -> null
                        mediaOverride != null -> mediaOverride
                        readyForMedia ->
                            vm.answerMedia(address, source, card, width)
                        else -> null
                    }
                }
                // Exclude width so first layout measure or rotation updates the AnswerMedia
                // delegate without cancelling in-flight loads or leaving cards stuck.
                val mediaKey: Any? = when {
                    !hasMediaNodes -> null
                    mediaOverride != null -> mediaOverride
                    readyForMedia ->
                        listOf(accountId, address, source, vm.visit, vm.sessionRpc, taskWorkdir)
                    else -> null
                }
                val ui = remember(card, values, canSend, vm, address, source.takeUnless { live }, media, mediaKey, remainingRepeatMedia) {
                    CardUi(card, values, canSend, fields::update, { send = it },
                        { text -> address != null && vm?.cardActions?.submitted(address.token(text)) == true },
                        media, mediaKey, remainingRepeatMedia)
                }
                Nodes(card.roots, ui)
                if (part.open && !live) Text(tr(R.string.card_partial),
                    color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    val text = send
    if (text != null && canSend) {
        LiteAlertDialog(onDismissRequest = { send = null }, title = { Text(tr(R.string.card_confirm)) },
            text = { SelectionContainer {
                Text(text, Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodyLarge)
            } },
            confirmButton = { TextButton(onClick = { send = null; vm.respondToCard(address, source, text) }) {
                Text(tr(R.string.card_send))
            } }, dismissButton = { TextButton(onClick = { send = null }) { Text(tr(R.string.chat_cancel)) } })
    }
}

private const val widthKey = "\$width"
private data class CardUi(
    val card: AnswerCard, val state: Map<String, Any>, val enabled: Boolean,
    val set: (String, Any) -> Unit, val confirm: (String) -> Unit, val sent: (String) -> Boolean,
    val media: AnswerMedia? = null, val mediaKey: Any? = null,
    val remainingRepeatMedia: Int = MAX_REPEAT_MEDIA_TOTAL
) {
    fun resolve(value: Any?) = card.resolve(value, state)
    fun label(raw: Any?): String = when (val v = resolve(raw)) {
        is Double -> java.math.BigDecimal.valueOf(v).stripTrailingZeros().toPlainString()
        is String, is Number, is Boolean -> v.toString()
        else -> ""
    }
}

@Composable
private fun Nodes(items: List<AnswerNode>, ui: CardUi) {
    items.forEach { node -> key(node.id) { Node(node, ui) } }
}

@Composable
private fun Unavailable() {
    Text(tr(R.string.card_unsupported), color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Node(node: AnswerNode, ui: CardUi) {
    val p = node.props
    if (ui.resolve(p.opt("hidden")) == true) return
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val label = ui.label(p.opt("label"))
    val body = ui.label(p.opt("text") ?: p.opt("value"))
    val binding = p.string("bind") ?: node.id
    val value = ui.state[binding] ?: ui.card.defaults[binding]
    val tint = when (p.optJSONObject("style")?.string("color")) {
        "success", "primary" -> colors.primary
        "secondary", "tertiary" -> colors.onSurfaceVariant
        "warning" -> colors.tertiary
        "danger" -> colors.error
        else -> colors.onSurface
    }
    when (AnswerKind.from(node.kind)) {
        null -> Unavailable()
        AnswerKind.GROUP, AnswerKind.STACK, AnswerKind.FORM -> {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Nodes(node.children, ui)
                if (node.kind == "form") CardAction(node, ui)
            }
        }
        AnswerKind.ROW, AnswerKind.GRID -> {
            val columns = answerGridColumns(node)
            node.children.chunked(columns).forEach { line ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (child in line) key(child.id) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) { Node(child, ui) }
                    }
                    repeat(columns - line.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        AnswerKind.DIVIDER -> HorizontalDivider(color = colors.outlineVariant)
        AnswerKind.TEXT,
        AnswerKind.HEADING,
        AnswerKind.MARKDOWN,
        AnswerKind.MATH,
        AnswerKind.DIAGRAM,
        AnswerKind.CODE -> {
            if (body.isNotBlank()) SelectionContainer {
                when (node.kind) {
                    "markdown" -> MarkdownBody(body, false, false)
                    "heading" -> Text(body, style = type.titleMedium, fontWeight = FontWeight.SemiBold, color = tint)
                    "text" -> Text(body, style = type.bodyMedium, color = tint)
                    else -> Text(body, Modifier.fillMaxWidth().background(colors.surfaceContainerHigh,
                        RoundedCornerShape(10.dp)).padding(10.dp), fontFamily = FontFamily.Monospace, style = type.bodySmall)
                }
            }
        }
        AnswerKind.STAT -> Column(Modifier.fillMaxWidth().background(colors.surfaceContainerHigh, RoundedCornerShape(12.dp))
            .padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = type.labelMedium, color = colors.onSurfaceVariant)
            Text(ui.label(p.opt("prefix")) + ui.label(p.opt("value")).ifBlank { "—" } + ui.label(p.opt("suffix")),
                style = type.titleLarge, fontWeight = FontWeight.SemiBold, color = tint)
        }
        AnswerKind.BADGE -> Text(body.ifBlank { label }, Modifier.background(tint.copy(alpha = .1f), RoundedCornerShape(50))
            .padding(horizontal = 9.dp, vertical = 4.dp), color = tint, style = type.labelMedium)
        AnswerKind.ICON -> Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
            val icon = when (p.string("name")) {
                "check" -> Icons.Rounded.CheckCircle
                "folder" -> Icons.Rounded.Folder
                "mail" -> Icons.Rounded.Email
                "clock" -> Icons.Rounded.Schedule
                "calendar" -> Icons.Rounded.DateRange
                "users" -> Icons.Rounded.Groups
                "star" -> Icons.Rounded.Star
                "image" -> Icons.Rounded.Image
                "chart" -> Icons.Rounded.BarChart
                "location" -> Icons.Rounded.Place
                else -> Icons.Rounded.Info
            }
            Icon(icon, label.ifBlank { null }, Modifier.size(19.dp), tint = tint)
            if (body.isNotEmpty()) Text(body, style = type.bodyMedium, color = tint)
        }
        AnswerKind.REPEAT -> {
            val rows = ui.resolve(p.opt("items")) as? JSONArray
            val alias = p.string("as") ?: "item"
            if (label.isNotBlank()) Text(label, style = type.titleSmall)
            if (rows == null || !renderableRepeat(node.children, rows.length(), ui.remainingRepeatMedia)) Unavailable()
            else if (rows.length() == 0) {
                val empty = ui.label(p.opt("empty"))
                if (empty.isNotBlank()) Text(empty, color = colors.onSurfaceVariant, style = type.bodyMedium)
            } else repeat(rows.length()) { index ->
                val item = rows.opt(index) ?: JSONObject.NULL
                key(index) {
                    Nodes(node.children, ui.copy(state = ui.state + (alias to item) + ("itemIndex" to index)))
                }
            }
        }
        AnswerKind.DETAILS -> {
            val open = value == true
            Row(Modifier.fillMaxWidth().clickable { ui.set(binding, !open) }.heightIn(min = 40.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f), style = type.titleSmall)
                Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
            }
            if (open) Nodes(node.children, ui)
        }
        AnswerKind.TABS -> {
            val tab = value as? String
            val selected = node.children.find { it.id == tab } ?: node.children.firstOrNull()
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                node.children.forEach { child ->
                    FilterChip(selected == child, onClick = { ui.set(binding, child.id) },
                        label = { Text(ui.label(child.props.opt("label")).ifBlank { child.id }) })
                }
            }
            if (selected != null) key(selected.id) { Node(selected, ui) }
        }
        AnswerKind.STEPS -> {
            if (label.isNotBlank()) Text(label, style = type.titleSmall)
            val rows = ui.resolve(p.opt("items")) as? JSONArray
            if (rows == null || rows.length() > 200) Unavailable()
            else rows.objects().forEach { item ->
                val status = item.string("status")
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val (glyph, color) = when (status) {
                        "done", "approved" -> Icons.Rounded.CheckCircle to colors.primary
                        "current" -> Icons.Rounded.PlayCircle to colors.tertiary
                        "failed", "rejected" -> Icons.Rounded.Error to colors.error
                        else -> Icons.Rounded.RadioButtonUnchecked to colors.onSurfaceVariant
                    }
                    Icon(glyph, status, Modifier.size(18.dp), tint = color)
                    Column(Modifier.weight(1f)) {
                        Text(item.string("label") ?: item.string("title") ?: item.string("name").orEmpty(),
                            style = type.bodyMedium)
                        item.string("detail")?.let { Text(it, style = type.bodySmall, color = colors.onSurfaceVariant) }
                    }
                }
            }
        }
        AnswerKind.TABLE, AnswerKind.CHART -> {
            val field = if (node.kind == "table") "rows" else "data"
            val props = remember(node, ui.state) {
                val data = ui.resolve(p.opt(field)) as? JSONArray
                if (data == null || data === p.opt(field)) p else JSONObject(p.toString()).put(field, data)
            }
            CardGraphic(node.kind, props)
        }
        AnswerKind.CHECK -> {
            val checked = value == true
            Row(Modifier.fillMaxWidth().clickable { ui.set(binding, !checked) },
                verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked, onCheckedChange = { ui.set(binding, it) })
                Text(label, style = type.bodyMedium)
            }
        }
        AnswerKind.SELECT -> {
            if (label.isNotEmpty()) Text(label, style = type.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                p.optJSONArray("options")?.objects()?.take(100)?.forEach { item ->
                    val option = item.opt("value")
                    if (option is String || option is Number || option is Boolean) {
                        FilterChip(value == option, onClick = { ui.set(binding, option) },
                            label = { Text(item.string("label") ?: option.toString()) })
                    }
                }
            }
        }
        AnswerKind.RANGE -> {
            val min = p.optDouble("min", 0.0)
            val max = p.optDouble("max", 100.0)
            val step = p.optDouble("step", 1.0)
            if (min.isFinite() && max.isFinite() && step.isFinite() && max > min && step > 0 &&
                max - min <= 1e12 && (max - min) / step <= 1e9) {
                val number = (value as? Number)?.toDouble()?.takeIf { it.isFinite() }?.coerceIn(min, max) ?: min
                Text(label + "  " + java.math.BigDecimal.valueOf(number).stripTrailingZeros().toPlainString() +
                    ui.label(p.opt("suffix")), style = type.labelLarge)
                Slider(((number - min) / (max - min)).toFloat(), { fraction ->
                    val rounded = kotlin.math.round(fraction * (max - min) / step) * step + min
                    ui.set(binding, rounded.coerceIn(min, max))
                })
            } else Unavailable()
        }
        AnswerKind.INPUT -> {
            val kind = p.string("type")
            if (kind !in setOf(null, "number", "text", "date", "textarea") ||
                listOf("isSecret", "password", "sensitive", "writeOnly").any { p.optBoolean(it) }) Unavailable()
            else {
                val local = value?.toString().orEmpty()
                OutlinedTextField(local, { change ->
                    if (change.length <= 16000) {
                        ui.set(binding, change)
                    }
                }, Modifier.fillMaxWidth(), label = { Text(label) }, placeholder = { Text(ui.label(p.opt("placeholder"))) },
                    singleLine = kind != "textarea", maxLines = if (kind == "textarea") 5 else 1)
            }
        }
        AnswerKind.IMAGE,
        AnswerKind.VIDEO,
        AnswerKind.AUDIO,
        AnswerKind.SVG,
        AnswerKind.ANNOTATE -> {
            val rawSrc = p.opt("src")
            val resolvedSrc = ui.resolve(rawSrc)
            val alt = ui.label(p.opt("alt") ?: if (node.kind == "svg" || node.kind == "annotate") p.opt("label") else null)
            val caption = ui.label(p.opt("caption"))
            val marks = remember(node.kind, value) {
                if (node.kind == "annotate") parseAnnotateMarks(value) else emptyList()
            }
            val interactiveAnnotate = node.kind == "annotate" && (p.has("bind") || p.has("tools"))
            AnswerMediaNode(
                node = node,
                rawSrc = rawSrc,
                resolvedSrc = resolvedSrc,
                alt = alt,
                caption = caption,
                marks = marks,
                isInteractiveAnnotate = interactiveAnnotate,
                media = ui.media,
                mediaKey = ui.mediaKey
            )
        }
        AnswerKind.BUTTON -> CardAction(node, ui)
    }
}

@Composable
private fun CardGraphic(kind: String, props: JSONObject) {
    val supported = if (kind == "table") drawCardTable(props) else drawCardChart(props)
    if (!supported) Unavailable()
}

@Composable
private fun CardAction(node: AnswerNode, ui: CardUi) {
    val p = node.props
    val title = ui.label(p.opt("label"))
    val set = p.optJSONObject("set")
    val text = (ui.resolve(p.opt("send")) as? String)?.trim()
    when {
        p.has("call") || p.has("open") || title.isBlank() || set != null && p.has("send") -> Unavailable()
        set != null -> OutlinedButton(onClick = {
            val changes = set.keys().asSequence().take(100).map { it to ui.resolve(set.opt(it)) }.toList()
            changes.forEach { (name, value) -> if (value != null) ui.set(name, value) }
        }) { Text(title) }
        text != null && text.isNotBlank() && text.length <= 16000 -> {
            Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val accepted = ui.sent(text)
            Button(onClick = { ui.confirm(text) }, enabled = ui.enabled && !accepted) {
                Text(if (accepted) tr(R.string.card_submitted) else title)
            }
        }
        else -> Unavailable()
    }
}
