package dev.armyja.cindylite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

// A dialog or popup receives its own AndroidComposeView. Capture the parent density before
// crossing the window boundary so text follows LiteTheme, even inside a nested confirmation.
@Composable
internal fun LiteDialog(
    onDismissRequest: () -> Unit,
    properties: DialogProperties,
    content: @Composable () -> Unit
) {
    val density = LocalDensity.current
    Dialog(onDismissRequest, properties) {
        CompositionLocalProvider(LocalDensity provides density, content = content)
    }
}

@Composable
internal fun LiteAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: @Composable () -> Unit,
    containerColor: Color = AlertDialogDefaults.containerColor
) {
    val density = LocalDensity.current
    AlertDialog(
        onDismissRequest = onDismissRequest, containerColor = containerColor,
        title = title?.let { slot -> { CompositionLocalProvider(LocalDensity provides density, content = slot) } },
        text = { CompositionLocalProvider(LocalDensity provides density, content = text) },
        dismissButton = dismissButton?.let { slot ->
            { CompositionLocalProvider(LocalDensity provides density, content = slot) }
        },
        confirmButton = { CompositionLocalProvider(LocalDensity provides density, content = confirmButton) }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LiteModalBottomSheet(
    onDismissRequest: () -> Unit,
    sheetState: SheetState = rememberModalBottomSheetState(),
    containerColor: Color = BottomSheetDefaults.ContainerColor,
    dragHandle: (@Composable () -> Unit)? = { BottomSheetDefaults.DragHandle() },
    content: @Composable ColumnScope.() -> Unit
) {
    val density = LocalDensity.current
    ModalBottomSheet(onDismissRequest = onDismissRequest, sheetState = sheetState,
        containerColor = containerColor, dragHandle = dragHandle) {
        CompositionLocalProvider(LocalDensity provides density) { content() }
    }
}

@Composable
internal fun LiteDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape = MenuDefaults.shape,
    containerColor: Color = MenuDefaults.containerColor,
    content: @Composable ColumnScope.() -> Unit
) {
    val density = LocalDensity.current
    DropdownMenu(expanded = expanded, onDismissRequest = onDismissRequest, modifier = modifier,
        shape = shape, containerColor = containerColor) {
        CompositionLocalProvider(LocalDensity provides density) { content() }
    }
}

/**
 * Back navigates the form before it can dismiss the window. A ModalBottomSheet
 * would hide first, leaving a transparent modal layer when we keep a dirty form.
 * The header stays in place while server content changes or the user scrolls.
 */
@Composable
internal fun BuddyFormSheet(onBack: () -> Unit, content: @Composable () -> Unit) {
    LiteDialog(onBack, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.BottomCenter) {
            Box(Modifier.matchParentSize().clickable(interactionSource = null, indication = null, onClick = onBack)
                .clearAndSetSemantics { })
            Surface(
                modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth().heightIn(max = 688.dp).fillMaxHeight(.88f),
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                color = MaterialTheme.colorScheme.surface,
                content = content
            )
        }
    }
}
