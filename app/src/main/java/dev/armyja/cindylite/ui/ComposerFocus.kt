package dev.armyja.cindylite.ui

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController

/** Scoped to one conversation pane. Observe, never consume, so links and selection still work. */
internal class ComposerFocus {
    var focused = false
    var inside = false
}

internal fun Modifier.composerEditor(guard: ComposerFocus): Modifier = onFocusChanged { guard.focused = it.hasFocus }.focusGroup()
    .pointerInput(guard) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            guard.inside = true
        }
    }

@Composable
internal fun Modifier.composerPane(guard: ComposerFocus): Modifier {
    val manager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    return pointerInput(guard, manager, keyboard) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            guard.inside = false
            if (!guard.focused) return@awaitEachGesture
            // Initial visits the parent first. The editor marks its own hit on the same pass.
            awaitPointerEvent(PointerEventPass.Final)
            if (guard.inside) return@awaitEachGesture
            while (guard.focused) {
                val event = awaitPointerEvent(PointerEventPass.Final)
                val change = event.changes.singleOrNull() ?: break
                if (change.id != down.id ||
                    change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis ||
                    (change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                if (!change.pressed) {
                    if (guard.focused) {
                        manager.clearFocus()
                        keyboard?.hide()
                    }
                    break
                }
            }
        }
    }
}
