package org.lineageos.pcdisks.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.material.icons.outlined.Album
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PieChart
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.TableChart
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.lineageos.pcdisks.DisksViewModel
import org.lineageos.pcdisks.HealthState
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

private val CELL_SHAPE = RoundedCornerShape(12.dp)
private const val BAND_HEIGHT = 72
private val PANE_MAX_WIDTH = 1040.dp

@Composable
fun PartitionsView(vm: DisksViewModel, disk: Disk) {
    PaneColumn {
        DiskSummary(vm, disk)
        DISK_BODIES.first { (applies, _) -> applies(vm, disk) }.second(vm, disk)
    }
}

/** A scrolling pane whose content stays in a centered column, so a wide window is not one stretched line. */
@Composable
fun PaneColumn(content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = PANE_MAX_WIDTH).fillMaxWidth().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
            content = content,
        )
    }
}

/** What the pane shows under the summary: no media, no table, or the volumes. */
private val DISK_BODIES: List<Pair<(DisksViewModel, Disk) -> Boolean, @Composable (DisksViewModel, Disk) -> Unit>> = listOf(
    { _: DisksViewModel, d: Disk -> !d.hasMedia } to { _, d -> NoMediaCard(d) },
    { vm: DisksViewModel, d: Disk -> d.table == TableKind.NONE && vm.snapshot.partitionsOf(d.name).isEmpty() } to { vm, d -> NoTableCard(vm, d) },
    { _: DisksViewModel, _: Disk -> true } to { vm, d -> VolumesView(vm, d) },
)

@Composable
private fun VolumesView(vm: DisksViewModel, disk: Disk) {
    SectionTitle(R.string.volumes_title)
    Surface(shape = PanelShape, color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Box(Modifier.padding(16.dp)) { VolumeMap(vm, disk) }
    }
    when (val segment = vm.selectedSegment) {
        is Segment.Part -> PartitionDetails(vm, disk, segment.partition)
        is Segment.Free -> FreeDetails(vm, disk, segment.space)
        null -> Unit
    }
}

// The disk.

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiskSummary(vm: DisksViewModel, disk: Disk) {
    val context = LocalContext.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconBadge(
            diskIcon(disk),
            size = 72.dp,
            shape = RoundedCornerShape(22.dp),
            container = MaterialTheme.colorScheme.primaryContainer,
            content = MaterialTheme.colorScheme.onPrimaryContainer,
        )
        Spacer(Modifier.width(20.dp))
        Column(Modifier.weight(1f)) {
            Text(
                diskTitle(context, disk),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (disk.hasMedia) InfoChip(sizeText(disk.size))
                InfoChip(stringResource(BUS_NAMES.getValue(disk.bus)))
                if (disk.hasMedia) InfoChip(stringResource(TABLE_NAMES.getValue(disk.table)))
                if (disk.serial.isNotBlank()) InfoChip(stringResource(R.string.disk_serial, disk.serial))
                if (disk.isLoop) InfoChip(disk.image)
                InfoChip("/dev/block/${disk.name}")
                if (disk.isReadOnly) InfoChip(stringResource(R.string.disk_read_only))
                if (disk.holdsInstall) InfoChip(stringResource(R.string.badge_system), Icons.Filled.Lock)
                HealthChip(vm, disk)
            }
        }
    }
}

/** The disk's health at a glance; a click opens the Health pane. */
@Composable
private fun HealthChip(vm: DisksViewModel, disk: Disk) {
    val health = (vm.health[disk.name] as? HealthState.Ready)?.health ?: return
    val (title, _) = HEALTH_TEXTS.getValue(health.status)
    Surface(shape = PillShape, color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.clip(PillShape).clickable { vm.requestDisk(DiskAction.SMART, disk.name) }) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(healthColor(health.status)))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(title), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun InfoChip(text: String, icon: ImageVector? = null) {
    Surface(shape = PillShape, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            icon?.let {
                Icon(it, contentDescription = null, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
            }
            Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun NoMediaCard(disk: Disk) {
    DetailsCard {
        CardHeader(Icons.Outlined.Album, stringResource(R.string.no_media_title))
        val hint = mapOf(true to R.string.no_media_disc, false to R.string.no_media_card).getValue(disk.isOptical)
        Text(stringResource(hint), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun NoTableCard(vm: DisksViewModel, disk: Disk) {
    DetailsCard {
        CardHeader(Icons.Outlined.TableChart, stringResource(R.string.no_table_title))
        Text(stringResource(R.string.no_table_text), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        FilledTonalButton(onClick = { vm.requestNewTable(disk.name) }, enabled = vm.isAllowed(DiskAction.ERASE, disk)) {
            ButtonContent(Icons.Filled.TableChart, R.string.action_erase)
        }
        vm.blockerOf(DiskAction.ERASE, disk)?.let { BlockerLine(it) }
    }
}

// The volume map: the disk's band, and under a segment the band of what it holds.

/** Colors by what a segment holds: Linux, Windows and other file systems, encrypted, free space. */
@Composable
private fun segmentColors(segment: Segment): Pair<Color, Color> {
    val c = MaterialTheme.colorScheme
    val fs = (segment as? Segment.Part)?.partition?.fs ?: return c.surfaceContainerHigh to c.onSurfaceVariant
    val groups = mapOf(
        setOf("ext4", "f2fs", "btrfs", "xfs", "erofs") to (c.primaryContainer to c.onPrimaryContainer),
        setOf("ntfs", "exfat", "vfat", "bitlocker") to (c.tertiaryContainer to c.onTertiaryContainer),
        setOf("swap", "luks", "lvm", "raid", "iso9660", "extended") to (c.secondaryContainer to c.onSecondaryContainer),
    )
    return groups.entries.firstOrNull { fs in it.key }?.value ?: (c.surfaceContainerHighest to c.onSurface)
}

@Composable
private fun VolumeMap(vm: DisksViewModel, disk: Disk) {
    Band(vm, PartitionMap.build(disk, vm.snapshot))
}

@Composable
private fun Band(vm: DisksViewModel, cells: List<MapCell>) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        cells.forEach { cell -> SegmentColumn(vm, cell, Modifier.weight(cell.weight)) }
    }
}

/** A segment, and right under it the band of the volumes it holds (logical partitions, an open LUKS volume). */
@Composable
private fun SegmentColumn(vm: DisksViewModel, cell: MapCell, modifier: Modifier) {
    val children = PartitionMap.childrenOf(cell.segment, vm.snapshot)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        SegmentCell(vm, cell.segment)
        if (children.isNotEmpty()) Band(vm, PartitionMap.weigh(children, cell.segment.size))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SegmentCell(vm: DisksViewModel, segment: Segment) {
    val context = LocalContext.current
    val (background, content) = segmentColors(segment)
    val isSelected = segment.key == vm.selectedKey
    val stripe = MaterialTheme.colorScheme.outlineVariant
    val partition = (segment as? Segment.Part)?.partition
    val interaction = remember { MutableInteractionSource() }
    val isHovered by interaction.collectIsHoveredAsState()
    val border = listOf(
        isSelected to BorderStroke(3.dp, MaterialTheme.colorScheme.primary),
        isHovered to BorderStroke(2.dp, MaterialTheme.colorScheme.outline),
    ).firstOrNull { it.first }?.second
    Box(
        Modifier.fillMaxWidth().height(BAND_HEIGHT.dp).clip(CELL_SHAPE).background(background)
            .then(Modifier.drawBehind { drawStripes(stripe) }.takeIf { partition == null } ?: Modifier)
            .then(border?.let { Modifier.border(it, CELL_SHAPE) } ?: Modifier)
            .hoverable(interaction)
            .combinedClickable(onClick = { vm.selectSegment(segment.key) }, onDoubleClick = { vm.run(DisksCommand.OPEN) })
            .onSecondaryClick { position -> vm.openMenu(MenuTarget.Segment(segment.key), position) }
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Column(Modifier.align(Alignment.CenterStart)) {
            val title = partition?.let { partitionTitle(context, it) } ?: stringResource(R.string.free_space)
            Text(title, style = MaterialTheme.typography.labelLarge, color = content, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sizeText(segment.size), style = MaterialTheme.typography.bodySmall, color = content.copy(alpha = 0.8f), maxLines = 1)
            partition?.let { Text(contentName(context, it), style = MaterialTheme.typography.bodySmall, color = content.copy(alpha = 0.8f), maxLines = 1) }
        }
        if (partition?.isProtected == true || partition?.isLuks == true) {
            Icon(Icons.Filled.Lock, contentDescription = null, tint = content, modifier = Modifier.align(Alignment.TopEnd).size(14.dp))
        }
    }
}

private fun DrawScope.drawStripes(color: Color) {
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
    Surface(shape = PanelShape, color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(24.dp).animateContentSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

/** The top of a details card: a tonal icon, the title and an optional line under it. */
@Composable
fun CardHeader(icon: ImageVector, title: String, subtitle: String? = null, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconBadge(icon, size = 48.dp, shape = RoundedCornerShape(14.dp))
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        trailing()
    }
}

@Composable
private fun PartitionDetails(vm: DisksViewModel, disk: Disk, p: Partition) {
    val context = LocalContext.current
    DetailsCard {
        CardHeader(
            partitionIcon(p),
            partitionTitle(context, p),
            stringResource(R.string.partition_subtitle, p.name, contentName(context, p), sizeText(p.size)),
        ) {
            if (p.isProtected) InfoChip(stringResource(R.string.badge_system), Icons.Filled.Lock)
        }
        UsageBar(p)
        Spacer(Modifier.height(8.dp))
        InfoRows(partitionRows(vm, p))
        MountRow(vm, p)
        Spacer(Modifier.height(12.dp))
        VolumeActionBar(vm, p)
        blockerLine(vm, p)?.let { BlockerLine(it) }
        if (disk.table == TableKind.MBR && p.isLogical) BlockerLine(Blocker.LOGICAL)
    }
}

/** Why the changes are greyed out, when it is the same reason for all of them. */
private fun blockerLine(vm: DisksViewModel, p: Partition) =
    vm.blockerOf(PartitionAction.FORMAT, p)?.takeIf { it == Blocker.PROTECTED || it == Blocker.SYSTEM_MOUNT }

@Composable
fun BlockerLine(blocker: Blocker) {
    Banner(Icons.Outlined.Lock, stringResource(BLOCKER_TEXTS.getValue(blocker)))
}

/** The icon of a partition by what it holds: encrypted, swap, or a file system. */
private fun partitionIcon(p: Partition): ImageVector = listOf(
    p.isLuks to Icons.Outlined.Lock,
    (p.fs == "swap") to Icons.Outlined.SwapHoriz,
    (p.fs == "extended") to Icons.Outlined.Layers,
).firstOrNull { it.first }?.second ?: Icons.Outlined.PieChart

@Composable
private fun UsageBar(p: Partition) {
    val used = p.used ?: return
    val total = used + (p.available ?: 0)
    if (total <= 0) return
    Spacer(Modifier.height(8.dp))
    LinearProgressIndicator(progress = { used.toFloat() / total }, modifier = Modifier.fillMaxWidth().height(10.dp).clip(PillShape))
    Text(
        stringResource(R.string.usage_text, sizeText(used), sizeText(p.available ?: 0)),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun partitionRows(vm: DisksViewModel, p: Partition): List<Pair<Int, String>> {
    val context = LocalContext.current
    return listOfNotNull(
        R.string.row_size to sizeText(p.size),
        R.string.row_contents to contentName(context, p),
        (R.string.row_fs to fsName(context, p.fs)).takeIf { p.fs != "unknown" },
        (R.string.row_label to p.label).takeIf { p.label.isNotBlank() },
        (R.string.row_type to partTypeName(context, p.type)).takeIf { p.type.isNotBlank() },
        (R.string.row_part_name to p.partName).takeIf { p.partName.isNotBlank() },
        (R.string.row_uuid to p.uuid).takeIf { p.uuid.isNotBlank() },
        R.string.row_device to "/dev/block/${p.name}",
        (R.string.row_start to sizeText(p.start)).takeIf { p.number > 0 },
        (R.string.row_options to optionsText(context, p)).takeIf { p.options?.automount == true || p.options?.readOnly == true },
    )
}

/** The mount point, as a link that opens it in Files when apps can reach it. */
@Composable
private fun MountRow(vm: DisksViewModel, p: Partition) {
    val path = vm.openPathOf(p)
    val text = path ?: p.mountPoint.ifBlank { stringResource(R.string.not_mounted) }
    val colors = MaterialTheme.colorScheme
    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f))
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text(stringResource(R.string.row_mount), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.width(180.dp))
        Text(
            text, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
            color = colors.primary.takeIf { path != null } ?: colors.onSurface,
            textDecoration = TextDecoration.Underline.takeIf { path != null },
            modifier = path?.let { Modifier.clickable { vm.openInFiles(it) } } ?: Modifier,
        )
    }
}

@Composable
fun InfoRows(rows: List<Pair<Int, String>>) {
    rows.forEachIndexed { index, (label, value) ->
        if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Text(stringResource(label), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.widthIn(min = 160.dp).width(180.dp))
            Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        }
    }
}

private class BarButton(val icon: ImageVector, val text: Int, val action: PartitionAction, val run: (DisksViewModel, Partition) -> Unit)

/** The first button of the bar: unlock or lock a LUKS partition, else mount or unmount. */
private val MAIN_BUTTONS: List<Pair<(Partition) -> Boolean, BarButton>> = listOf(
    { p: Partition -> p.isLuks && !p.isUnlocked } to BarButton(Icons.Filled.LockOpen, R.string.action_unlock, PartitionAction.UNLOCK) { vm, p -> vm.request(PartitionAction.UNLOCK, p) },
    { p: Partition -> p.isLuks } to BarButton(Icons.Filled.Lock, R.string.action_lock, PartitionAction.LOCK) { vm, p -> vm.lock(p) },
    { p: Partition -> p.isMounted } to BarButton(Icons.Filled.Stop, R.string.action_unmount, PartitionAction.UNMOUNT) { vm, p -> vm.unmount(p) },
    { _: Partition -> true } to BarButton(Icons.Filled.PlayArrow, R.string.action_mount, PartitionAction.MOUNT) { vm, p -> vm.mount(p) },
)

@Composable
private fun VolumeActionBar(vm: DisksViewModel, p: Partition) {
    val main = MAIN_BUTTONS.first { (applies, _) -> applies(p) }.second
    var isGearOpen by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        FilledTonalButton(onClick = { main.run(vm, p) }, enabled = vm.isAllowed(main.action, p)) { ButtonContent(main.icon, main.text) }
        Spacer(Modifier.width(4.dp))
        ToolButton(Icons.AutoMirrored.Filled.OpenInNew, R.string.action_open, enabled = vm.isAllowed(PartitionAction.OPEN, p) && !p.isLuks) { vm.open(p) }
        Box {
            ToolButton(Icons.Filled.Settings, R.string.action_more_volume) { isGearOpen = true }
            DropdownMenu(expanded = isGearOpen, onDismissRequest = { isGearOpen = false }) {
                MenuRows(gearEntries(vm, p)) { isGearOpen = false }
            }
        }
        Spacer(Modifier.weight(1f))
        ToolButton(Icons.Outlined.Delete, R.string.action_delete, enabled = vm.isAllowed(PartitionAction.DELETE, p)) { vm.requestDelete(p) }
    }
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
        CardHeader(Icons.Outlined.AddCircleOutline, stringResource(R.string.free_space), stringResource(R.string.free_text, sizeText(free.size)))
        Spacer(Modifier.height(8.dp))
        Row {
            FilledTonalButton(onClick = { vm.requestCreate(free) }, enabled = vm.canCreateIn(free)) { ButtonContent(Icons.Filled.Add, R.string.action_create) }
        }
        if (free.isInExtended) Text(stringResource(R.string.free_in_extended), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        vm.blockerOf(DiskAction.CREATE, disk)?.takeIf { !free.isInExtended }?.let { BlockerLine(it) }
    }
}
