package org.lineageos.pcdisks.core

enum class DisksCommand {
    REFRESH, OPEN, MOUNT, UNMOUNT, FORMAT, LABEL, DELETE, CREATE, NEW_TABLE,
    NEXT_SEGMENT, PREVIOUS_SEGMENT, NEXT_DISK, PREVIOUS_DISK, SHOW_PARTITIONS, SHOW_HEALTH, SHORTCUTS, ESCAPE,
}

/** A key with its modifiers; [key] is the key's name ("F5", "Enter", "Left"). */
data class KeyChord(val key: String, val ctrl: Boolean = false, val shift: Boolean = false, val alt: Boolean = false)

object Shortcuts {
    val COMMANDS: Map<KeyChord, DisksCommand> = mapOf(
        KeyChord("F5") to DisksCommand.REFRESH,
        KeyChord("R", ctrl = true) to DisksCommand.REFRESH,
        KeyChord("Enter") to DisksCommand.OPEN,
        KeyChord("O", ctrl = true) to DisksCommand.OPEN,
        KeyChord("M", ctrl = true) to DisksCommand.MOUNT,
        KeyChord("E", ctrl = true) to DisksCommand.UNMOUNT,
        KeyChord("F", ctrl = true, shift = true) to DisksCommand.FORMAT,
        KeyChord("F2") to DisksCommand.LABEL,
        KeyChord("Delete") to DisksCommand.DELETE,
        KeyChord("N", ctrl = true) to DisksCommand.CREATE,
        KeyChord("T", ctrl = true, shift = true) to DisksCommand.NEW_TABLE,
        KeyChord("Right") to DisksCommand.NEXT_SEGMENT,
        KeyChord("Left") to DisksCommand.PREVIOUS_SEGMENT,
        KeyChord("Down") to DisksCommand.NEXT_DISK,
        KeyChord("Up") to DisksCommand.PREVIOUS_DISK,
        KeyChord("1", ctrl = true) to DisksCommand.SHOW_PARTITIONS,
        KeyChord("2", ctrl = true) to DisksCommand.SHOW_HEALTH,
        KeyChord("Slash", ctrl = true) to DisksCommand.SHORTCUTS,
        KeyChord("F1") to DisksCommand.SHORTCUTS,
        KeyChord("Escape") to DisksCommand.ESCAPE,
    )

    /** The keys shown in menus and in the shortcuts window, first chord of each command. */
    fun keysOf(command: DisksCommand): String? = COMMANDS.entries.firstOrNull { it.value == command }?.key?.let(::describe)

    fun describe(chord: KeyChord): String =
        listOfNotNull("Ctrl".takeIf { chord.ctrl }, "Shift".takeIf { chord.shift }, "Alt".takeIf { chord.alt }, KEY_LABELS[chord.key] ?: chord.key)
            .joinToString("+")

    private val KEY_LABELS = mapOf("Slash" to "/", "Left" to "←", "Right" to "→", "Up" to "↑", "Down" to "↓")

    /** Only keys with Ctrl, Alt or a function key act while a text field has the keyboard. */
    fun commandFor(chord: KeyChord, typing: Boolean): DisksCommand? {
        val command = COMMANDS[chord] ?: return null
        val isFieldKey = !chord.ctrl && !chord.alt && !chord.key.startsWith("F")
        return command.takeUnless { typing && (isFieldKey || chord.key == "Escape") }
    }
}
