package org.lineageos.pcdisks.ui

import androidx.compose.foundation.background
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
import androidx.compose.material.icons.filled.Album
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
import androidx.compose.runtime.remember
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

private val ROW_SHAPE = RoundedCornerShape(12.dp)
const val SIDEBAR_WIDTH = 280

val BUS_ICONS: Map<Bus, ImageVector> = mapOf(
    Bus.NVME to Icons.Filled.Memory, Bus.SATA to Icons.Filled.Storage, Bus.USB to Icons.Filled.Usb,
    Bus.MMC to Icons.Filled.SdCard, Bus.VIRTIO to Icons.Filled.Storage, Bus.SCSI to Icons.Filled.Storage,
    Bus.OTHER to Icons.Filled.Album,
)

@Composable
fun healthColor(status: HealthStatus): Color {
    val colors = MaterialTheme.colorScheme
    return mapOf(
        HealthStatus.GOOD to Color(0xFF2E9E5B),
        HealthStatus.WARNING to Color(0xFFE0A100),
        HealthStatus.FAILING to colors.error,
        HealthStatus.UNKNOWN to colors.outline,
    ).getValue(status)
}

@Composable
fun Sidebar(vm: DisksViewModel) {
    Column(
        Modifier.width(SIDEBAR_WIDTH.dp).fillMaxHeight().background(MaterialTheme.colorScheme.surfaceContainer)
            .verticalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 12.dp),
    ) {
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 12.dp, bottom = 12.dp))
        vm.snapshot.disks.forEach { disk -> DiskRow(vm, disk, disk.name == vm.selectedDisk) }
    }
}

@Composable
private fun DiskRow(vm: DisksViewModel, disk: Disk, isCurrent: Boolean) {
    val context = LocalContext.current
    val interaction = remember { MutableInteractionSource() }
    val isHovered by interaction.collectIsHoveredAsState()
    val colors = MaterialTheme.colorScheme
    val background = listOf(isCurrent to colors.secondaryContainer, isHovered to colors.surfaceContainerHighest)
        .firstOrNull { it.first }?.second ?: Color.Transparent
    val status = (vm.health[disk.name] as? HealthState.Ready)?.health?.status
    Row(
        Modifier.fillMaxWidth().clip(ROW_SHAPE).background(background).hoverable(interaction)
            .clickable { vm.selectDisk(disk.name) }
            .onSecondaryClick { position -> vm.openMenu(MenuTarget.Disk(disk.name), position) }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            Icon(BUS_ICONS.getValue(disk.bus), contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(28.dp))
            status?.let {
                Box(Modifier.align(Alignment.BottomEnd).size(10.dp).clip(CircleShape).background(colors.surfaceContainer).padding(1.5.dp)) {
                    Box(Modifier.fillMaxWidth().height(7.dp).clip(CircleShape).background(healthColor(it)))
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
                stringResource(R.string.disk_subtitle, sizeText(disk.size), stringResource(BUS_NAMES.getValue(disk.bus))),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1,
            )
        }
        if (disk.holdsInstall) {
            Icon(Icons.Filled.Lock, contentDescription = stringResource(R.string.badge_system), tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
        }
    }
}
