package org.lineageos.pcdisks.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.AddCircleOutline
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.Eject
import androidx.compose.material.icons.filled.FormatPaint
import androidx.compose.material.icons.filled.MonitorHeart
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.lineageos.pcdisks.DisksViewModel
import org.lineageos.pcdisks.MenuTarget
import org.lineageos.pcdisks.Pane
import org.lineageos.pcdisks.R
import org.lineageos.pcdisks.core.DiskAction
import org.lineageos.pcdisks.core.DisksCommand
import org.lineageos.pcdisks.core.FreeSpace
import org.lineageos.pcdisks.core.Partition
import org.lineageos.pcdisks.core.PartitionAction
import org.lineageos.pcdisks.core.Segment
import org.lineageos.pcdisks.core.Shortcuts

/** A menu row; a null entry in a list is a divider. */
data class MenuEntry(
    val label: String,
    val icon: ImageVector? = null,
    val shortcut: String? = null,
    val enabled: Boolean = true,
    val isDanger: Boolean = false,
    val onClick: () -> Unit,
)

@Composable
fun MenuRows(entries: List<MenuEntry?>, onDone: () -> Unit) {
    entries.dropWhile { it == null }.forEach { entry ->
        if (entry == null) return@forEach HorizontalDivider()
        val color = if (entry.isDanger && entry.enabled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
        DropdownMenuItem(
            text = { Text(entry.label, color = color.copy(alpha = if (entry.enabled) 1f else 0.38f)) },
            onClick = {
                onDone()
                entry.onClick()
            },
            enabled = entry.enabled,
            leadingIcon = entry.icon?.let { icon -> { Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp)) } },
            trailingIcon = entry.shortcut?.let { keys ->
                { Text(keys, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            },
        )
    }
}

/** The open context menu, at the click. */
@Composable
fun ContextMenuHost(vm: DisksViewModel) {
    val request = vm.menu ?: return
    val entries = MENUS.getValue(request.target.javaClass)(vm, request.target)
    Box(Modifier.offset { request.position }) {
        DropdownMenu(expanded = true, onDismissRequest = { vm.menu = null }) {
            MenuRows(entries) { vm.menu = null }
        }
    }
}

private val MENUS: Map<Class<out MenuTarget>, @Composable (DisksViewModel, MenuTarget) -> List<MenuEntry?>> = mapOf(
    MenuTarget.Segment::class.java to { vm, _ -> segmentEntries(vm, vm.selectedSegment) },
    MenuTarget.Disk::class.java to { vm, target -> diskEntries(vm, (target as MenuTarget.Disk).name) },
)

@Composable
private fun segmentEntries(vm: DisksViewModel, segment: Segment?): List<MenuEntry?> = when (segment) {
    is Segment.Part -> partitionEntries(vm, segment.partition)
    is Segment.Free -> freeEntries(vm, segment.space)
    null -> emptyList()
}

@Composable
fun partitionEntries(vm: DisksViewModel, p: Partition): List<MenuEntry?> {
    val context = LocalContext.current
    fun entry(text: Int, icon: ImageVector, action: PartitionAction, command: DisksCommand, isDanger: Boolean = false, run: () -> Unit) =
        MenuEntry(context.getString(text), icon, Shortcuts.keysOf(command), vm.isAllowed(action, p), isDanger, run)
    return listOf(
        entry(R.string.action_open, Icons.AutoMirrored.Filled.OpenInNew, PartitionAction.OPEN, DisksCommand.OPEN) { vm.open(p) },
        entry(R.string.action_mount, Icons.Filled.PlayArrow, PartitionAction.MOUNT, DisksCommand.MOUNT) { vm.mount(p) }
            .takeUnless { p.isMounted },
        entry(R.string.action_unmount, Icons.Filled.Eject, PartitionAction.UNMOUNT, DisksCommand.UNMOUNT) { vm.unmount(p) }
            .takeIf { p.isMounted },
        null,
        entry(R.string.action_label, Icons.Filled.DriveFileRenameOutline, PartitionAction.LABEL, DisksCommand.LABEL) { vm.requestLabel(p) },
        entry(R.string.action_format, Icons.Filled.FormatPaint, PartitionAction.FORMAT, DisksCommand.FORMAT, isDanger = true) {
            vm.requestFormat(p)
        },
        entry(R.string.action_delete, Icons.Filled.Delete, PartitionAction.DELETE, DisksCommand.DELETE, isDanger = true) {
            vm.requestDelete(p)
        },
    )
}

@Composable
private fun freeEntries(vm: DisksViewModel, free: FreeSpace): List<MenuEntry?> {
    val context = LocalContext.current
    val disk = vm.snapshot.disk(free.disk) ?: return emptyList()
    return listOf(
        MenuEntry(
            context.getString(R.string.action_create), Icons.Filled.AddCircleOutline, Shortcuts.keysOf(DisksCommand.CREATE),
            vm.isAllowed(DiskAction.CREATE, disk),
        ) { vm.requestCreate(free) },
    )
}

@Composable
fun diskEntries(vm: DisksViewModel, name: String): List<MenuEntry?> {
    val context = LocalContext.current
    val disk = vm.snapshot.disk(name) ?: return emptyList()
    return listOf(
        MenuEntry(context.getString(R.string.action_refresh), Icons.Filled.Refresh, Shortcuts.keysOf(DisksCommand.REFRESH)) {
            vm.run(DisksCommand.REFRESH)
        },
        MenuEntry(context.getString(R.string.action_health), Icons.Filled.MonitorHeart, Shortcuts.keysOf(DisksCommand.SHOW_HEALTH)) {
            vm.pane = Pane.HEALTH
        },
        null,
        MenuEntry(
            context.getString(R.string.action_new_table), Icons.Filled.TableChart, Shortcuts.keysOf(DisksCommand.NEW_TABLE),
            vm.isAllowed(DiskAction.NEW_TABLE, disk), isDanger = true,
        ) { vm.requestNewTable(name) },
    )
}
