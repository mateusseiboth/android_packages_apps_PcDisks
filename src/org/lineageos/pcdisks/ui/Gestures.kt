package org.lineageos.pcdisks.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.IntOffset

/** A right click on a control; [onSecondary] gets the click's position in the window, for the context menu. */
@Composable
fun Modifier.onSecondaryClick(onSecondary: (IntOffset) -> Unit): Modifier {
    val current by rememberUpdatedState(onSecondary)
    val origin = remember { mutableStateOf(Offset.Zero) }
    return onGloballyPositioned { origin.value = it.positionInRoot() }.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull()?.takeIf { event.type == PointerEventType.Press } ?: continue
                if (!event.buttons.isSecondaryPressed) continue
                change.consume()
                val at = origin.value + change.position
                current(IntOffset(at.x.toInt(), at.y.toInt()))
            }
        }
    }
}
