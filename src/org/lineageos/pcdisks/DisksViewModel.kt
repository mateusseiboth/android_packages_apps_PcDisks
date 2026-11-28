package org.lineageos.pcdisks

import android.app.Activity
import android.app.Application
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.IntOffset
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.Closeable
import java.io.FileNotFoundException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.lineageos.pcdisks.core.BenchResult
import org.lineageos.pcdisks.core.BenchSample
import org.lineageos.pcdisks.core.CheckResult
import org.lineageos.pcdisks.core.DaemonResult
import org.lineageos.pcdisks.core.Disk
import org.lineageos.pcdisks.core.DiskAction
import org.lineageos.pcdisks.core.DiskError
import org.lineageos.pcdisks.core.DiskSnapshot
import org.lineageos.pcdisks.core.DisksClient
import org.lineageos.pcdisks.core.DisksCommand
import org.lineageos.pcdisks.core.EraseMode
import org.lineageos.pcdisks.core.FormatKind
import org.lineageos.pcdisks.core.FreeSpace
import org.lineageos.pcdisks.core.JobProgress
import org.lineageos.pcdisks.core.JobStep
import org.lineageos.pcdisks.core.MountOptions
import org.lineageos.pcdisks.core.Partition
import org.lineageos.pcdisks.core.PartitionAction
import org.lineageos.pcdisks.core.PartitionMap
import org.lineageos.pcdisks.core.PowerInfo
import org.lineageos.pcdisks.core.ResizeLimits
import org.lineageos.pcdisks.core.Rules
import org.lineageos.pcdisks.core.Segment
import org.lineageos.pcdisks.core.TableKind
import org.lineageos.pcdisks.core.VolumeLink

private const val TAG = "PcDisks"
private const val POLL_MS = 10_000L
private const val SELF_TEST_POLL_MS = 5_000L

/** The answer of a step that may fail; null error when it worked. */
private class Outcome(val error: DiskError?)

/** What a running job tells the window: its step and how far it is. */
class JobReporter(val step: (JobStep) -> Unit, val progress: (JobProgress) -> Unit)

/** The Disks window: what pc-disksd lists, the selection, dialogs, menus and the running operation. */
class DisksViewModel(app: Application) : AndroidViewModel(app) {
    private val vold = VoldVolumes(app)
    private val resolver = app.contentResolver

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

    /** Filled while a dialog is open: resize limits, power settings, benchmark samples and result. */
    var resizeLimits by mutableStateOf<ResizeLimits?>(null)
        private set
    var powerInfo by mutableStateOf<PowerInfo?>(null)
        private set
    val benchSamples = mutableStateListOf<BenchSample>()
    var benchResult by mutableStateOf<BenchResult?>(null)
        private set

    val messages = Channel<UiMessage>(Channel.BUFFERED)

    /** Things only the activity can do (start Files, pick files). */
    val activityActions = Channel<(Activity) -> Unit>(Channel.BUFFERED)
    private var watching: Job? = null
    private var selfTestWatch: Job? = null

    @Volatile
    private var connection: Closeable? = null

    @Volatile
    private var isCancelled = false

    val currentDisk: Disk? get() = snapshot.disk(selectedDisk)
    val segments: List<Segment> get() = currentDisk?.let { PartitionMap.flatten(it, snapshot) }.orEmpty()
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
        DisksCommand.NEW_TABLE to { currentDisk?.let { requestDisk(DiskAction.ERASE, it.name) } },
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
        snapshot.disks.filter { it.name !in health && it.hasMedia }.forEach { loadHealth(it.name) }
    }

    private fun apply(next: DiskSnapshot, links: Map<String, VolumeLink>) {
        snapshot = next
        volumes = links
        loadState = LoadState.READY
        if (snapshot.disk(selectedDisk) == null) selectedDisk = next.disks.firstOrNull()?.name
        if (segments.none { it.key == selectedKey }) selectedKey = segments.firstOrNull()?.key
        health.keys.filter { snapshot.disk(it) == null }.forEach { health.remove(it) }
    }

    fun loadHealth(disk: String) {
        if (health[disk] !is HealthState.Ready) health[disk] = HealthState.Loading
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
            openInFiles(path)
            refresh()
        }
    }

    fun openInFiles(path: String) {
        activityActions.trySend { activity -> if (!FilesBridge.open(activity, path)) say(R.string.message_no_files) }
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

    /** A partition and everything stacked on it (an open LUKS volume's file system). */
    private fun releaseAll(client: DisksClient, p: Partition): DiskError? =
        (snapshot.childrenOf(p).filter { it.isInner } + p).firstNotNullOfOrNull { releaseMount(client, it) }

    private fun restoreMount(client: DisksClient, p: Partition, wasOurs: Boolean, volume: VolumeLink?) {
        if (volume?.isMounted == true) vold.mount(volume.id)
        if (wasOurs) client.mount(p.name)
    }

    // Requests that open a dialog.

    private val partitionDialogs: Map<PartitionAction, (Partition) -> DisksDialog> = mapOf(
        PartitionAction.FORMAT to { p -> DisksDialog.Format(p) },
        PartitionAction.LABEL to { p -> DisksDialog.Label(p) },
        PartitionAction.DELETE to { p -> DisksDialog.ConfirmDelete(p) },
        PartitionAction.EDIT to { p -> DisksDialog.EditPartition(p) },
        PartitionAction.RESIZE to { p -> DisksDialog.Resize(p) },
        PartitionAction.OWN to { p -> DisksDialog.Ownership(p) },
        PartitionAction.OPTIONS to { p -> DisksDialog.Options(p) },
        PartitionAction.UNLOCK to { p -> DisksDialog.Unlock(p) },
        PartitionAction.CHANGE_PASS to { p -> DisksDialog.ChangePassphrase(p) },
        PartitionAction.BENCH to { p -> DisksDialog.Benchmark(Target.Volume(p)) },
    )

    fun request(action: PartitionAction, p: Partition) {
        if (!isAllowed(action, p)) return
        val build = partitionDialogs[action] ?: return
        dialog = build(p)
        if (action == PartitionAction.RESIZE) loadResizeLimits(p)
        if (action == PartitionAction.BENCH) clearBench()
    }

    fun requestFormat(p: Partition) = request(PartitionAction.FORMAT, p)

    fun requestLabel(p: Partition) = request(PartitionAction.LABEL, p)

    fun requestDelete(p: Partition) = request(PartitionAction.DELETE, p)

    /** Partitions are created on the disk itself; logical partitions inside an extended one are read only. */
    fun canCreateIn(free: FreeSpace): Boolean {
        val disk = snapshot.disk(free.disk) ?: return false
        return !free.isInExtended && isAllowed(DiskAction.CREATE, disk)
    }

    fun requestCreate(free: FreeSpace) {
        if (canCreateIn(free)) dialog = DisksDialog.Create(free)
    }

    private val diskDialogs: Map<DiskAction, (String) -> DisksDialog> = mapOf(
        DiskAction.ERASE to { name -> DisksDialog.EraseDisk(name) },
        DiskAction.NEW_TABLE to { name -> DisksDialog.EraseDisk(name) },
        DiskAction.BENCH to { name -> DisksDialog.Benchmark(Target.WholeDisk(name)) },
        DiskAction.POWER to { name -> DisksDialog.Power(name) },
        DiskAction.POWER_OFF to { name -> DisksDialog.ConfirmPowerOff(name) },
    )

    fun requestDisk(action: DiskAction, name: String) {
        val disk = snapshot.disk(name) ?: return
        if (!isAllowed(action, disk)) return
        if (action == DiskAction.SMART) return showSmart(name)
        val build = diskDialogs[action] ?: return
        dialog = build(name)
        if (action == DiskAction.POWER) loadPower(name)
        if (action == DiskAction.BENCH) clearBench()
    }

    fun requestNewTable(disk: String) = requestDisk(DiskAction.ERASE, disk)

    /** SMART data and self-tests live in the Health pane. */
    private fun showSmart(name: String) {
        selectDisk(name)
        pane = Pane.HEALTH
        watchSelfTest(name)
    }

    fun requestRepair(p: Partition) {
        if (isAllowed(PartitionAction.REPAIR, p)) dialog = DisksDialog.ConfirmRepair(p)
    }

    fun closeDialog() {
        dialog = null
        selfTestWatch?.cancel()
    }

    // Changes.

    fun format(p: Partition, kind: FormatKind, label: String, passphrase: String = "") = runJob(R.string.job_format, p.disk) { client, report ->
        val volume = volumeOf(p)
        releaseAll(client, p)?.let { return@runJob DaemonResult.Failed(it) }
        if (p.isUnlocked) client.lock(p.name)
        client.format(p.name, kind, label, passphrase, report.step).also {
            if (it is DaemonResult.Ok && kind != FormatKind.LUKS) restoreMount(client, p, p.isOurs, volume)
        }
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

    /** Erasing the disk: quick or with zeros, then a table (or none). */
    fun erase(disk: String, mode: EraseMode, table: TableKind) =
        runJob(R.string.job_erase, disk, isCancellable = mode == EraseMode.ZEROS) { client, report ->
            report.step(JobStep.WIPE)
            snapshot.partitionsOf(disk).firstNotNullOfOrNull { releaseMount(client, it) }?.let { return@runJob DaemonResult.Failed(it) }
            client.erase(disk, mode, table, report.progress)
        }

    fun create(free: FreeSpace, size: Long, kind: FormatKind, label: String) = runJob(R.string.job_create, free.disk) { client, report ->
        client.createPartition(free.disk, free.start, size, kind, label, report.step).also { result ->
            if (result is DaemonResult.Ok) selectedKey = "part:${result.value}"
        }
    }

    fun edit(p: Partition, type: String, name: String?, attrs: Long?, boot: Boolean?) = runJob(R.string.job_edit, p.disk) { client, _ ->
        client.editPartition(p.name, type, name, attrs, boot)
    }

    private fun loadResizeLimits(p: Partition) {
        resizeLimits = null
        viewModelScope.launch {
            val result = io { DaemonConnection.withClient { it.resizeLimits(p.name) } }
            if (result is DaemonResult.Ok) return@launch run { resizeLimits = result.value }
            closeDialog()
            say(errorText((result as? DaemonResult.Failed)?.error ?: DiskError.UNREACHABLE))
        }
    }

    /** Shrinking (and F2FS) needs the file system unmounted; ext4 and Btrfs grow while mounted. */
    fun resize(p: Partition, size: Long) = runJob(R.string.job_resize, p.disk) { client, report ->
        val volume = volumeOf(p)
        val mustUnmount = size < p.size || p.fs == "f2fs"
        if (mustUnmount) releaseMount(client, p)?.let { return@runJob DaemonResult.Failed(it) }
        client.resize(p.name, size, report.step).also { if (mustUnmount) restoreMount(client, p, p.isOurs, volume) }
    }

    fun check(p: Partition, repair: Boolean) {
        val volume = volumeOf(p)
        val title = mapOf(true to R.string.job_repair, false to R.string.job_check).getValue(repair)
        runJob(title, p.disk, onDone = { result ->
            ((result as? DaemonResult.Ok)?.value as? CheckResult)?.let { dialog = DisksDialog.CheckDone(p, it, repair) }
        }) { client, _ ->
            releaseMount(client, p)?.let { return@runJob DaemonResult.Failed(it) }
            client.check(p.name, repair).also { restoreMount(client, p, p.isOurs, volume) }
        }
    }

    fun takeOwnership(p: Partition, recursive: Boolean) = runJob(R.string.job_own, p.disk) { client, _ ->
        val volume = volumeOf(p)
        releaseMount(client, p)?.let { return@runJob DaemonResult.Failed(it) }
        client.takeOwnership(p.name, recursive).also { restoreMount(client, p, p.isOurs, volume) }
    }

    fun setOptions(p: Partition, options: MountOptions) = runJob(R.string.job_options, p.disk) { client, _ ->
        client.setMountOptions(p.name, options)
    }

    fun unlock(p: Partition, passphrase: String) = runJob(R.string.job_unlock, p.disk) { client, _ -> client.unlock(p.name, passphrase) }

    fun lock(p: Partition) = runJob(R.string.job_lock, p.disk) { client, _ ->
        snapshot.childrenOf(p).firstNotNullOfOrNull { releaseMount(client, it) }?.let { return@runJob DaemonResult.Failed(it) }
        client.lock(p.name)
    }

    fun changePassphrase(p: Partition, old: String, new: String) = runJob(R.string.job_passphrase, p.disk) { client, _ ->
        client.changePassphrase(p.name, old, new)
    }

    // Images.

    fun saveImage(target: Target) {
        val name = "${target.wire.second}.img"
        activityActions.trySend { activity -> (activity as MainActivity).pickNewFile(name) { uri -> writeImage(target, uri) } }
    }

    private fun writeImage(target: Target, uri: Uri) = runWithFile(R.string.job_image_save, target.disk, uri, "w") { client, file, report ->
        client.saveImage(target.wire, file.fileDescriptor, report.progress)
    }

    fun restoreImage(target: Target) {
        activityActions.trySend { activity ->
            (activity as MainActivity).pickFile { uri -> dialog = DisksDialog.ConfirmRestore(target, uri, FilesBridge.nameOf(activity, uri)) }
        }
    }

    fun confirmRestore(target: Target, uri: Uri) = runWithFile(R.string.job_image_restore, target.disk, uri, "r") { client, file, report ->
        val parts = (target as? Target.Volume)?.let { listOf(it.partition) } ?: snapshot.partitionsOf(target.disk)
        parts.firstNotNullOfOrNull { releaseMount(client, it) }?.let { return@runWithFile DaemonResult.Failed(it) }
        client.restoreImage(target.wire, file.fileDescriptor, report.progress)
    }

    fun attachImage(readOnly: Boolean) {
        closeDialog()
        activityActions.trySend { activity ->
            (activity as MainActivity).pickFile { uri ->
                val name = FilesBridge.nameOf(activity, uri)
                val mode = mapOf(true to "r", false to "rw").getValue(readOnly)
                runWithFile(R.string.job_attach, "", uri, mode, cancellable = false) { client, file, _ ->
                    client.attach(file.fileDescriptor, name, readOnly).also { result ->
                        if (result is DaemonResult.Ok) selectedDisk = result.value
                    }
                }
            }
        }
    }

    /** Opens the picked file, passes it with the request and closes it after. */
    private fun runWithFile(
        title: Int, disk: String, uri: Uri, mode: String, cancellable: Boolean = true,
        block: (DisksClient, ParcelFileDescriptor, JobReporter) -> DaemonResult<*>,
    ) = runJob(title, disk, isCancellable = cancellable) { client, report ->
        val file = try {
            resolver.openFileDescriptor(uri, mode)
        } catch (e: FileNotFoundException) {
            null
        } catch (e: SecurityException) {
            null
        } ?: return@runJob DaemonResult.Failed(DiskError.FILE_UNREADABLE)
        file.use { block(client, it, report) }
    }

    // Disk actions.

    private fun clearBench() {
        benchSamples.clear()
        benchResult = null
    }

    fun benchmark(target: Target, samples: Int, withWrites: Boolean) {
        clearBench()
        runJob(R.string.job_bench, target.disk, isCancellable = true, keepDialog = true, onDone = { result ->
            ((result as? DaemonResult.Ok)?.value as? BenchResult)?.let { benchResult = it }
        }) { client, _ ->
            client.benchmark(target.wire, samples, withWrites) { sample -> viewModelScope.launch { benchSamples += sample } }
        }
    }

    fun selfTest(disk: String, kind: String) =
        runJob(R.string.job_self_test, disk, onDone = { watchSelfTest(disk) }) { client, _ -> client.selfTest(disk, kind) }

    /** While the SMART window is open, the health is read again every few seconds when a test runs. */
    private fun watchSelfTest(disk: String) {
        selfTestWatch?.cancel()
        loadHealth(disk)
        selfTestWatch = viewModelScope.launch {
            while (isActive) {
                delay(SELF_TEST_POLL_MS)
                if ((health[disk] as? HealthState.Ready)?.health?.isTestRunning == true) loadHealth(disk)
            }
        }
    }

    private fun loadPower(disk: String) {
        powerInfo = null
        viewModelScope.launch {
            val result = io { DaemonConnection.withClient { it.power(disk) } }
            if (result is DaemonResult.Ok) return@launch run { powerInfo = result.value }
            closeDialog()
            say(errorText((result as? DaemonResult.Failed)?.error ?: DiskError.UNREACHABLE))
        }
    }

    fun setPower(disk: String, standby: Int, apm: Int) = runJob(R.string.job_power, disk) { client, _ -> client.setPower(disk, standby, apm) }

    /** Ejecting, powering off and detaching take every partition of the disk down first. */
    private fun releaseDisk(client: DisksClient, disk: String): DiskError? =
        snapshot.partitionsOf(disk).sortedBy { !it.isInner }.firstNotNullOfOrNull { releaseMount(client, it) }

    fun eject(disk: String) = runJob(R.string.job_eject, disk) { client, _ ->
        releaseDisk(client, disk)?.let { return@runJob DaemonResult.Failed(it) }
        client.eject(disk)
    }

    fun powerOff(disk: String) = runJob(R.string.job_power_off, disk) { client, _ ->
        releaseDisk(client, disk)?.let { return@runJob DaemonResult.Failed(it) }
        client.powerOff(disk)
    }

    fun detach(disk: String) = runJob(R.string.job_detach, disk) { client, _ ->
        releaseDisk(client, disk)?.let { return@runJob DaemonResult.Failed(it) }
        client.detach(disk)
    }

    // The job runner.

    fun cancelJob() {
        isCancelled = true
        runCatching { connection?.close() }
    }

    /**
     * Runs a change on its own connection, with its progress in [job]; the listing is read again after. A
     * cancellable job stops when its connection closes (pc-disksd stops when the app hangs up).
     */
    private fun runJob(
        title: Int,
        disk: String,
        isCancellable: Boolean = false,
        keepDialog: Boolean = false,
        onDone: (DaemonResult<*>) -> Unit = {},
        block: (DisksClient, JobReporter) -> DaemonResult<*>,
    ) {
        if (job != null) return
        if (!keepDialog) closeDialog()
        isCancelled = false
        job = JobState(title, disk, isCancellable = isCancellable)
        val report = JobReporter(
            step = { step -> viewModelScope.launch { job = job?.copy(step = step) } },
            progress = { progress -> viewModelScope.launch { job = job?.copy(progress = progress) } },
        )
        viewModelScope.launch {
            val result = io { DaemonConnection.withClient(onOpen = { connection = it }) { block(it, report) } }
                ?: DaemonResult.Failed(DiskError.UNREACHABLE)
            connection = null
            job = null
            refresh()
            health.remove(disk)
            val failure = (result as? DaemonResult.Failed)?.let { failed -> DaemonResult.Failed(DiskError.CANCELLED).takeIf { isCancelled } ?: failed }
            failure?.let { Log.w(TAG, "Operation failed: ${it.error} ${it.detail}") }
            say(failure?.let { errorText(it.error) } ?: R.string.message_done)
            onDone(result)
        }
    }

    // Texts.

    fun labelOf(p: Partition): String = p.label.ifEmpty { p.name }

    private fun say(text: Int, vararg args: Any) {
        messages.trySend(UiMessage(text, args.toList()))
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }
}
