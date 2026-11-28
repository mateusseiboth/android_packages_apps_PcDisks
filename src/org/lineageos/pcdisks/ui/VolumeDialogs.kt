package org.lineageos.pcdisks.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.util.Locale
import org.lineageos.pcdisks.DisksDialog
import org.lineageos.pcdisks.DisksViewModel
import org.lineageos.pcdisks.R
import org.lineageos.pcdisks.Target
import org.lineageos.pcdisks.core.BenchSample
import org.lineageos.pcdisks.core.CheckResult
import org.lineageos.pcdisks.core.DiskAction
import org.lineageos.pcdisks.core.MountOptions
import org.lineageos.pcdisks.core.PartFlag
import org.lineageos.pcdisks.core.PartFlags
import org.lineageos.pcdisks.core.PartTypes
import org.lineageos.pcdisks.core.Partition
import org.lineageos.pcdisks.core.PartitionAction
import org.lineageos.pcdisks.core.PowerChoices
import org.lineageos.pcdisks.core.Sizes
import org.lineageos.pcdisks.core.TableKind
import org.lineageos.pcdisks.core.Warnings

@Composable
private fun CheckRow(text: Int, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { onChange(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange, enabled = enabled)
        Text(stringResource(text), style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun SecretField(value: String, label: Int, onChange: (String) -> Unit, isError: Boolean = false) {
    OutlinedTextField(
        value = value, onValueChange = onChange, singleLine = true, isError = isError,
        label = { Text(stringResource(label)) }, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
fun PassphraseFields(passphrase: String, again: String, onPassphrase: (String) -> Unit, onAgain: (String) -> Unit) {
    SecretField(passphrase, R.string.field_passphrase, onPassphrase)
    SecretField(again, R.string.field_passphrase_again, onAgain, isError = again.isNotEmpty() && again != passphrase)
    Text(stringResource(R.string.passphrase_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun SimpleDialog(vm: DisksViewModel, title: String, confirm: @Composable () -> Unit, content: @Composable () -> Unit) {
    AlertDialog(
        onDismissRequest = { vm.closeDialog() },
        title = { Text(title) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() } },
        confirmButton = confirm,
        dismissButton = { CancelButton(vm) },
    )
}

// Edit partition.

/** The flags each table offers: GPT attribute bits, or the MBR active flag. */
private val GPT_FLAGS: List<Pair<PartFlag, Int>> = listOf(
    PartFlag.REQUIRED to R.string.flag_required, PartFlag.LEGACY_BOOT to R.string.flag_legacy_boot,
    PartFlag.HIDDEN to R.string.flag_hidden, PartFlag.NO_AUTOMOUNT to R.string.flag_no_automount,
)

@Composable
fun EditPartitionDialog(vm: DisksViewModel, p: Partition) {
    val context = LocalContext.current
    val isGpt = vm.diskOf(p)?.table == TableKind.GPT
    val choices = if (isGpt) PartTypes.gptChoices else PartTypes.mbrChoices
    var type by remember { mutableStateOf(choices.firstOrNull { it.first.equals(p.type, ignoreCase = true) }?.first ?: p.type) }
    var name by remember { mutableStateOf(p.partName) }
    var attrs by remember { mutableStateOf(p.attrs) }
    var isBoot by remember { mutableStateOf(p.isBoot) }
    var isOpen by remember { mutableStateOf(false) }
    SimpleDialog(vm, stringResource(R.string.edit_title), confirm = {
        Button(onClick = { vm.edit(p, type, name.takeIf { isGpt }, attrs.takeIf { isGpt }, isBoot.takeUnless { isGpt }) }) {
            Text(stringResource(R.string.action_save))
        }
    }) {
        Text(stringResource(R.string.edit_text, partitionFullName(context, p, currentLocale())), style = MaterialTheme.typography.bodyMedium)
        Box {
            OutlinedButton(onClick = { isOpen = true }, modifier = Modifier.fillMaxWidth()) { Text(partTypeName(context, type)) }
            DropdownMenu(expanded = isOpen, onDismissRequest = { isOpen = false }) {
                choices.forEach { (value, _) ->
                    DropdownMenuItem(text = { Text(partTypeName(context, value)) }, onClick = {
                        type = value
                        isOpen = false
                    })
                }
            }
        }
        if (isGpt) {
            OutlinedTextField(name, { name = it.take(36) }, label = { Text(stringResource(R.string.row_part_name)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            GPT_FLAGS.forEach { (flag, text) -> CheckRow(text, PartFlags.has(attrs, flag)) { attrs = PartFlags.with(attrs, flag, it) } }
        } else {
            CheckRow(R.string.flag_boot, isBoot) { isBoot = it }
        }
    }
}

// Resize.

@Composable
fun ResizeDialog(vm: DisksViewModel, p: Partition) {
    val context = LocalContext.current
    val limits = vm.resizeLimits
    var size by remember(limits) { mutableStateOf(p.size) }
    SimpleDialog(vm, stringResource(R.string.resize_title), confirm = {
        Button(onClick = { vm.resize(p, size) }, enabled = limits != null && size != p.size) { Text(stringResource(R.string.action_resize_short)) }
    }) {
        if (limits == null) return@SimpleDialog Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        Text(stringResource(R.string.resize_text, partitionFullName(context, p, currentLocale())), style = MaterialTheme.typography.bodyMedium)
        Text(sizeText(size), style = MaterialTheme.typography.headlineSmall)
        val span = (limits.max - limits.min).coerceAtLeast(1)
        Slider(
            value = ((size - limits.min).toFloat() / span).coerceIn(0f, 1f),
            onValueChange = { size = (limits.min + (it * span).toLong()) / Sizes.MIB * Sizes.MIB },
            enabled = limits.max > limits.min,
        )
        Row {
            Text(stringResource(R.string.resize_min, sizeText(limits.min)), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            Text(stringResource(R.string.resize_max, sizeText(limits.max)), style = MaterialTheme.typography.bodySmall)
        }
        if (limits.min == limits.max || limits.min >= p.size) Text(stringResource(R.string.resize_grow_only), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.resize_backup), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// Check and repair.

private val CHECK_TEXTS: Map<CheckResult, Int> = mapOf(
    CheckResult.CLEAN to R.string.check_clean, CheckResult.FIXED to R.string.check_fixed, CheckResult.ERRORS to R.string.check_errors,
    CheckResult.ERRORS_LEFT to R.string.check_errors_left, CheckResult.FAILED to R.string.check_failed,
)

@Composable
fun CheckDoneDialog(vm: DisksViewModel, d: DisksDialog.CheckDone) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = { vm.closeDialog() },
        title = { Text(partitionTitle(context, d.partition)) },
        text = { Text(stringResource(CHECK_TEXTS.getValue(d.result))) },
        confirmButton = {
            val canRepair = d.result == CheckResult.ERRORS && vm.isAllowed(PartitionAction.REPAIR, d.partition)
            if (canRepair) Button(onClick = { vm.requestRepair(d.partition) }) { Text(stringResource(R.string.action_repair)) }
            else TextButton(onClick = { vm.closeDialog() }) { Text(stringResource(R.string.action_close)) }
        },
    )
}

@Composable
fun ConfirmRepairDialog(vm: DisksViewModel, p: Partition) {
    val context = LocalContext.current
    SimpleDialog(vm, stringResource(R.string.repair_title), confirm = { Button(onClick = { vm.check(p, repair = true) }) { Text(stringResource(R.string.action_repair)) } }) {
        Text(stringResource(R.string.repair_text, partitionFullName(context, p, currentLocale())))
    }
}

// Ownership and mount options.

@Composable
fun OwnershipDialog(vm: DisksViewModel, p: Partition) {
    val context = LocalContext.current
    var recursive by remember { mutableStateOf(false) }
    SimpleDialog(vm, stringResource(R.string.own_title), confirm = { Button(onClick = { vm.takeOwnership(p, recursive) }) { Text(stringResource(R.string.action_own_short)) } }) {
        Text(stringResource(R.string.own_text, partitionFullName(context, p, currentLocale())))
        CheckRow(R.string.own_recursive, recursive) { recursive = it }
    }
}

@Composable
fun OptionsDialog(vm: DisksViewModel, p: Partition) {
    val context = LocalContext.current
    var automount by remember { mutableStateOf(p.options?.automount ?: false) }
    var readOnly by remember { mutableStateOf(p.options?.readOnly ?: false) }
    var name by remember { mutableStateOf(p.options?.name ?: "") }
    SimpleDialog(vm, stringResource(R.string.options_title), confirm = {
        Button(onClick = { vm.setOptions(p, MountOptions(automount, readOnly, name.trim())) }, enabled = '/' !in name) { Text(stringResource(R.string.action_save)) }
    }) {
        Text(stringResource(R.string.options_text, partitionFullName(context, p, currentLocale())), style = MaterialTheme.typography.bodyMedium)
        CheckRow(R.string.option_automount, automount) { automount = it }
        CheckRow(R.string.option_read_only, readOnly) { readOnly = it }
        OutlinedTextField(
            name, { name = it.take(64) }, singleLine = true, label = { Text(stringResource(R.string.field_mount_name)) },
            supportingText = { Text(stringResource(R.string.mount_name_hint, p.label.ifBlank { p.name })) }, modifier = Modifier.fillMaxWidth(),
        )
    }
}

// LUKS.

@Composable
fun UnlockDialog(vm: DisksViewModel, p: Partition) {
    val context = LocalContext.current
    var passphrase by remember { mutableStateOf("") }
    SimpleDialog(vm, stringResource(R.string.unlock_title), confirm = {
        Button(onClick = { vm.unlock(p, passphrase) }, enabled = passphrase.isNotEmpty()) { Text(stringResource(R.string.action_unlock)) }
    }) {
        Text(stringResource(R.string.unlock_text, partitionFullName(context, p, currentLocale())))
        SecretField(passphrase, R.string.field_passphrase, { passphrase = it })
    }
}

@Composable
fun PassphraseDialog(vm: DisksViewModel, p: Partition) {
    var old by remember { mutableStateOf("") }
    var new by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    SimpleDialog(vm, stringResource(R.string.action_change_passphrase), confirm = {
        Button(onClick = { vm.changePassphrase(p, old, new) }, enabled = old.isNotEmpty() && new.isNotEmpty() && new == again) {
            Text(stringResource(R.string.action_save))
        }
    }) {
        SecretField(old, R.string.field_passphrase_old, { old = it })
        PassphraseFields(new, again, { new = it }, { again = it })
    }
}

// Images.

@Composable
fun ConfirmRestoreDialog(vm: DisksViewModel, d: DisksDialog.ConfirmRestore) {
    val context = LocalContext.current
    val locale = currentLocale()
    val what = when (val t = d.target) {
        is Target.Volume -> partitionFullName(context, t.partition, locale) + " " + (vm.diskOf(t.partition)?.let { context.getString(R.string.on_disk, diskFullName(context, it)) } ?: "")
        is Target.WholeDisk -> vm.snapshot.disk(t.name)?.let { diskFullName(context, it) } ?: t.name
    }
    SimpleDialog(vm, stringResource(R.string.restore_title), confirm = { DangerConfirm(R.string.action_restore) { vm.confirmRestore(d.target, d.uri) } }) {
        EraseWarning(stringResource(R.string.restore_warning, d.name, what), emptyList())
    }
}

@Composable
fun AttachImageDialog(vm: DisksViewModel) {
    var readOnly by remember { mutableStateOf(true) }
    SimpleDialog(vm, stringResource(R.string.action_attach), confirm = { Button(onClick = { vm.attachImage(readOnly) }) { Text(stringResource(R.string.action_choose_file)) } }) {
        Text(stringResource(R.string.attach_text))
        CheckRow(R.string.attach_read_only, readOnly) { readOnly = it }
    }
}

// Benchmark.

private val SAMPLE_CHOICES = listOf(20, 50, 100)

@Composable
fun BenchmarkDialog(vm: DisksViewModel, target: Target) {
    var samples by remember { mutableStateOf(SAMPLE_CHOICES[1]) }
    var withWrites by remember { mutableStateOf(false) }
    val canWrite = when (target) {
        is Target.Volume -> vm.blockerOf(PartitionAction.IMAGE_RESTORE, target.partition) == null
        is Target.WholeDisk -> vm.snapshot.disk(target.name)?.let { vm.blockerOf(DiskAction.ERASE, it) == null } == true
    }
    val isRunning = vm.job != null
    AlertDialog(
        onDismissRequest = { if (!isRunning) vm.closeDialog() },
        title = { Text(stringResource(R.string.bench_title)) },
        text = {
            Column(Modifier.widthIn(min = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.bench_samples))
                    SAMPLE_CHOICES.forEach { n -> androidx.compose.material3.FilterChip(selected = samples == n, onClick = { samples = n }, label = { Text("$n") }) }
                }
                CheckRow(R.string.bench_write, withWrites && canWrite, enabled = canWrite && !isRunning) { withWrites = it }
                if (!canWrite) Text(stringResource(R.string.bench_write_off), style = MaterialTheme.typography.bodySmall)
                BenchChart(vm.benchSamples.toList())
                vm.benchResult?.let { r ->
                    Text(stringResource(R.string.bench_result_read, String.format(Locale.getDefault(), "%.1f", r.readRate)))
                    if (r.writeRate > 0) Text(stringResource(R.string.bench_result_write, String.format(Locale.getDefault(), "%.1f", r.writeRate)))
                    Text(stringResource(R.string.bench_result_access, String.format(Locale.getDefault(), "%.2f", r.accessMs)))
                }
            }
        },
        confirmButton = {
            if (isRunning) TextButton(onClick = vm::cancelJob) { Text(stringResource(R.string.action_stop)) }
            else Button(onClick = { vm.benchmark(target, samples, withWrites && canWrite) }) { Text(stringResource(R.string.action_start)) }
        },
        dismissButton = { TextButton(onClick = { vm.closeDialog() }, enabled = !isRunning) { Text(stringResource(R.string.action_close)) } },
    )
}

/** Read (and write) rates across the disk as lines, access times as dots on the right scale. */
@Composable
private fun BenchChart(samples: List<BenchSample>) {
    val colors = MaterialTheme.colorScheme
    val rates = samples.filter { it.kind != "access" }
    val maxRate = (rates.maxOfOrNull { it.value } ?: 1.0).coerceAtLeast(1.0)
    val maxOffset = (samples.maxOfOrNull { it.offset } ?: 1L).coerceAtLeast(1L)
    val access = samples.filter { it.kind == "access" }
    val maxAccess = (access.maxOfOrNull { it.value } ?: 1.0).coerceAtLeast(0.001)
    Text(stringResource(R.string.bench_scale, String.format(Locale.getDefault(), "%.0f", maxRate), String.format(Locale.getDefault(), "%.1f", maxAccess)),
        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    Canvas(Modifier.fillMaxWidth().height(200.dp)) {
        drawRect(colors.surfaceContainerHigh)
        fun xOf(offset: Long) = size.width * offset / maxOffset
        listOf("read" to colors.primary, "write" to colors.tertiary).forEach { (kind, color) ->
            val points = rates.filter { it.kind == kind }.sortedBy { it.offset }
            if (points.size < 2) return@forEach
            val path = Path().apply {
                points.forEachIndexed { i, s ->
                    val y = size.height * (1 - (s.value / maxRate).toFloat())
                    if (i == 0) moveTo(xOf(s.offset), y) else lineTo(xOf(s.offset), y)
                }
            }
            drawPath(path, color, style = Stroke(width = 2.dp.toPx()))
        }
        access.forEach { s ->
            drawCircle(colors.secondary, radius = 2.dp.toPx(), center = Offset(xOf(s.offset), size.height * (1 - (s.value / maxAccess).toFloat())))
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(stringResource(R.string.bench_legend_read), color = colors.primary, style = MaterialTheme.typography.labelMedium)
        Text(stringResource(R.string.bench_legend_write), color = colors.tertiary, style = MaterialTheme.typography.labelMedium)
        Text(stringResource(R.string.bench_legend_access), color = colors.secondary, style = MaterialTheme.typography.labelMedium)
    }
}

// Power.

@Composable
fun PowerDialog(vm: DisksViewModel, name: String) {
    val context = LocalContext.current
    val info = vm.powerInfo
    var standby by remember(info) { mutableStateOf(info?.standby?.takeIf { it >= 0 } ?: 0) }
    var apm by remember(info) { mutableStateOf(info?.apm?.takeIf { it > 0 } ?: info?.apmLevel?.takeIf { it > 0 } ?: 255) }
    SimpleDialog(vm, stringResource(R.string.power_title), confirm = {
        Button(onClick = { vm.setPower(name, standby.takeIf { info?.hasStandby == true } ?: -1, apm.takeIf { info?.hasApm == true } ?: -1) }, enabled = info != null) {
            Text(stringResource(R.string.action_save))
        }
    }) {
        if (info == null) return@SimpleDialog Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        if (info.hasStandby) {
            Text(stringResource(R.string.power_standby), style = MaterialTheme.typography.titleSmall)
            PowerChoices.STANDBY.forEach { seconds ->
                ChoiceRadio(seconds == standby, standbyText(context, seconds)) { standby = seconds }
            }
        }
        if (info.hasApm) {
            Text(stringResource(R.string.power_apm), style = MaterialTheme.typography.titleSmall)
            PowerChoices.APM.forEach { level -> ChoiceRadio(level == apm, apmText(context, level)) { apm = level } }
        }
        Text(stringResource(R.string.power_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ChoiceRadio(selected: Boolean, text: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        androidx.compose.material3.RadioButton(selected = selected, onClick = onClick)
        Text(text)
    }
}

private fun standbyText(context: android.content.Context, seconds: Int): String = listOf(
    (seconds == 0) to { context.getString(R.string.standby_never) },
    (seconds < 3600) to { context.resources.getQuantityString(R.plurals.value_minutes, seconds / 60, seconds / 60) },
    true to { context.resources.getQuantityString(R.plurals.value_hours, seconds / 3600, seconds / 3600) },
).first { it.first }.second()

private val APM_TEXTS: Map<Int, Int> = mapOf(
    255 to R.string.apm_off, 254 to R.string.apm_performance, 192 to R.string.apm_balanced_fast, 128 to R.string.apm_balanced,
    64 to R.string.apm_saving, 1 to R.string.apm_most_saving,
)

private fun apmText(context: android.content.Context, level: Int): String = APM_TEXTS[level]?.let(context::getString) ?: "$level"

@Composable
fun ConfirmPowerOffDialog(vm: DisksViewModel, name: String) {
    val context = LocalContext.current
    val disk = vm.snapshot.disk(name) ?: return
    SimpleDialog(vm, stringResource(R.string.power_off_title), confirm = { Button(onClick = { vm.powerOff(name) }) { Text(stringResource(R.string.action_power_off)) } }) {
        Text(stringResource(R.string.power_off_text, diskFullName(context, disk)))
        Warnings.forDisk(disk, vm.snapshot).takeIf { it.isNotEmpty() }?.let { Text(stringResource(R.string.warning_mounted), style = MaterialTheme.typography.bodySmall) }
    }
}
