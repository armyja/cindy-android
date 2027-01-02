package dev.armyja.cindylite.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr

@Composable
internal fun WorkbenchAdd(label: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(Icons.Rounded.AddCircle, label, Modifier.size(26.dp), tint = MaterialTheme.colorScheme.primary)
    }
}

/**
 * null shows the original toolbar, "" keeps the field open. Only a deliberate
 * search tap opens the keyboard, never restoring results or switching panes.
 */
@Composable
internal fun WorkbenchSearch(
    query: String?, hint: String, change: (String?) -> Unit,
    searchLabel: String = hint, detailVisible: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
    searchActions: @Composable RowScope.() -> Unit = {},
    leading: @Composable () -> Unit
) {
    val manager = LocalFocusManager.current
    val focus = remember { FocusRequester() }
    var requestFocus by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    val cancel = {
        if (focused) manager.clearFocus()
        change(null)
    }
    BackHandler(query != null && (!detailVisible || focused), onBack = cancel)
    Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 2.dp)
        .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        if (query == null) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) { leading() }
            IconButton(onClick = { requestFocus = true; change("") }) {
                Icon(Icons.Rounded.Search, searchLabel, Modifier.size(22.dp))
            }
            actions()
        } else {
            val colors = MaterialTheme.colorScheme
            val style = MaterialTheme.typography.bodyMedium
            val keyboard = LocalSoftwareKeyboardController.current
            BasicTextField(query, { change(it) }, Modifier.weight(1f).focusRequester(focus)
                .onFocusChanged { focused = it.isFocused }.semantics { contentDescription = hint },
                singleLine = true, textStyle = style.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { manager.clearFocus() })
            ) { field ->
                Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                    Row(Modifier.fillMaxWidth().background(colors.surfaceVariant, CircleShape)
                        .heightIn(min = 40.dp).padding(start = 13.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Search, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                        Box(Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 5.dp)) {
                            if (query.isEmpty()) Text(hint, style = style, color = colors.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            field()
                        }
                        if (query.isNotEmpty()) IconButton(onClick = {
                            change("")
                            focus.requestFocus()
                            keyboard?.show()
                        }, modifier = Modifier.size(38.dp)) {
                            Icon(Icons.Rounded.Close, tr(R.string.search_clear), Modifier.size(18.dp))
                        }
                    }
                }
            }
            searchActions()
            TextButton(onClick = cancel) { Text(tr(R.string.wb_cancel)) }
            LaunchedEffect(requestFocus) {
                if (requestFocus) {
                    focus.requestFocus()
                    requestFocus = false
                }
            }
        }
    }
}
