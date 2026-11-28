package org.lineageos.pcdisks

import androidx.annotation.StringRes
import androidx.compose.ui.unit.IntOffset
import org.lineageos.pcdisks.core.DiskError
import org.lineageos.pcdisks.core.DiskHealth
import org.lineageos.pcdisks.core.FreeSpace
import org.lineageos.pcdisks.core.CheckResult
import org.lineageos.pcdisks.core.JobProgress
import org.lineageos.pcdisks.core.JobStep
import org.lineageos.pcdisks.core.Partition

/** A snackbar text. */
data class UiMessage(@param:StringRes val text: Int, val args: List<Any> = emptyList())

enum class LoadState { LOADING, READY, UNREACHABLE }

enum class Pane { PARTITIONS, HEALTH }

/** Health of one disk, read once per visit. */
sealed interface HealthState {
    data object Loading : HealthState

    data class Ready(val health: DiskHealth) : HealthState

    data class Unavailable(val error: DiskError) : HealthState
}

/** An operation running on a disk: what it is, which step it is at, how far, and whether it can stop. */
data class JobState(
    @param:StringRes val title: Int,
    val disk: String,
    val step: JobStep = JobStep.WORKING,
    val progress: JobProgress? = null,
    val isCancellable: Boolean = false,
)

/** What an image, a benchmark or a disk action works on: a disk or a partition. */
sealed interface Target {
    val wire: Pair<String, String>
    val disk: String

    data class WholeDisk(val name: String) : Target {
        override val wire get() = "disk" to name
        override val disk get() = name
    }

    data class Volume(val partition: Partition) : Target {
        override val wire get() = "part" to partition.name
        override val disk get() = partition.disk
    }
}

sealed interface DisksDialog {
    data class Format(val partition: Partition) : DisksDialog

    data class Label(val partition: Partition) : DisksDialog

    data class Create(val free: FreeSpace) : DisksDialog

    data class ConfirmDelete(val partition: Partition) : DisksDialog

    data object Shortcuts : DisksDialog

    data class EraseDisk(val disk: String) : DisksDialog

    data class EditPartition(val partition: Partition) : DisksDialog

    data class Resize(val partition: Partition) : DisksDialog

    data class CheckDone(val partition: Partition, val result: CheckResult, val isRepair: Boolean) : DisksDialog

    data class Ownership(val partition: Partition) : DisksDialog

    data class Options(val partition: Partition) : DisksDialog

    data class Unlock(val partition: Partition) : DisksDialog

    data class ChangePassphrase(val partition: Partition) : DisksDialog

    data class ConfirmRestore(val target: Target, val uri: android.net.Uri, val name: String) : DisksDialog

    data class Benchmark(val target: Target) : DisksDialog

    data class ConfirmRepair(val partition: Partition) : DisksDialog

    data class Power(val disk: String) : DisksDialog

    data class ConfirmPowerOff(val disk: String) : DisksDialog

    data object AttachImage : DisksDialog
}

sealed interface MenuTarget {
    data class Segment(val key: String) : MenuTarget

    data class Disk(val name: String) : MenuTarget
}

data class ContextMenuRequest(val target: MenuTarget, val position: IntOffset)
