package org.lineageos.pcdisks.ui

import android.app.Activity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.MonitorHeart
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material.icons.filled.ViewWeek
import androidx.compose.material.icons.filled.WifiTetheringError
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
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
import androidx.compose.foundation.focusable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.lineageos.pcdisks.DisksDialog
import org.lineageos.pcdisks.DisksViewModel
import org.lineageos.pcdisks.LoadState
import org.lineageos.pcdisks.Pane
import org.lineageos.pcdisks.R
import org.lineageos.pcdisks.core.Disk
import org.lineageos.pcdisks.core.DiskAction
import org.lineageos.pcdisks.core.DisksCommand
import org.lineageos.pcdisks.core.Shortcuts

@Composable
fun DisksScreen(vm: DisksViewModel) {
    val context = LocalContext.current
    val activity = context as Activity
    val snackbar = remember { SnackbarHostState() }
    val focus = remember { FocusRequester() }

    LaunchedEffect(Unit) { for (action in vm.activityActions) action(activity) }
    LaunchedEffect(Unit) { for (m in vm.messages) snackbar.showSnackbar(context.getString(m.text, *m.args.toTypedArray())) }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    Box(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer)
            .onPreviewKeyEvent { handleKey(vm, it) }.focusRequester(focus).focusable(),
    ) {
        STATE_VIEWS.getValue(vm.loadState)(vm)
        ContextMenuHost(vm)
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
    }
    DisksDialogs(vm)
}

private val STATE_VIEWS: Map<LoadState, @Composable (DisksViewModel) -> Unit> = mapOf(
    LoadState.LOADING to { _ -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() } },
    LoadState.UNREACHABLE to { vm ->
        CenteredMessage(Icons.Filled.WifiTetheringError, R.string.state_unreachable, R.string.action_retry) { vm.retry() }
    },
    LoadState.READY to { vm -> ReadyView(vm) },
)

@Composable
private fun ReadyView(vm: DisksViewModel) {
    Row(Modifier.fillMaxSize()) {
        Sidebar(vm)
        Column(Modifier.weight(1f).fillMaxSize().padding(top = 4.dp, end = 4.dp, bottom = 4.dp)) {
            val disk = vm.currentDisk
            HeaderBar(vm, disk)
            Column(Modifier.fillMaxSize().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface)) {
                JobBar(vm)
                if (disk == null) return@Column CenteredMessage(Icons.Filled.Storage, R.string.state_no_disks)
                PANE_VIEWS.getValue(vm.pane)(vm, disk)
            }
        }
    }
}

private val PANE_VIEWS: Map<Pane, @Composable (DisksViewModel, Disk) -> Unit> = mapOf(
    Pane.PARTITIONS to { vm, disk -> PartitionsView(vm, disk) },
    Pane.HEALTH to { vm, disk -> HealthView(vm, disk) },
)

@Composable
private fun CenteredMessage(icon: ImageVector, text: Int, action: Int? = null, onAction: () -> Unit = {}) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.outline, modifier = Modifier.size(72.dp))
        Spacer(Modifier.height(12.dp))
        Text(stringResource(text), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        action?.let {
            Spacer(Modifier.height(16.dp))
            FilledTonalButton(onClick = onAction) { Text(stringResource(it)) }
        }
    }
}

private val PANES: List<Triple<Pane, ImageVector, Int>> = listOf(
    Triple(Pane.PARTITIONS, Icons.Filled.ViewWeek, R.string.pane_partitions),
    Triple(Pane.HEALTH, Icons.Filled.MonitorHeart, R.string.pane_health),
)

@Composable
private fun HeaderBar(vm: DisksViewModel, disk: Disk?) {
    Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        PANES.forEach { (pane, icon, label) ->
            FilterChip(
                selected = vm.pane == pane, onClick = { vm.pane = pane },
                label = { Text(stringResource(label)) },
                leadingIcon = { Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp)) },
                modifier = Modifier.padding(end = 8.dp),
            )
        }
        Spacer(Modifier.weight(1f))
        ToolButton(Icons.Filled.Refresh, R.string.action_refresh) { vm.run(DisksCommand.REFRESH) }
        disk?.let { d ->
            ToolButton(Icons.Filled.TableChart, R.string.action_new_table, enabled = vm.isAllowed(DiskAction.NEW_TABLE, d)) {
                vm.requestNewTable(d.name)
            }
        }
        MainMenu(vm, disk)
    }
}

@Composable
private fun MainMenu(vm: DisksViewModel, disk: Disk?) {
    var isOpen by remember { mutableStateOf(false) }
    val context = LocalContext.current
    Box {
        ToolButton(Icons.Filled.MoreVert, R.string.action_more) { isOpen = true }
        DropdownMenu(expanded = isOpen, onDismissRequest = { isOpen = false }) {
            val partition = vm.selectedPartition
            val entries = partition?.let { partitionEntries(vm, it) + null }.orEmpty() + disk?.let { diskEntries(vm, it.name) + null }.orEmpty() +
                MenuEntry(context.getString(R.string.action_shortcuts), Icons.Filled.Keyboard, Shortcuts.keysOf(DisksCommand.SHORTCUTS)) {
                    vm.dialog = DisksDialog.Shortcuts
                }
            MenuRows(entries) { isOpen = false }
        }
    }
}

/** While a change runs on the disk: what it is doing. */
@Composable
private fun JobBar(vm: DisksViewModel) {
    val job = vm.job ?: return
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.secondaryContainer).padding(horizontal = 24.dp, vertical = 10.dp)) {
        Text(
            stringResource(R.string.job_line, stringResource(job.title), stringResource(STEP_TEXTS.getValue(job.step))),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        Spacer(Modifier.height(6.dp))
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

/** An icon button with a tooltip, for the header. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ToolButton(icon: ImageVector, label: Int, enabled: Boolean = true, onClick: () -> Unit) {
    val text = stringResource(label)
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(text) } },
        state = rememberTooltipState(),
    ) {
        IconButton(onClick = onClick, enabled = enabled) { Icon(icon, contentDescription = text) }
    }
}

private fun handleKey(vm: DisksViewModel, event: KeyEvent): Boolean {
    if (event.type != KeyEventType.KeyDown || vm.dialog != null) return false
    val command = event.toChord()?.let { Shortcuts.commandFor(it, vm.isTyping) } ?: return false
    vm.run(command)
    return true
}
