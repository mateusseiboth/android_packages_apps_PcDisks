package org.lineageos.pcdisks.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.automirrored.outlined.ListAlt
import androidx.compose.material.icons.outlined.BatteryStd
import androidx.compose.material.icons.outlined.Cable
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FactCheck
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.HourglassEmpty
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.PowerOff
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.ReportProblem
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.TableRows
import androidx.compose.material.icons.outlined.Thermostat
import androidx.compose.material.icons.outlined.Upload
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
    PaneColumn {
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
        CardHeader(Icons.Outlined.FactCheck, stringResource(R.string.self_tests_title))
        if (h.isTestRunning) {
            Text(stringResource(R.string.test_in_progress, 100 - h.testRemaining), style = MaterialTheme.typography.bodyMedium)
            LinearProgressIndicator(progress = { (100 - h.testRemaining) / 100f }, modifier = Modifier.fillMaxWidth().height(8.dp).clip(PillShape))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TEST_KINDS.forEach { (kind, name) ->
                FilledTonalButton(onClick = { vm.selfTest(disk.name, kind) }, enabled = vm.job == null && !h.isTestRunning) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.test_start, stringResource(name)))
                }
            }
            if (h.isTestRunning) TextButton(onClick = { vm.selfTest(disk.name, "abort") }) { Text(stringResource(R.string.action_stop)) }
        }
        h.tests.take(8).forEach { t ->
            val name = TEST_NAMES[t.kind]?.let(context::getString) ?: context.getString(R.string.test_other)
            val result = TEST_RESULTS[t.result]?.let(context::getString) ?: t.result
            val hours = t.hours?.let { context.resources.getQuantityString(R.plurals.value_hours, it.toInt(), it.toInt()) }.orEmpty()
            TestLine(t.result, stringResource(R.string.test_line, name, result, hours))
        }
    }
}

/** The look of a self-test result: passed in the primary color, failed in the error color, the rest quiet. */
@Composable
private fun TestLine(result: String, text: String) {
    val colors = MaterialTheme.colorScheme
    val (icon, tint) = mapOf(
        "passed" to (Icons.Outlined.CheckCircle to colors.primary),
        "failed" to (Icons.Outlined.ErrorOutline to colors.error),
    )[result] ?: (Icons.Outlined.History to colors.onSurfaceVariant)
    Row(Modifier.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

private val HEALTH_VIEWS: Map<Class<out HealthState>, @Composable (HealthState) -> Unit> = mapOf(
    HealthState.Loading::class.java to { _ -> LoadingState(R.string.health_loading) },
    HealthState.Unavailable::class.java to { _ ->
        StatusCard(HealthStatus.UNKNOWN, R.string.health_not_available, R.string.health_not_available_hint)
    },
    HealthState.Ready::class.java to { state -> HealthDetails(LocalDisksViewModel.current, (state as HealthState.Ready).health) },
)

/** The colors of the status card: container, content, and the icon's square. */
private data class StatusTone(val container: Color, val content: Color, val badge: Color, val onBadge: Color)

@Composable
private fun statusTone(status: HealthStatus): StatusTone {
    val c = MaterialTheme.colorScheme
    return mapOf(
        HealthStatus.GOOD to StatusTone(c.primaryContainer, c.onPrimaryContainer, c.primary, c.onPrimary),
        HealthStatus.WARNING to StatusTone(c.tertiaryContainer, c.onTertiaryContainer, c.tertiary, c.onTertiary),
        HealthStatus.FAILING to StatusTone(c.errorContainer, c.onErrorContainer, c.error, c.onError),
        HealthStatus.UNKNOWN to StatusTone(c.surfaceContainerHigh, c.onSurface, c.secondaryContainer, c.onSecondaryContainer),
    ).getValue(status)
}

/** The verdict, large: a card in the status's tone with its icon in a square. */
@Composable
private fun StatusCard(status: HealthStatus, title: Int, hint: Int) {
    val tone = statusTone(status)
    Surface(shape = PanelShape, color = tone.container, contentColor = tone.content, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(24.dp), verticalAlignment = Alignment.CenterVertically) {
            IconBadge(STATUS_ICONS.getValue(status), size = 64.dp, shape = RoundedCornerShape(20.dp), container = tone.badge, content = tone.onBadge)
            Spacer(Modifier.width(20.dp))
            Column {
                Text(stringResource(title), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(2.dp))
                Text(stringResource(hint), style = MaterialTheme.typography.bodyLarge, color = tone.content.copy(alpha = 0.85f))
            }
        }
    }
}

@Composable
private fun HealthDetails(vm: DisksViewModel, h: DiskHealth) {
    val (title, hint) = HEALTH_TEXTS.getValue(h.status)
    StatusCard(h.status, title, hint)
    StatTiles(h)
    SplitPane(left = { SelfTests(vm, h) }, right = {
        DetailsCard {
            InfoRows(
                listOfNotNull(
                    (R.string.row_model to h.model).takeIf { h.model.isNotBlank() },
                    (R.string.row_serial to h.serial).takeIf { h.serial.isNotBlank() },
                    (R.string.row_firmware to h.firmware).takeIf { h.firmware.isNotBlank() },
                ),
            )
        }
    })
    if (h.attributes.isNotEmpty()) AttributeTable(h.attributes)
}

/** The numbers people look at, each in a tile; the ones the disk does not report are left out. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatTiles(h: DiskHealth) {
    val context = LocalContext.current
    val locale = currentLocale()
    val tiles = listOfNotNull(
        h.temperature?.let { Stat(R.string.stat_temperature, Icons.Outlined.Thermostat, context.getString(R.string.value_celsius, it)) },
        h.powerOnHours?.let {
            Stat(R.string.stat_power_on, Icons.Outlined.Schedule, context.resources.getQuantityString(R.plurals.value_hours, it.toInt(), it.toInt()))
        },
        h.lifeUsed?.let { Stat(R.string.stat_life_used, Icons.Outlined.BatteryStd, context.getString(R.string.value_percent, it)) },
        h.availableSpare?.let { Stat(R.string.stat_spare, Icons.Outlined.Inventory2, context.getString(R.string.value_percent, it)) },
        h.reallocated?.let { Stat(R.string.stat_reallocated, Icons.Outlined.SwapHoriz, it.toString()) },
        h.pending?.let { Stat(R.string.stat_pending, Icons.Outlined.HourglassEmpty, it.toString()) },
        h.uncorrectable?.let { Stat(R.string.stat_uncorrectable, Icons.Outlined.ReportProblem, it.toString()) },
        h.crcErrors?.let { Stat(R.string.stat_crc, Icons.Outlined.Cable, it.toString()) },
        h.mediaErrors?.let { Stat(R.string.stat_media_errors, Icons.Outlined.ErrorOutline, it.toString()) },
        h.errorEntries?.let { Stat(R.string.stat_error_log, Icons.AutoMirrored.Outlined.ListAlt, it.toString()) },
        h.unsafeShutdowns?.let { Stat(R.string.stat_unsafe_shutdowns, Icons.Outlined.PowerOff, it.toString()) },
        h.powerCycles?.let { Stat(R.string.stat_power_cycles, Icons.Outlined.PowerSettingsNew, it.toString()) },
        h.bytesRead?.let { Stat(R.string.stat_read, Icons.Outlined.Download, formatSize(context, it, locale)) },
        h.bytesWritten?.let { Stat(R.string.stat_written, Icons.Outlined.Upload, formatSize(context, it, locale)) },
    )
    CardGrid(minCell = 196.dp, items = tiles.map<Stat, @Composable () -> Unit> { stat -> { StatTile(stat) } })
}

/** A number of the disk: its name, an icon and the value. */
private class Stat(val label: Int, val icon: ImageVector, val value: String)

@Composable
private fun StatTile(stat: Stat) {
    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp)) {
            IconBadge(stat.icon, size = 36.dp)
            Spacer(Modifier.height(12.dp))
            Text(stringResource(stat.label), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.size(2.dp))
            Text(stat.value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        }
    }
}

private val COLUMN_WEIGHTS = listOf(0.5f, 3f, 0.8f, 0.8f, 0.8f, 1.5f)

@Composable
private fun AttributeTable(attributes: List<SmartAttribute>) {
    val context = LocalContext.current
    DetailsCard {
        CardHeader(Icons.Outlined.TableRows, stringResource(R.string.attributes_title))
        val header = listOf(R.string.attr_col_id, R.string.attr_col_name, R.string.attr_col_value, R.string.attr_col_worst,
            R.string.attr_col_threshold, R.string.attr_col_raw).map { stringResource(it) }
        AttributeRow(header, isHeader = true, isFailing = false)
        attributes.forEach { a ->
            val name = ATTRIBUTE_NAMES[a.id]?.let(context::getString) ?: context.getString(R.string.attr_unknown, a.id)
            AttributeRow(listOf("${a.id}", name, "${a.value}", "${a.worst}", "${a.threshold}", "${a.raw}"), isHeader = false, isFailing = a.isFailing)
        }
    }
}

@Composable
private fun AttributeRow(cells: List<String>, isHeader: Boolean, isFailing: Boolean) {
    val colors = MaterialTheme.colorScheme
    val color = if (isFailing) colors.onErrorContainer else colors.onSurface
    val background = listOf(isHeader to colors.surfaceContainerHigh, isFailing to colors.errorContainer)
        .firstOrNull { it.first }?.second ?: Color.Transparent
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(background).padding(horizontal = 10.dp, vertical = 6.dp)) {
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
