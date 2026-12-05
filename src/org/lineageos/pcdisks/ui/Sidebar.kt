package org.lineageos.pcdisks.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.SdStorage
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.SdCard
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.lineageos.pcdisks.DisksViewModel
import org.lineageos.pcdisks.HealthState
import org.lineageos.pcdisks.MenuTarget
import org.lineageos.pcdisks.R
import org.lineageos.pcdisks.core.Bus
import org.lineageos.pcdisks.core.Disk
import org.lineageos.pcdisks.core.HealthStatus

private val ROW_SHAPE = RoundedCornerShape(16.dp)
const val SIDEBAR_WIDTH = 280

private val CARD_READER = Regex("(?i)card|reader|\\bsd\\b|mmc")

/** The first rule that fits picks a disk's icon: discs, images, cards, USB, NVMe, then SSD or hard disk. */
private val ICON_RULES: List<Pair<(Disk) -> Boolean, ImageVector>> = listOf(
    { d: Disk -> d.isOptical } to Icons.Filled.Album,
    { d: Disk -> d.isLoop } to Icons.AutoMirrored.Filled.InsertDriveFile,
    { d: Disk -> d.bus == Bus.MMC } to Icons.Filled.SdCard,
    { d: Disk -> d.bus == Bus.USB && (!d.hasMedia || CARD_READER.containsMatchIn(d.model)) } to Icons.Filled.SdCard,
    { d: Disk -> d.bus == Bus.USB } to Icons.Filled.Usb,
    { d: Disk -> d.bus == Bus.NVME } to Icons.Filled.Memory,
    { d: Disk -> !d.isRotational } to Icons.Filled.SdStorage,
    { _: Disk -> true } to Icons.Filled.Storage,
)

fun diskIcon(disk: Disk): ImageVector = ICON_RULES.first { (applies, _) -> applies(disk) }.second

/** The health of a disk as a theme color: the dynamic scheme has no fixed green or amber, so good is primary. */
@Composable
fun healthColor(status: HealthStatus): Color {
    val colors = MaterialTheme.colorScheme
    return mapOf(
        HealthStatus.GOOD to colors.primary,
        HealthStatus.WARNING to colors.tertiary,
        HealthStatus.FAILING to colors.error,
        HealthStatus.UNKNOWN to colors.outline,
    ).getValue(status)
}

@Composable
fun Sidebar(vm: DisksViewModel) {
    Column(
        Modifier.width(SIDEBAR_WIDTH.dp).fillMaxHeight().background(MaterialTheme.colorScheme.surfaceContainer)
            .verticalScroll(rememberScrollState()).padding(start = 12.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(Modifier.padding(start = 8.dp, bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            IconBadge(
                Icons.Filled.Storage,
                size = 40.dp,
                shape = RoundedCornerShape(12.dp),
                container = MaterialTheme.colorScheme.primary,
                content = MaterialTheme.colorScheme.onPrimary,
            )
            Spacer(Modifier.width(12.dp))
            Text(
                stringResource(R.string.app_name),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            AppMenu(vm)
        }
        vm.snapshot.disks.forEach { disk -> DiskRow(vm, disk, disk.name == vm.selectedDisk) }
    }
}

@Composable
private fun DiskRow(vm: DisksViewModel, disk: Disk, isCurrent: Boolean) {
    val context = LocalContext.current
    val interaction = remember { MutableInteractionSource() }
    val isHovered by interaction.collectIsHoveredAsState()
    val colors = MaterialTheme.colorScheme
    val background = hoverColor(isHovered, isCurrent)
    val status = (vm.health[disk.name] as? HealthState.Ready)?.health?.status
    Row(
        Modifier.fillMaxWidth().clip(ROW_SHAPE).background(background).hoverable(interaction)
            .clickable { vm.selectDisk(disk.name) }
            .onSecondaryClick { position -> vm.openMenu(MenuTarget.Disk(disk.name), position) }
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            IconBadge(
                diskIcon(disk),
                size = 40.dp,
                shape = RoundedCornerShape(12.dp),
                container = if (isCurrent) colors.primaryContainer else colors.surfaceContainerHighest,
                content = if (isCurrent) colors.onPrimaryContainer else colors.onSurfaceVariant,
            )
            status?.let {
                Box(Modifier.align(Alignment.BottomEnd).size(13.dp).clip(CircleShape).background(colors.surfaceContainer).padding(2.dp)) {
                    Box(Modifier.fillMaxWidth().height(9.dp).clip(CircleShape).background(healthColor(it)))
                }
            }
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                diskTitle(context, disk), style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                diskSubtitle(disk), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (disk.holdsInstall) {
            Icon(Icons.Filled.Lock, contentDescription = stringResource(R.string.badge_system), tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
        }
    }
}

/** "500 GB · NVMe", "No media · USB", the image's file name for an attached image. */
@Composable
private fun diskSubtitle(disk: Disk): String {
    val bus = stringResource(BUS_NAMES.getValue(disk.bus))
    val first = listOf(disk.image.takeIf { disk.isLoop && it.isNotBlank() }, stringResource(R.string.no_media).takeIf { !disk.hasMedia })
        .firstNotNullOfOrNull { it } ?: sizeText(disk.size)
    return stringResource(R.string.disk_subtitle, first, bus)
}

@Composable
private fun AppMenu(vm: DisksViewModel) {
    var isOpen by remember { mutableStateOf(false) }
    Box {
        ToolButton(Icons.Filled.MoreVert, R.string.action_app_menu) { isOpen = true }
        DropdownMenu(expanded = isOpen, onDismissRequest = { isOpen = false }) {
            MenuRows(appEntries(vm)) { isOpen = false }
        }
    }
}
