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
    private var focused = false
    private var inside = false

    fun editor(): Modifier = Modifier.onFocusChanged { focused = it.hasFocus }.focusGroup()
        .pointerInput(this) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                inside = true
            }
        }

    @Composable
    fun pane(): Modifier {
        val manager = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        return Modifier.pointerInput(this, manager, keyboard) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                inside = false
                if (!focused) return@awaitEachGesture
                // Initial visits the parent first. The editor marks its own hit on the same pass.
                awaitPointerEvent(PointerEventPass.Final)
                if (inside) return@awaitEachGesture
                while (focused) {
                    val event = awaitPointerEvent(PointerEventPass.Final)
                    val change = event.changes.singleOrNull() ?: break
                    if (change.id != down.id ||
                        change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis ||
                        (change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                    if (!change.pressed) {
                        if (focused) {
                            manager.clearFocus()
                            keyboard?.hide()
                        }
                        break
                    }
                }
            }
        }
    }
}
