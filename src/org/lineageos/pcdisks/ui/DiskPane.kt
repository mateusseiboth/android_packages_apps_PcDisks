package org.lineageos.pcdisks.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.AddCircleOutline
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.Eject
import androidx.compose.material.icons.filled.FormatPaint
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.lineageos.pcdisks.DisksViewModel
import org.lineageos.pcdisks.MenuTarget
import org.lineageos.pcdisks.R
import org.lineageos.pcdisks.core.Blocker
import org.lineageos.pcdisks.core.Disk
import org.lineageos.pcdisks.core.DiskAction
import org.lineageos.pcdisks.core.DisksCommand
import org.lineageos.pcdisks.core.FreeSpace
import org.lineageos.pcdisks.core.MapCell
import org.lineageos.pcdisks.core.Partition
import org.lineageos.pcdisks.core.PartitionAction
import org.lineageos.pcdisks.core.PartitionMap
import org.lineageos.pcdisks.core.Segment
import org.lineageos.pcdisks.core.TableKind

private val CARD_SHAPE = RoundedCornerShape(16.dp)
private val BAR_SHAPE = RoundedCornerShape(12.dp)

@Composable
fun PartitionsView(vm: DisksViewModel, disk: Disk) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        DiskSummary(disk)
        if (disk.table == TableKind.NONE && vm.snapshot.partitionsOf(disk.name).isEmpty()) return@Column NoTableCard(vm, disk)
        PartitionBar(vm, disk)
        when (val segment = vm.selectedSegment) {
            is Segment.Part -> PartitionDetails(vm, disk, segment.partition)
            is Segment.Free -> FreeDetails(vm, disk, segment.space)
            null -> Unit
        }
    }
}

// The disk.

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiskSummary(disk: Disk) {
    val context = LocalContext.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(BUS_ICONS.getValue(disk.bus), contentDescription = null, modifier = Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(diskTitle(context, disk), style = MaterialTheme.typography.headlineSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                InfoChip(sizeText(disk.size))
                InfoChip(stringResource(BUS_NAMES.getValue(disk.bus)))
                InfoChip(stringResource(TABLE_NAMES.getValue(disk.table)))
                InfoChip(stringResource(if (disk.isRotational) R.string.disk_hdd else R.string.disk_ssd))
                InfoChip("/dev/block/${disk.name}")
                if (disk.serial.isNotBlank()) InfoChip(stringResource(R.string.disk_serial, disk.serial))
                if (disk.isReadOnly) InfoChip(stringResource(R.string.disk_read_only))
                if (disk.holdsInstall) InfoChip(stringResource(R.string.badge_system), Icons.Filled.Lock)
            }
        }
    }
}

@Composable
fun InfoChip(text: String, icon: ImageVector? = null) {
    Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            icon?.let {
                Icon(it, contentDescription = null, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
            }
            Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun NoTableCard(vm: DisksViewModel, disk: Disk) {
    DetailsCard {
        Text(stringResource(R.string.no_table_title), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.no_table_text), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        FilledTonalButton(onClick = { vm.requestNewTable(disk.name) }, enabled = vm.isAllowed(DiskAction.NEW_TABLE, disk)) {
            ButtonContent(Icons.Filled.TableChart, R.string.action_new_table)
        }
        vm.blockerOf(DiskAction.NEW_TABLE, disk)?.let { BlockerLine(it) }
    }
}

// The map.

/** Colors by what a segment holds: Linux, Windows and other file systems, free space. */
@Composable
private fun segmentColors(segment: Segment): Pair<Color, Color> {
    val c = MaterialTheme.colorScheme
    val fs = (segment as? Segment.Part)?.partition?.fs ?: return c.surfaceContainerHigh to c.onSurfaceVariant
    val groups = mapOf(
        setOf("ext4", "f2fs", "btrfs", "xfs", "erofs") to (c.primaryContainer to c.onPrimaryContainer),
        setOf("ntfs", "exfat", "vfat", "bitlocker") to (c.tertiaryContainer to c.onTertiaryContainer),
        setOf("swap", "luks", "lvm", "raid", "iso9660") to (c.secondaryContainer to c.onSecondaryContainer),
    )
    return groups.entries.firstOrNull { fs in it.key }?.value ?: (c.surfaceContainerHighest to c.onSurface)
}

@Composable
private fun PartitionBar(vm: DisksViewModel, disk: Disk) {
    val cells = PartitionMap.build(disk, vm.snapshot)
    Row(Modifier.fillMaxWidth().height(76.dp).clip(BAR_SHAPE), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        cells.forEach { cell -> SegmentCell(vm, cell, Modifier.weight(cell.weight)) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SegmentCell(vm: DisksViewModel, cell: MapCell, modifier: Modifier) {
    val context = LocalContext.current
    val segment = cell.segment
    val (background, content) = segmentColors(segment)
    val isSelected = segment.key == vm.selectedKey
    val stripe = MaterialTheme.colorScheme.outlineVariant
    val border = if (isSelected) BorderStroke(3.dp, MaterialTheme.colorScheme.primary) else null
    val partition = (segment as? Segment.Part)?.partition
    Box(
        modifier.fillMaxHeight().clip(RoundedCornerShape(6.dp)).background(background)
            .then(if (partition == null) Modifier.drawBehind { drawStripes(stripe) } else Modifier)
            .then(border?.let { Modifier.border(it, RoundedCornerShape(6.dp)) } ?: Modifier)
            .combinedClickable(
                onClick = { vm.selectSegment(segment.key) },
                onDoubleClick = { vm.run(DisksCommand.OPEN) },
            )
            .onSecondaryClick { position -> vm.openMenu(MenuTarget.Segment(segment.key), position) }
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Column(Modifier.align(Alignment.CenterStart)) {
            val title = partition?.let { partitionTitle(context, it) } ?: stringResource(R.string.free_space)
            Text(title, style = MaterialTheme.typography.labelLarge, color = content, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sizeText(segment.size), style = MaterialTheme.typography.bodySmall, color = content.copy(alpha = 0.8f), maxLines = 1)
            partition?.let { Text(fsName(context, it.fs), style = MaterialTheme.typography.bodySmall, color = content.copy(alpha = 0.8f), maxLines = 1) }
        }
        if (partition?.isProtected == true) {
            Icon(Icons.Filled.Lock, contentDescription = null, tint = content, modifier = Modifier.align(Alignment.TopEnd).size(14.dp))
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawStripes(color: Color) {
    val step = 14.dp.toPx()
    var x = -size.height
    while (x < size.width) {
        drawLine(color, Offset(x, size.height), Offset(x + size.height, 0f), strokeWidth = 2.dp.toPx())
        x += step
    }
}

// Details.

@Composable
fun DetailsCard(content: @Composable () -> Unit) {
    Surface(shape = CARD_SHAPE, color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { content() }
    }
}

@Composable
private fun PartitionDetails(vm: DisksViewModel, disk: Disk, p: Partition) {
    val context = LocalContext.current
    DetailsCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(partitionTitle(context, p), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f, fill = false))
            if (p.isProtected) {
                Spacer(Modifier.width(10.dp))
                InfoChip(stringResource(R.string.badge_system), Icons.Filled.Lock)
            }
        }
        Text(
            stringResource(R.string.partition_subtitle, p.name, fsName(context, p.fs), sizeText(p.size)),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        UsageBar(p)
        Spacer(Modifier.height(8.dp))
        InfoRows(partitionRows(vm, p))
        Spacer(Modifier.height(12.dp))
        PartitionActions(vm, p)
        blockerLine(vm, p)?.let { BlockerLine(it) }
        if (disk.table == TableKind.MBR && p.isLogical) BlockerLine(Blocker.LOGICAL)
    }
}

/** Why the changes are greyed out, when it is the same reason for all of them. */
private fun blockerLine(vm: DisksViewModel, p: Partition) =
    vm.blockerOf(PartitionAction.FORMAT, p)?.takeIf { it == Blocker.PROTECTED || it == Blocker.SYSTEM_MOUNT }

@Composable
fun BlockerLine(blocker: Blocker) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Filled.Lock, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(6.dp))
        Text(stringResource(BLOCKER_TEXTS.getValue(blocker)), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun UsageBar(p: Partition) {
    val used = p.used ?: return
    val total = used + (p.available ?: 0)
    if (total <= 0) return
    Spacer(Modifier.height(8.dp))
    LinearProgressIndicator(progress = { used.toFloat() / total }, modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)))
    Text(
        stringResource(R.string.usage_text, sizeText(used), sizeText(p.available ?: 0)),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun partitionRows(vm: DisksViewModel, p: Partition): List<Pair<Int, String>> {
    val context = LocalContext.current
    val mount = vm.openPathOf(p) ?: p.mountPoint
    return listOfNotNull(
        R.string.row_fs to fsName(context, p.fs),
        (R.string.row_label to p.label).takeIf { p.label.isNotBlank() },
        R.string.row_size to sizeText(p.size),
        (R.string.row_mount to mount.ifBlank { context.getString(R.string.not_mounted) }),
        (R.string.row_type to partTypeName(context, p.type)).takeIf { p.type.isNotBlank() },
        (R.string.row_part_name to p.partName).takeIf { p.partName.isNotBlank() },
        (R.string.row_uuid to p.uuid).takeIf { p.uuid.isNotBlank() },
        R.string.row_device to "/dev/block/${p.name}",
        (R.string.row_start to sizeText(p.start)).takeIf { !p.isWholeDisk },
    )
}

@Composable
fun InfoRows(rows: List<Pair<Int, String>>) {
    rows.forEach { (label, value) ->
        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
            Text(stringResource(label), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.widthIn(min = 160.dp).width(180.dp))
            Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        }
    }
}

private class MountButton(val icon: ImageVector, val text: Int, val action: PartitionAction, val run: (DisksViewModel, Partition) -> Unit)

/** Mounted partitions offer Unmount, the others Mount. */
private val MOUNT_BUTTONS: Map<Boolean, MountButton> = mapOf(
    true to MountButton(Icons.Filled.Eject, R.string.action_unmount, PartitionAction.UNMOUNT) { vm, p -> vm.unmount(p) },
    false to MountButton(Icons.Filled.PlayArrow, R.string.action_mount, PartitionAction.MOUNT) { vm, p -> vm.mount(p) },
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PartitionActions(vm: DisksViewModel, p: Partition) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { vm.open(p) }, enabled = vm.isAllowed(PartitionAction.OPEN, p)) {
            ButtonContent(Icons.AutoMirrored.Filled.OpenInNew, R.string.action_open)
        }
        val mountButton = MOUNT_BUTTONS.getValue(p.isMounted)
        FilledTonalButton(onClick = { mountButton.run(vm, p) }, enabled = vm.isAllowed(mountButton.action, p)) {
            ButtonContent(mountButton.icon, mountButton.text)
        }
        OutlinedButton(onClick = { vm.requestLabel(p) }, enabled = vm.isAllowed(PartitionAction.LABEL, p)) {
            ButtonContent(Icons.Filled.DriveFileRenameOutline, R.string.action_label)
        }
        DangerButton(Icons.Filled.FormatPaint, R.string.action_format, vm.isAllowed(PartitionAction.FORMAT, p)) { vm.requestFormat(p) }
        DangerButton(Icons.Filled.Delete, R.string.action_delete, vm.isAllowed(PartitionAction.DELETE, p)) { vm.requestDelete(p) }
    }
}

@Composable
private fun DangerButton(icon: ImageVector, text: Int, enabled: Boolean, onClick: () -> Unit) {
    val error = MaterialTheme.colorScheme.error
    OutlinedButton(
        onClick = onClick, enabled = enabled,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = error),
        border = BorderStroke(1.dp, if (enabled) error.copy(alpha = 0.6f) else MaterialTheme.colorScheme.outlineVariant),
    ) { ButtonContent(icon, text) }
}

@Composable
fun ButtonContent(icon: ImageVector, text: Int) {
    Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
    Spacer(Modifier.width(8.dp))
    Text(stringResource(text))
}

@Composable
private fun FreeDetails(vm: DisksViewModel, disk: Disk, free: FreeSpace) {
    DetailsCard {
        Text(stringResource(R.string.free_space), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.free_text, sizeText(free.size)), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        Button(onClick = { vm.requestCreate(free) }, enabled = vm.isAllowed(DiskAction.CREATE, disk)) {
            ButtonContent(Icons.Filled.AddCircleOutline, R.string.action_create)
        }
        vm.blockerOf(DiskAction.CREATE, disk)?.let { BlockerLine(it) }
    }
}
