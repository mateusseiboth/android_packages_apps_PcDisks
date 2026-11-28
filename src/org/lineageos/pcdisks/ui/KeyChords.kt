package org.lineageos.pcdisks.ui

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import org.lineageos.pcdisks.core.KeyChord

/** Names of the keys the shortcut table (core Shortcuts) uses. */
private val KEY_NAMES: Map<Key, String> = mapOf(
    Key.E to "E", Key.F to "F", Key.M to "M", Key.N to "N", Key.O to "O", Key.R to "R", Key.T to "T",
    Key.One to "1", Key.Two to "2", Key.Slash to "Slash",
    Key.F1 to "F1", Key.F2 to "F2", Key.F5 to "F5",
    Key.Enter to "Enter", Key.NumPadEnter to "Enter", Key.Delete to "Delete", Key.Escape to "Escape",
    Key.DirectionLeft to "Left", Key.DirectionRight to "Right", Key.DirectionUp to "Up", Key.DirectionDown to "Down",
)

fun KeyEvent.toChord(): KeyChord? {
    val name = KEY_NAMES[key] ?: return null
    return KeyChord(name, ctrl = isCtrlPressed, shift = isShiftPressed, alt = isAltPressed)
}
