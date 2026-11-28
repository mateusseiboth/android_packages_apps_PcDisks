package org.lineageos.pcdisks.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.lineageos.pcdisks.DisksViewModel
import org.lineageos.pcdisks.HealthState
import org.lineageos.pcdisks.R
import org.lineageos.pcdisks.core.Disk
import org.lineageos.pcdisks.core.DiskHealth
import org.lineageos.pcdisks.core.HealthStatus
import org.lineageos.pcdisks.core.SmartAttribute

private val STATUS_ICONS: Map<HealthStatus, ImageVector> = mapOf(
    HealthStatus.GOOD to Icons.Filled.CheckCircle,
    HealthStatus.WARNING to Icons.Filled.Warning,
    HealthStatus.FAILING to Icons.Filled.Error,
    HealthStatus.UNKNOWN to Icons.AutoMirrored.Filled.HelpOutline,
)

@Composable
fun HealthView(vm: DisksViewModel, disk: Disk) {
    val state = vm.health[disk.name] ?: HealthState.Loading
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        CompositionLocalProvider(LocalDisksViewModel provides vm, LocalDisk provides disk) {
            HEALTH_VIEWS.getValue(state.javaClass)(state)
        }
    }
}

private val LocalDisksViewModel = staticCompositionLocalOf<DisksViewModel> { error("no view model") }
private val LocalDisk = staticCompositionLocalOf<Disk> { error("no disk") }

private val TEST_KINDS: List<Pair<String, Int>> = listOf("short" to R.string.test_short, "extended" to R.string.test_extended)

private val TEST_RESULTS: Map<String, Int> = mapOf(
    "passed" to R.string.test_passed, "aborted" to R.string.test_aborted, "interrupted" to R.string.test_interrupted,
    "failed" to R.string.test_failed, "running" to R.string.test_running,
)

private val TEST_NAMES: Map<String, Int> = mapOf("short" to R.string.test_short, "extended" to R.string.test_extended)

/** Start a short or extended self-test, or stop the running one; the log of the last ones under it. */
@Composable
private fun SelfTests(vm: DisksViewModel, h: DiskHealth) {
    val disk = LocalDisk.current
    val context = LocalContext.current
    DetailsCard {
        Text(stringResource(R.string.self_tests_title), style = MaterialTheme.typography.titleMedium)
        if (h.isTestRunning) {
            Text(stringResource(R.string.test_in_progress, 100 - h.testRemaining), style = MaterialTheme.typography.bodyMedium)
            LinearProgressIndicator(progress = { (100 - h.testRemaining) / 100f }, modifier = Modifier.fillMaxWidth())
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TEST_KINDS.forEach { (kind, name) ->
                FilledTonalButton(onClick = { vm.selfTest(disk.name, kind) }, enabled = vm.job == null && !h.isTestRunning) {
                    Text(stringResource(R.string.test_start, stringResource(name)))
                }
            }
            if (h.isTestRunning) TextButton(onClick = { vm.selfTest(disk.name, "abort") }) { Text(stringResource(R.string.action_stop)) }
        }
        h.tests.take(8).forEach { t ->
            val name = TEST_NAMES[t.kind]?.let(context::getString) ?: context.getString(R.string.test_other)
            val result = TEST_RESULTS[t.result]?.let(context::getString) ?: t.result
            val hours = t.hours?.let { context.resources.getQuantityString(R.plurals.value_hours, it.toInt(), it.toInt()) }.orEmpty()
            Text(stringResource(R.string.test_line, name, result, hours), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

private val HEALTH_VIEWS: Map<Class<out HealthState>, @Composable (HealthState) -> Unit> = mapOf(
    HealthState.Loading::class.java to { _ ->
        Box(Modifier.fillMaxWidth().padding(48.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
    },
    HealthState.Unavailable::class.java to { _ ->
        StatusCard(HealthStatus.UNKNOWN, R.string.health_not_available, R.string.health_not_available_hint)
    },
    HealthState.Ready::class.java to { state -> HealthDetails(LocalDisksViewModel.current, (state as HealthState.Ready).health) },
)

@Composable
private fun StatusCard(status: HealthStatus, title: Int, hint: Int) {
    DetailsCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(STATUS_ICONS.getValue(status), contentDescription = null, tint = healthColor(status), modifier = Modifier.size(44.dp))
            Spacer(Modifier.width(16.dp))
            Column {
                Text(stringResource(title), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(hint), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun HealthDetails(vm: DisksViewModel, h: DiskHealth) {
    val (title, hint) = HEALTH_TEXTS.getValue(h.status)
    StatusCard(h.status, title, hint)
    StatTiles(h)
    SelfTests(vm, h)
    DetailsCard {
        InfoRows(
            listOfNotNull(
                (R.string.row_model to h.model).takeIf { h.model.isNotBlank() },
                (R.string.row_serial to h.serial).takeIf { h.serial.isNotBlank() },
                (R.string.row_firmware to h.firmware).takeIf { h.firmware.isNotBlank() },
            ),
        )
    }
    if (h.attributes.isNotEmpty()) AttributeTable(h.attributes)
}

/** The numbers people look at, each in a tile; the ones the disk does not report are left out. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatTiles(h: DiskHealth) {
    val context = LocalContext.current
    val locale = currentLocale()
    val tiles = listOfNotNull(
        h.temperature?.let { R.string.stat_temperature to context.getString(R.string.value_celsius, it) },
        h.powerOnHours?.let { R.string.stat_power_on to context.resources.getQuantityString(R.plurals.value_hours, it.toInt(), it.toInt()) },
        h.lifeUsed?.let { R.string.stat_life_used to context.getString(R.string.value_percent, it) },
        h.availableSpare?.let { R.string.stat_spare to context.getString(R.string.value_percent, it) },
        h.reallocated?.let { R.string.stat_reallocated to it.toString() },
        h.pending?.let { R.string.stat_pending to it.toString() },
        h.uncorrectable?.let { R.string.stat_uncorrectable to it.toString() },
        h.crcErrors?.let { R.string.stat_crc to it.toString() },
        h.mediaErrors?.let { R.string.stat_media_errors to it.toString() },
        h.errorEntries?.let { R.string.stat_error_log to it.toString() },
        h.unsafeShutdowns?.let { R.string.stat_unsafe_shutdowns to it.toString() },
        h.powerCycles?.let { R.string.stat_power_cycles to it.toString() },
        h.bytesRead?.let { R.string.stat_read to formatSize(context, it, locale) },
        h.bytesWritten?.let { R.string.stat_written to formatSize(context, it, locale) },
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        tiles.forEach { (label, value) -> StatTile(label, value) }
    }
}

@Composable
private fun StatTile(label: Int, value: String) {
    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.width(180.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text(stringResource(label), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.size(4.dp))
            Text(value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Medium)
        }
    }
}

private val COLUMN_WEIGHTS = listOf(0.5f, 3f, 0.8f, 0.8f, 0.8f, 1.5f)

@Composable
private fun AttributeTable(attributes: List<SmartAttribute>) {
    val context = LocalContext.current
    DetailsCard {
        Text(stringResource(R.string.attributes_title), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.size(6.dp))
        val header = listOf(R.string.attr_col_id, R.string.attr_col_name, R.string.attr_col_value, R.string.attr_col_worst,
            R.string.attr_col_threshold, R.string.attr_col_raw).map { stringResource(it) }
        AttributeRow(header, isHeader = true, isFailing = false)
        HorizontalDivider()
        attributes.forEach { a ->
            val name = ATTRIBUTE_NAMES[a.id]?.let(context::getString) ?: context.getString(R.string.attr_unknown, a.id)
            AttributeRow(listOf("${a.id}", name, "${a.value}", "${a.worst}", "${a.threshold}", "${a.raw}"), isHeader = false, isFailing = a.isFailing)
        }
    }
}

@Composable
private fun AttributeRow(cells: List<String>, isHeader: Boolean, isFailing: Boolean) {
    val color = if (isFailing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        cells.zip(COLUMN_WEIGHTS).forEachIndexed { index, (text, weight) ->
            Text(
                text, modifier = Modifier.weight(weight),
                style = if (isHeader) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodyMedium,
                color = if (isHeader) MaterialTheme.colorScheme.onSurfaceVariant else color,
                fontFamily = FontFamily.Monospace.takeIf { !isHeader && index != 1 },
                maxLines = 1,
            )
        }
    }
}
