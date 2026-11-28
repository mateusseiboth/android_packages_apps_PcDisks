package org.lineageos.pcdisks

import androidx.annotation.StringRes
import androidx.compose.ui.unit.IntOffset
import org.lineageos.pcdisks.core.DiskError
import org.lineageos.pcdisks.core.DiskHealth
import org.lineageos.pcdisks.core.FreeSpace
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

/** An operation running on a disk: what it is and which step it is at. */
data class JobState(@param:StringRes val title: Int, val disk: String, val step: JobStep = JobStep.WORKING)

sealed interface DisksDialog {
    data class Format(val partition: Partition) : DisksDialog

    data class Label(val partition: Partition) : DisksDialog

    data class Create(val free: FreeSpace) : DisksDialog

    data class NewTable(val disk: String) : DisksDialog

    data class ConfirmDelete(val partition: Partition) : DisksDialog

    data object Shortcuts : DisksDialog
}

sealed interface MenuTarget {
    data class Segment(val key: String) : MenuTarget

    data class Disk(val name: String) : MenuTarget
}

data class ContextMenuRequest(val target: MenuTarget, val position: IntOffset)
