package org.lineageos.pcdisks.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Label
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.util.Locale
import org.lineageos.pcdisks.DisksDialog
import org.lineageos.pcdisks.DisksViewModel
import org.lineageos.pcdisks.R
import org.lineageos.pcdisks.errorText
import org.lineageos.pcdisks.core.Disk
import org.lineageos.pcdisks.core.EraseMode
import org.lineageos.pcdisks.core.DisksCommand
import org.lineageos.pcdisks.core.FormatKind
import org.lineageos.pcdisks.core.FreeSpace
import org.lineageos.pcdisks.core.LabelRules
import org.lineageos.pcdisks.core.Partition
import org.lineageos.pcdisks.core.Shortcuts
import org.lineageos.pcdisks.core.Sizes
import org.lineageos.pcdisks.core.TableKind
import org.lineageos.pcdisks.core.Warning
import org.lineageos.pcdisks.core.Warnings

/** Every dialog of the window, by kind. */
private val DIALOGS: Map<Class<out DisksDialog>, @Composable (DisksViewModel, DisksDialog) -> Unit> = mapOf(
    DisksDialog.Format::class.java to { vm, d -> FormatDialog(vm, (d as DisksDialog.Format).partition) },
    DisksDialog.Label::class.java to { vm, d -> LabelDialog(vm, (d as DisksDialog.Label).partition) },
    DisksDialog.Create::class.java to { vm, d -> CreateDialog(vm, (d as DisksDialog.Create).free) },
    DisksDialog.EraseDisk::class.java to { vm, d -> EraseDiskDialog(vm, (d as DisksDialog.EraseDisk).disk) },
    DisksDialog.EditPartition::class.java to { vm, d -> EditPartitionDialog(vm, (d as DisksDialog.EditPartition).partition) },
    DisksDialog.Resize::class.java to { vm, d -> ResizeDialog(vm, (d as DisksDialog.Resize).partition) },
    DisksDialog.CheckDone::class.java to { vm, d -> CheckDoneDialog(vm, d as DisksDialog.CheckDone) },
    DisksDialog.Ownership::class.java to { vm, d -> OwnershipDialog(vm, (d as DisksDialog.Ownership).partition) },
    DisksDialog.Options::class.java to { vm, d -> OptionsDialog(vm, (d as DisksDialog.Options).partition) },
    DisksDialog.Unlock::class.java to { vm, d -> UnlockDialog(vm, (d as DisksDialog.Unlock).partition) },
    DisksDialog.ChangePassphrase::class.java to { vm, d -> PassphraseDialog(vm, (d as DisksDialog.ChangePassphrase).partition) },
    DisksDialog.ConfirmRestore::class.java to { vm, d -> ConfirmRestoreDialog(vm, d as DisksDialog.ConfirmRestore) },
    DisksDialog.Benchmark::class.java to { vm, d -> BenchmarkDialog(vm, (d as DisksDialog.Benchmark).target) },
    DisksDialog.Power::class.java to { vm, d -> PowerDialog(vm, (d as DisksDialog.Power).disk) },
    DisksDialog.ConfirmPowerOff::class.java to { vm, d -> ConfirmPowerOffDialog(vm, (d as DisksDialog.ConfirmPowerOff).disk) },
    DisksDialog.AttachImage::class.java to { vm, _ -> AttachImageDialog(vm) },
    DisksDialog.ConfirmRepair::class.java to { vm, d -> ConfirmRepairDialog(vm, (d as DisksDialog.ConfirmRepair).partition) },
    DisksDialog.ConfirmDelete::class.java to { vm, d -> ConfirmDeleteDialog(vm, (d as DisksDialog.ConfirmDelete).partition) },
    DisksDialog.Shortcuts::class.java to { vm, _ -> ShortcutsDialog(vm) },
)

@Composable
fun DisksDialogs(vm: DisksViewModel) {
    val dialog = vm.dialog ?: return
    DIALOGS.getValue(dialog.javaClass)(vm, dialog)
}

// Pieces.

@Composable
internal fun DangerConfirm(text: Int, enabled: Boolean = true, onClick: () -> Unit) {
    Button(
        onClick = onClick, enabled = enabled,
        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
    ) { Text(stringResource(text)) }
}

@Composable
internal fun CancelButton(vm: DisksViewModel) {
    TextButton(onClick = { vm.closeDialog() }) { Text(stringResource(R.string.action_cancel)) }
}

/** The red box that says what will be erased. */
@Composable
internal fun EraseWarning(text: String, warnings: List<Warning>) {
    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(14.dp)) {
            Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(text, color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodyMedium)
                warnings.forEach {
                    Text(stringResource(WARNING_TEXTS.getValue(it)), color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun FormatChoices(kinds: List<FormatKind>, selected: FormatKind, onSelect: (FormatKind) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        kinds.forEach { kind ->
            ChoiceRow(kind, selected, stringResource(FORMAT_NAMES.getValue(kind)), stringResource(FORMAT_HINTS.getValue(kind)), onSelect = onSelect)
        }
    }
}

@Composable
private fun LabelField(fs: String, label: String, onChange: (String) -> Unit, onSubmit: () -> Unit, focus: FocusRequester? = null) {
    val error = LabelRules.check(fs, label)
    OutlinedTextField(
        value = label,
        onValueChange = onChange,
        label = { Text(stringResource(R.string.field_label)) },
        singleLine = true,
        isError = error != null,
        supportingText = {
            Text(error?.let { stringResource(errorText(it)) } ?: stringResource(R.string.field_label_hint, LabelRules.maxLength(fs)))
        },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { if (error == null) onSubmit() }),
        modifier = Modifier.fillMaxWidth().let { m -> focus?.let { m.focusRequester(it) } ?: m },
    )
}

/** USB sticks and memory cards are best as exFAT; internal disks as ext4. */
private fun defaultFormat(disk: Disk?, p: Partition?): FormatKind =
    FormatKind.fromWire(p?.fs) ?: FormatKind.EXFAT.takeIf { disk?.isRemovable == true } ?: FormatKind.EXT4

// Format.

/** The formats the system has tools for; LUKS (with ext4 inside) only for an existing partition. */
private fun availableFormats(vm: DisksViewModel, withLuks: Boolean): List<FormatKind> = FormatKind.entries.filter { kind ->
    kind.wire in vm.snapshot.formats || (kind == FormatKind.LUKS && withLuks && FormatKind.EXT4.wire in vm.snapshot.formats)
}

/** A LUKS volume is labeled through the ext4 inside it. */
private fun labelFs(kind: FormatKind): String = kind.wire.takeUnless { kind == FormatKind.LUKS } ?: FormatKind.EXT4.wire

@Composable
private fun FormatDialog(vm: DisksViewModel, p: Partition) {
    val context = LocalContext.current
    val locale = currentLocale()
    val disk = vm.diskOf(p) ?: return
    val kinds = availableFormats(vm, withLuks = !p.isInner)
    var kind by remember { mutableStateOf(defaultFormat(disk, p).takeIf { it in kinds } ?: kinds.firstOrNull() ?: FormatKind.EXT4) }
    var label by remember { mutableStateOf(p.label) }
    var passphrase by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    val needsPassphrase = kind == FormatKind.LUKS
    val isValid = LabelRules.check(labelFs(kind), label) == null && (!needsPassphrase || (passphrase.isNotEmpty() && passphrase == again))
    val submit = { if (isValid) vm.format(p, kind, label, passphrase) }
    AlertDialog(
        onDismissRequest = { vm.closeDialog() },
        icon = { DialogIcon(Icons.Outlined.CleaningServices, isDanger = true) },
        title = { Text(stringResource(R.string.format_title, partitionTitle(context, p)), fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                EraseWarning(
                    stringResource(R.string.format_warning, partitionFullName(context, p, locale), diskFullName(context, disk)),
                    Warnings.forPartition(p, disk),
                )
                FormatChoices(kinds, kind) { kind = it }
                LabelField(labelFs(kind), label, { label = it }, submit)
                if (needsPassphrase) PassphraseFields(passphrase, again, { passphrase = it }, { again = it })
            }
        },
        confirmButton = { DangerConfirm(R.string.action_format, isValid) { submit() } },
        dismissButton = { CancelButton(vm) },
    )
}

// Label.

@Composable
private fun LabelDialog(vm: DisksViewModel, p: Partition) {
    val context = LocalContext.current
    var label by remember { mutableStateOf(p.label) }
    val focus = remember { FocusRequester() }
    val isValid = LabelRules.check(p.fs, label) == null
    val submit = { if (isValid) vm.setLabel(p, label) }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    AlertDialog(
        onDismissRequest = { vm.closeDialog() },
        icon = { DialogIcon(Icons.AutoMirrored.Outlined.Label) },
        title = { Text(stringResource(R.string.label_title), fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.label_text, partitionFullName(context, p, currentLocale())), style = MaterialTheme.typography.bodyMedium)
                LabelField(p.fs, label, { label = it }, submit, focus)
            }
        },
        confirmButton = { Button(onClick = { submit() }, enabled = isValid) { Text(stringResource(R.string.action_save)) } },
        dismissButton = { CancelButton(vm) },
    )
}

// Create.

private val SIZE_UNITS: List<Pair<Int, Long>> = listOf(R.string.unit_mb to 1_000_000L, R.string.unit_gb to 1_000_000_000L)

private fun formatAmount(bytes: Long, unit: Long): String = String.format(Locale.ROOT, "%.1f", bytes.toDouble() / unit).removeSuffix(".0")

@Composable
private fun CreateDialog(vm: DisksViewModel, free: FreeSpace) {
    val context = LocalContext.current
    val disk = vm.snapshot.disk(free.disk) ?: return
    var unit by remember { mutableStateOf(SIZE_UNITS.last().second) }
    var amount by remember { mutableStateOf(formatAmount(free.size, unit)) }
    var kind by remember { mutableStateOf(defaultFormat(disk, null)) }
    var label by remember { mutableStateOf("") }
    val wanted = Sizes.parse(amount, unit)
    val size = wanted?.let { Sizes.fitPartition(it, free) }
    val isSizeValid = wanted != null && size != null && size >= Sizes.MIB && wanted <= free.size + unit
    val isValid = isSizeValid && LabelRules.check(kind.wire, label) == null
    val submit = { if (isValid) size?.let { vm.create(free, it, kind, label) } }
    AlertDialog(
        onDismissRequest = { vm.closeDialog() },
        icon = { DialogIcon(Icons.Outlined.AddCircleOutline) },
        title = { Text(stringResource(R.string.create_title), fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).widthIn(min = 420.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.create_text, sizeText(free.size), diskFullName(context, disk)), style = MaterialTheme.typography.bodyMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = amount, onValueChange = { amount = it }, singleLine = true,
                        label = { Text(stringResource(R.string.field_size)) }, isError = !isSizeValid,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    SIZE_UNITS.forEach { (name, bytes) ->
                        FilterChip(selected = unit == bytes, onClick = {
                            amount = formatAmount(Sizes.parse(amount, unit) ?: free.size, bytes)
                            unit = bytes
                        }, label = { Text(stringResource(name)) }, modifier = Modifier.padding(start = 4.dp))
                    }
                }
                Slider(
                    value = ((size ?: 0L).toFloat() / free.size).coerceIn(0f, 1f),
                    onValueChange = { amount = formatAmount((it * free.size).toLong(), unit) },
                )
                FormatChoices(availableFormats(vm, withLuks = false), kind) { kind = it }
                LabelField(kind.wire, label, { label = it }, submit)
            }
        },
        confirmButton = { Button(onClick = { submit() }, enabled = isValid) { Text(stringResource(R.string.action_create_short)) } },
        dismissButton = { CancelButton(vm) },
    )
}

// New table.

/** MBR addresses at most 2^32 blocks. */
internal fun fitsMbr(disk: Disk): Boolean = disk.size / maxOf(disk.blockSize, 512) < (1L shl 32)

private val TABLE_HINTS: Map<TableKind, Int> = mapOf(
    TableKind.GPT to R.string.table_hint_gpt, TableKind.MBR to R.string.table_hint_mbr, TableKind.NONE to R.string.table_hint_none,
)

private val ERASE_HINTS: Map<EraseMode, Pair<Int, Int>> = mapOf(
    EraseMode.QUICK to (R.string.erase_quick to R.string.erase_quick_hint),
    EraseMode.ZEROS to (R.string.erase_zeros to R.string.erase_zeros_hint),
)

/** A choice: a rounded row with a radio button, tinted while selected and under the pointer. */
@Composable
private fun <T> ChoiceRow(value: T, selected: T, title: String, hint: String, enabled: Boolean = true, onSelect: (T) -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val isHovered by interaction.collectIsHoveredAsState()
    Row(
        Modifier.fillMaxWidth().clip(RowShape).background(hoverColor(isHovered && enabled, value == selected))
            .hoverable(interaction)
            .clickable(enabled = enabled) { onSelect(value) }
            .padding(end = 12.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = value == selected, onClick = { onSelect(value) }, enabled = enabled)
        Column {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Format disk: erase quickly or with zeros, then GPT, MBR or no table. */
@Composable
private fun EraseDiskDialog(vm: DisksViewModel, name: String) {
    val context = LocalContext.current
    val disk = vm.snapshot.disk(name) ?: return
    var mode by remember { mutableStateOf(EraseMode.QUICK) }
    var table by remember { mutableStateOf(TableKind.GPT) }
    AlertDialog(
        onDismissRequest = { vm.closeDialog() },
        icon = { DialogIcon(Icons.Outlined.DeleteForever, isDanger = true) },
        title = { Text(stringResource(R.string.erase_title, diskTitle(context, disk)), fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                EraseWarning(stringResource(R.string.table_warning, diskFullName(context, disk)), Warnings.forDisk(disk, vm.snapshot))
                Text(stringResource(R.string.erase_how), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                ERASE_HINTS.forEach { (value, texts) -> ChoiceRow(value, mode, stringResource(texts.first), stringResource(texts.second)) { mode = it } }
                Text(stringResource(R.string.erase_table), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                TABLE_HINTS.forEach { (value, hint) ->
                    ChoiceRow(value, table, stringResource(TABLE_NAMES.getValue(value)), stringResource(hint), value != TableKind.MBR || fitsMbr(disk)) { table = it }
                }
            }
        },
        confirmButton = { DangerConfirm(R.string.action_erase_disk) { vm.erase(name, mode, table) } },
        dismissButton = { CancelButton(vm) },
    )
}

// Delete.

@Composable
private fun ConfirmDeleteDialog(vm: DisksViewModel, p: Partition) {
    val context = LocalContext.current
    val disk = vm.diskOf(p) ?: return
    AlertDialog(
        onDismissRequest = { vm.closeDialog() },
        icon = { DialogIcon(Icons.Outlined.Delete, isDanger = true) },
        title = { Text(stringResource(R.string.delete_title), fontWeight = FontWeight.SemiBold) },
        text = {
            EraseWarning(
                stringResource(R.string.delete_warning, partitionFullName(context, p, currentLocale()), diskFullName(context, disk)),
                Warnings.forPartition(p, disk),
            )
        },
        confirmButton = { DangerConfirm(R.string.action_delete) { vm.delete(p) } },
        dismissButton = { CancelButton(vm) },
    )
}

// Shortcuts.

/** A shortcut drawn as a keyboard key. */
@Composable
private fun KeyCap(text: String) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelLarge,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

private val COMMAND_NAMES: Map<DisksCommand, Int> = mapOf(
    DisksCommand.REFRESH to R.string.action_refresh, DisksCommand.OPEN to R.string.action_open,
    DisksCommand.MOUNT to R.string.action_mount, DisksCommand.UNMOUNT to R.string.action_unmount,
    DisksCommand.FORMAT to R.string.action_format, DisksCommand.LABEL to R.string.action_label,
    DisksCommand.DELETE to R.string.action_delete, DisksCommand.CREATE to R.string.action_create,
    DisksCommand.NEW_TABLE to R.string.action_new_table, DisksCommand.NEXT_SEGMENT to R.string.shortcut_next_segment,
    DisksCommand.PREVIOUS_SEGMENT to R.string.shortcut_previous_segment, DisksCommand.NEXT_DISK to R.string.shortcut_next_disk,
    DisksCommand.PREVIOUS_DISK to R.string.shortcut_previous_disk, DisksCommand.SHOW_PARTITIONS to R.string.pane_partitions,
    DisksCommand.SHOW_HEALTH to R.string.pane_health, DisksCommand.SHORTCUTS to R.string.action_shortcuts,
)

@Composable
private fun ShortcutsDialog(vm: DisksViewModel) {
    AlertDialog(
        onDismissRequest = { vm.closeDialog() },
        icon = { DialogIcon(Icons.Outlined.Keyboard) },
        title = { Text(stringResource(R.string.action_shortcuts), fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                COMMAND_NAMES.forEach { (command, name) ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(name), modifier = Modifier.weight(1f))
                        Shortcuts.keysOf(command)?.let { KeyCap(it) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { vm.closeDialog() }) { Text(stringResource(R.string.action_close)) } },
    )
}
