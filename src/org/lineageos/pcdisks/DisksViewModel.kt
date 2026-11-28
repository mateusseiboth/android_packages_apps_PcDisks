package org.lineageos.pcdisks

import android.app.Activity
import android.app.Application
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.IntOffset
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.lineageos.pcdisks.core.DaemonResult
import org.lineageos.pcdisks.core.Disk
import org.lineageos.pcdisks.core.DiskAction
import org.lineageos.pcdisks.core.DiskError
import org.lineageos.pcdisks.core.DiskSnapshot
import org.lineageos.pcdisks.core.DisksClient
import org.lineageos.pcdisks.core.DisksCommand
import org.lineageos.pcdisks.core.FormatKind
import org.lineageos.pcdisks.core.FreeSpace
import org.lineageos.pcdisks.core.JobStep
import org.lineageos.pcdisks.core.Partition
import org.lineageos.pcdisks.core.PartitionAction
import org.lineageos.pcdisks.core.PartitionMap
import org.lineageos.pcdisks.core.Rules
import org.lineageos.pcdisks.core.Segment
import org.lineageos.pcdisks.core.TableKind
import org.lineageos.pcdisks.core.VolumeLink

private const val TAG = "PcDisks"
private const val POLL_MS = 10_000L

/** The answer of a step that may fail; null error when it worked. */
private class Outcome(val error: DiskError?)

/** The Disks window: what pc-disksd lists, the selection, dialogs, menus and the running operation. */
class DisksViewModel(app: Application) : AndroidViewModel(app) {
    private val vold = VoldVolumes(app)

    var snapshot by mutableStateOf(DiskSnapshot.EMPTY)
        private set
    var volumes by mutableStateOf<Map<String, VolumeLink>>(emptyMap())
        private set
    var loadState by mutableStateOf(LoadState.LOADING)
        private set
    val health = mutableStateMapOf<String, HealthState>()
    var selectedDisk by mutableStateOf<String?>(null)
        private set
    var selectedKey by mutableStateOf<String?>(null)
        private set
    var pane by mutableStateOf(Pane.PARTITIONS)
    var job by mutableStateOf<JobState?>(null)
        private set
    var dialog by mutableStateOf<DisksDialog?>(null)
    var menu by mutableStateOf<ContextMenuRequest?>(null)
    var isTyping by mutableStateOf(false)

    val messages = Channel<UiMessage>(Channel.BUFFERED)

    /** Things only the activity can do (start Files). */
    val activityActions = Channel<(Activity) -> Unit>(Channel.BUFFERED)
    private var watching: Job? = null

    val currentDisk: Disk? get() = snapshot.disk(selectedDisk)
    val segments: List<Segment> get() = currentDisk?.let { PartitionMap.segmentsOf(it, snapshot) }.orEmpty()
    val selectedSegment: Segment? get() = segments.firstOrNull { it.key == selectedKey }
    val selectedPartition: Partition? get() = (selectedSegment as? Segment.Part)?.partition
    val selectedFree: FreeSpace? get() = (selectedSegment as? Segment.Free)?.space

    private val commands: Map<DisksCommand, () -> Unit> = mapOf(
        DisksCommand.REFRESH to { refresh(withHealth = true) },
        DisksCommand.OPEN to { selectedPartition?.let(::open) ?: selectedFree?.let(::requestCreate) },
        DisksCommand.MOUNT to { selectedPartition?.let(::mount) },
        DisksCommand.UNMOUNT to { selectedPartition?.let(::unmount) },
        DisksCommand.FORMAT to { selectedPartition?.let(::requestFormat) },
        DisksCommand.LABEL to { selectedPartition?.let(::requestLabel) },
        DisksCommand.DELETE to { selectedPartition?.let(::requestDelete) },
        DisksCommand.CREATE to { (selectedFree ?: currentDisk?.let { snapshot.freeOf(it.name).firstOrNull() })?.let(::requestCreate) },
        DisksCommand.NEW_TABLE to { currentDisk?.let { requestNewTable(it.name) } },
        DisksCommand.NEXT_SEGMENT to { moveSegment(1) },
        DisksCommand.PREVIOUS_SEGMENT to { moveSegment(-1) },
        DisksCommand.NEXT_DISK to { moveDisk(1) },
        DisksCommand.PREVIOUS_DISK to { moveDisk(-1) },
        DisksCommand.SHOW_PARTITIONS to { pane = Pane.PARTITIONS },
        DisksCommand.SHOW_HEALTH to { pane = Pane.HEALTH },
        DisksCommand.SHORTCUTS to { dialog = DisksDialog.Shortcuts },
        DisksCommand.ESCAPE to { menu = null },
    )

    init {
        vold.watch { refresh() }
        refresh()
    }

    fun run(command: DisksCommand) {
        if (dialog != null && command != DisksCommand.ESCAPE) return
        commands.getValue(command)()
    }

    // State.

    fun diskOf(p: Partition): Disk? = snapshot.disk(p.disk)

    fun volumeOf(p: Partition): VolumeLink? = volumes[p.name]

    fun blockerOf(action: PartitionAction, p: Partition) = diskOf(p)?.let { Rules.check(action, p, it, volumeOf(p), snapshot) }

    fun isAllowed(action: PartitionAction, p: Partition): Boolean = job == null && diskOf(p) != null && blockerOf(action, p) == null

    fun isAllowed(action: DiskAction, disk: Disk): Boolean = job == null && Rules.checkDisk(action, disk, snapshot, volumes) == null

    fun blockerOf(action: DiskAction, disk: Disk) = Rules.checkDisk(action, disk, snapshot, volumes)

    /** Where Files can open the partition now, or null when it is not mounted where apps see it. */
    fun openPathOf(p: Partition): String? = p.mountPoint.takeIf { p.isOurs } ?: volumeOf(p)?.takeIf { it.isMounted }?.path

    // Loading.

    fun startWatching() {
        watching?.cancel()
        watching = viewModelScope.launch {
            while (isActive) {
                delay(POLL_MS)
                if (job == null && dialog == null) refresh()
            }
        }
    }

    fun stopWatching() {
        watching?.cancel()
        watching = null
    }

    fun refresh(withHealth: Boolean = false) = viewModelScope.launch {
        val result = io { DaemonConnection.withClient { it.list() } }
        if (result !is DaemonResult.Ok) {
            loadState = LoadState.UNREACHABLE.takeIf { snapshot.disks.isEmpty() } ?: loadState
            return@launch
        }
        val links = io { vold.linksFor(result.value.partitions) }
        apply(result.value, links)
        if (withHealth) currentDisk?.let { health.remove(it.name) }
        snapshot.disks.filter { it.name !in health }.forEach { loadHealth(it.name) }
    }

    private fun apply(next: DiskSnapshot, links: Map<String, VolumeLink>) {
        snapshot = next
        volumes = links
        loadState = LoadState.READY
        if (snapshot.disk(selectedDisk) == null) selectedDisk = next.disks.firstOrNull()?.name
        if (segments.none { it.key == selectedKey }) selectedKey = segments.firstOrNull()?.key
        health.keys.filter { snapshot.disk(it) == null }.forEach { health.remove(it) }
    }

    private fun loadHealth(disk: String) {
        health[disk] = HealthState.Loading
        viewModelScope.launch {
            val result = io { DaemonConnection.withClient { it.health(disk) } }
            health[disk] = when (result) {
                is DaemonResult.Ok -> HealthState.Ready(result.value)
                is DaemonResult.Failed -> HealthState.Unavailable(result.error)
                null -> HealthState.Unavailable(DiskError.UNREACHABLE)
            }
        }
    }

    fun retry() {
        loadState = LoadState.LOADING
        refresh()
    }

    // Selection.

    fun selectDisk(name: String) {
        if (name == selectedDisk) return
        selectedDisk = name
        selectedKey = segments.firstOrNull()?.key
    }

    fun selectSegment(key: String) {
        selectedKey = key
    }

    private fun moveSegment(step: Int) {
        val keys = segments.map { it.key }
        val index = keys.indexOf(selectedKey)
        keys.getOrNull((index + step).coerceIn(0, keys.lastIndex.coerceAtLeast(0)))?.let { selectedKey = it }
    }

    private fun moveDisk(step: Int) {
        val names = snapshot.disks.map { it.name }
        val index = names.indexOf(selectedDisk)
        names.getOrNull((index + step).coerceIn(0, names.lastIndex.coerceAtLeast(0)))?.let(::selectDisk)
    }

    fun openMenu(target: MenuTarget, position: IntOffset) {
        if (target is MenuTarget.Segment) selectedKey = target.key
        if (target is MenuTarget.Disk) selectDisk(target.name)
        menu = ContextMenuRequest(target, position)
    }

    // Mounting.

    fun open(p: Partition) {
        if (!isAllowed(PartitionAction.OPEN, p)) return
        viewModelScope.launch {
            val path = openPathOf(p) ?: io { mountFor(p) }
            if (path == null) return@launch say(R.string.message_mount_failed, labelOf(p))
            activityActions.trySend { activity -> if (!FilesBridge.open(activity, path)) say(R.string.message_no_files) }
            refresh()
        }
    }

    fun mount(p: Partition) {
        if (!isAllowed(PartitionAction.MOUNT, p)) return
        viewModelScope.launch {
            val path = io { mountFor(p) }
            refresh()
            say(path?.let { R.string.message_mounted } ?: R.string.message_mount_failed, labelOf(p))
        }
    }

    /** Through vold for its volumes, else pc-disksd; the path Files opens, or null. */
    private fun mountFor(p: Partition): String? {
        val volume = volumeOf(p)
        if (volume != null) {
            if (!vold.mount(volume.id)) return null
            return vold.linksFor(listOf(p))[p.name]?.path
        }
        val result = DaemonConnection.withClient { it.mount(p.name) }
        if (result is DaemonResult.Failed) Log.w(TAG, "Cannot mount ${p.name}: ${result.error} ${result.detail}")
        return (result as? DaemonResult.Ok)?.value
    }

    fun unmount(p: Partition) {
        if (!isAllowed(PartitionAction.UNMOUNT, p)) return
        viewModelScope.launch {
            val outcome = io { DaemonConnection.withClient { client -> Outcome(releaseMount(client, p)) } }
            val error = outcome?.error ?: DiskError.UNREACHABLE.takeIf { outcome == null }
            refresh()
            say(error?.let(::errorText) ?: R.string.message_unmounted, labelOf(p))
        }
    }

    /** Unmounts what Disks or vold mounted, so the partition can be changed; null when done. */
    private fun releaseMount(client: DisksClient, p: Partition): DiskError? {
        val volume = volumeOf(p)?.takeIf { it.isMounted }
        if (volume != null) return DiskError.UNMOUNT_FAILED.takeUnless { vold.unmount(volume.id) }
        if (!p.isOurs) return null
        return (client.unmount(p.name) as? DaemonResult.Failed)?.error
    }

    private fun restoreMount(client: DisksClient, p: Partition, wasOurs: Boolean, volume: VolumeLink?) {
        if (volume?.isMounted == true) vold.mount(volume.id)
        if (wasOurs) client.mount(p.name)
    }

    // Changes.

    fun requestFormat(p: Partition) {
        if (isAllowed(PartitionAction.FORMAT, p)) dialog = DisksDialog.Format(p)
    }

    fun requestLabel(p: Partition) {
        if (isAllowed(PartitionAction.LABEL, p)) dialog = DisksDialog.Label(p)
    }

    fun requestDelete(p: Partition) {
        if (isAllowed(PartitionAction.DELETE, p)) dialog = DisksDialog.ConfirmDelete(p)
    }

    fun requestCreate(free: FreeSpace) {
        val disk = snapshot.disk(free.disk) ?: return
        if (isAllowed(DiskAction.CREATE, disk)) dialog = DisksDialog.Create(free)
    }

    fun requestNewTable(disk: String) {
        val d = snapshot.disk(disk) ?: return
        if (isAllowed(DiskAction.NEW_TABLE, d)) dialog = DisksDialog.NewTable(disk)
    }

    fun format(p: Partition, kind: FormatKind, label: String) = runJob(R.string.job_format, p.disk) { client, onStep ->
        val volume = volumeOf(p)
        releaseMount(client, p)?.let { return@runJob DaemonResult.Failed(it) }
        client.format(p.name, kind, label, onStep).also { if (it is DaemonResult.Ok) restoreMount(client, p, p.isOurs, volume) }
    }

    fun setLabel(p: Partition, label: String) = runJob(R.string.job_label, p.disk) { client, _ ->
        val volume = volumeOf(p)
        releaseMount(client, p)?.let { return@runJob DaemonResult.Failed(it) }
        val result = client.setLabel(p.name, label)
        restoreMount(client, p, p.isOurs, volume)
        result
    }

    fun delete(p: Partition) = runJob(R.string.job_delete, p.disk) { client, _ ->
        releaseMount(client, p)?.let { return@runJob DaemonResult.Failed(it) }
        client.deletePartition(p.name)
    }

    fun createTable(disk: String, kind: TableKind) = runJob(R.string.job_table, disk) { client, onStep ->
        onStep(JobStep.TABLE)
        snapshot.partitionsOf(disk).firstNotNullOfOrNull { releaseMount(client, it) }?.let { return@runJob DaemonResult.Failed(it) }
        client.createTable(disk, kind)
    }

    fun create(free: FreeSpace, size: Long, kind: FormatKind, label: String) = runJob(R.string.job_create, free.disk) { client, onStep ->
        client.createPartition(free.disk, free.start, size, kind, label, onStep).also { result ->
            if (result is DaemonResult.Ok) selectedKey = "part:${result.value}"
        }
    }

    /** Runs a change on its own connection, with its progress in [job]; the listing is read again after. */
    private fun runJob(title: Int, disk: String, block: (DisksClient, (JobStep) -> Unit) -> DaemonResult<*>) {
        if (job != null) return
        dialog = null
        job = JobState(title, disk)
        viewModelScope.launch {
            val onStep: (JobStep) -> Unit = { step -> viewModelScope.launch { job = job?.copy(step = step) } }
            val result = io { DaemonConnection.withClient { block(it, onStep) } } ?: DaemonResult.Failed(DiskError.UNREACHABLE)
            job = null
            refresh()
            health.remove(disk)
            val failure = result as? DaemonResult.Failed
            failure?.let { Log.w(TAG, "Operation failed: ${it.error} ${it.detail}") }
            say(failure?.let { errorText(it.error) } ?: R.string.message_done)
        }
    }

    // Texts.

    fun labelOf(p: Partition): String = p.label.ifEmpty { p.name }

    private fun say(text: Int, vararg args: Any) {
        messages.trySend(UiMessage(text, args.toList()))
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }
}
