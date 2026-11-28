package org.lineageos.pcdisks.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.AddCircleOutline
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.automirrored.filled.FactCheck
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.Eject
import androidx.compose.material.icons.filled.FormatPaint
import androidx.compose.material.icons.filled.MonitorHeart
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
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
import org.lineageos.pcdisks.R
import org.lineageos.pcdisks.DisksDialog
import org.lineageos.pcdisks.Target
import org.lineageos.pcdisks.core.Blocker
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

/** A menu row for a partition action: enabled by the rules, with its shortcut when it has one. */
@Composable
private fun partitionEntry(
    vm: DisksViewModel, p: Partition, text: Int, icon: ImageVector?, action: PartitionAction, command: DisksCommand? = null,
    isDanger: Boolean = false, run: () -> Unit,
): MenuEntry = MenuEntry(
    LocalContext.current.getString(text), icon, command?.let(Shortcuts::keysOf), vm.isAllowed(action, p), isDanger, run,
)

/** Right click on a partition: opening and mounting first, then everything the gear menu has. */
@Composable
fun partitionEntries(vm: DisksViewModel, p: Partition): List<MenuEntry?> = menuOf(listOf(
    partitionEntry(vm, p, R.string.action_open, Icons.AutoMirrored.Filled.OpenInNew, PartitionAction.OPEN, DisksCommand.OPEN) { vm.open(p) },
    partitionEntry(vm, p, R.string.action_mount, Icons.Filled.PlayArrow, PartitionAction.MOUNT, DisksCommand.MOUNT) { vm.mount(p) }
        .takeUnless { p.isMounted || p.isLuks },
    partitionEntry(vm, p, R.string.action_unmount, Icons.Filled.Eject, PartitionAction.UNMOUNT, DisksCommand.UNMOUNT) { vm.unmount(p) }
        .takeIf { p.isMounted },
    partitionEntry(vm, p, R.string.action_unlock, Icons.Filled.LockOpen, PartitionAction.UNLOCK) { vm.request(PartitionAction.UNLOCK, p) }
        .takeIf { p.isLuks && !p.isUnlocked },
    partitionEntry(vm, p, R.string.action_lock, Icons.Filled.Lock, PartitionAction.LOCK) { vm.lock(p) }.takeIf { p.isUnlocked },
), *gearGroups(vm, p).toTypedArray())

/** The volume's gear menu. */
@Composable
fun gearEntries(vm: DisksViewModel, p: Partition): List<MenuEntry?> = menuOf(*gearGroups(vm, p).toTypedArray())

@Composable
private fun gearGroups(vm: DisksViewModel, p: Partition): List<List<MenuEntry?>> = listOf(
    listOf(partitionEntry(vm, p, R.string.action_format_partition, Icons.Filled.FormatPaint, PartitionAction.FORMAT, DisksCommand.FORMAT, isDanger = true) {
        vm.requestFormat(p)
    },
    partitionEntry(vm, p, R.string.action_edit_partition, Icons.Filled.Tune, PartitionAction.EDIT) { vm.request(PartitionAction.EDIT, p) },
    partitionEntry(vm, p, R.string.action_label, Icons.Filled.DriveFileRenameOutline, PartitionAction.LABEL, DisksCommand.LABEL) {
        vm.requestLabel(p)
    },
    partitionEntry(vm, p, R.string.action_change_passphrase, Icons.Filled.Key, PartitionAction.CHANGE_PASS) {
        vm.request(PartitionAction.CHANGE_PASS, p)
    }.takeIf { p.isLuks },
    partitionEntry(vm, p, R.string.action_resize, Icons.Filled.OpenInFull, PartitionAction.RESIZE) { vm.request(PartitionAction.RESIZE, p) },
    partitionEntry(vm, p, R.string.action_check, Icons.AutoMirrored.Filled.FactCheck, PartitionAction.CHECK) { vm.check(p, repair = false) },
    partitionEntry(vm, p, R.string.action_repair, Icons.Filled.Build, PartitionAction.REPAIR) { vm.requestRepair(p) },
    partitionEntry(vm, p, R.string.action_own, Icons.Filled.Person, PartitionAction.OWN) { vm.request(PartitionAction.OWN, p) },
    partitionEntry(vm, p, R.string.action_options, Icons.Filled.Settings, PartitionAction.OPTIONS) { vm.request(PartitionAction.OPTIONS, p) }),
    listOf(partitionEntry(vm, p, R.string.action_image_save_partition, Icons.Filled.SaveAlt, PartitionAction.IMAGE_SAVE) {
        vm.saveImage(Target.Volume(p))
    },
    partitionEntry(vm, p, R.string.action_image_restore_partition, Icons.Filled.Restore, PartitionAction.IMAGE_RESTORE, isDanger = true) {
        vm.restoreImage(Target.Volume(p))
    },
    partitionEntry(vm, p, R.string.action_bench_partition, Icons.Filled.Speed, PartitionAction.BENCH) { vm.request(PartitionAction.BENCH, p) }),
    listOf(partitionEntry(vm, p, R.string.action_delete, Icons.Filled.Delete, PartitionAction.DELETE, DisksCommand.DELETE, isDanger = true) {
        vm.requestDelete(p)
    }),
)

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

/** The disk menu (the header's and the sidebar's right click); entries a disk cannot have are left out. */
@Composable
fun diskEntries(vm: DisksViewModel, name: String): List<MenuEntry?> {
    val context = LocalContext.current
    val disk = vm.snapshot.disk(name) ?: return emptyList()
    fun entry(text: Int, icon: ImageVector, action: DiskAction, isDanger: Boolean = false, run: () -> Unit) =
        MenuEntry(context.getString(text), icon, null, vm.isAllowed(action, disk), isDanger, run)
            .takeIf { vm.blockerOf(action, disk) != Blocker.NOT_AVAILABLE }
    return menuOf(
        listOf(entry(R.string.action_erase, Icons.Filled.DeleteSweep, DiskAction.ERASE, isDanger = true) { vm.requestDisk(DiskAction.ERASE, name) }),
        listOf(entry(R.string.action_image_save_disk, Icons.Filled.SaveAlt, DiskAction.IMAGE_SAVE) { vm.saveImage(Target.WholeDisk(name)) },
        entry(R.string.action_image_restore_disk, Icons.Filled.Restore, DiskAction.IMAGE_RESTORE, isDanger = true) {
            vm.restoreImage(Target.WholeDisk(name))
        }),
        listOf(entry(R.string.action_smart, Icons.Filled.MonitorHeart, DiskAction.SMART) { vm.requestDisk(DiskAction.SMART, name) },
        entry(R.string.action_power_settings, Icons.Filled.Bolt, DiskAction.POWER) { vm.requestDisk(DiskAction.POWER, name) },
        entry(R.string.action_bench_disk, Icons.Filled.Speed, DiskAction.BENCH) { vm.requestDisk(DiskAction.BENCH, name) }),
        listOf(entry(R.string.action_eject_media, Icons.Filled.Eject, DiskAction.EJECT) { vm.eject(name) },
        entry(R.string.action_power_off, Icons.Filled.PowerSettingsNew, DiskAction.POWER_OFF) { vm.requestDisk(DiskAction.POWER_OFF, name) },
        entry(R.string.action_detach, Icons.Filled.LinkOff, DiskAction.DETACH) { vm.detach(name) }),
        listOf(MenuEntry(context.getString(R.string.action_refresh), Icons.Filled.Refresh, Shortcuts.keysOf(DisksCommand.REFRESH)) {
            vm.run(DisksCommand.REFRESH)
        }),
    )
}

/** The app menu, above the disk list. */
@Composable
fun appEntries(vm: DisksViewModel): List<MenuEntry?> {
    val context = LocalContext.current
    return listOf(
        MenuEntry(context.getString(R.string.action_attach), Icons.Filled.AttachFile, enabled = vm.job == null) {
            vm.dialog = DisksDialog.AttachImage
        },
        MenuEntry(context.getString(R.string.action_shortcuts), Icons.Filled.Keyboard, Shortcuts.keysOf(DisksCommand.SHORTCUTS)) {
            vm.dialog = DisksDialog.Shortcuts
        },
    )
}

/** Groups of entries with a divider between them; entries a partition or disk does not have are left out. */
private fun menuOf(vararg groups: List<MenuEntry?>): List<MenuEntry?> =
    groups.map { it.filterNotNull() }.filter { it.isNotEmpty() }.flatMapIndexed { i, group -> listOf<MenuEntry?>(null).take(minOf(i, 1)) + group }
