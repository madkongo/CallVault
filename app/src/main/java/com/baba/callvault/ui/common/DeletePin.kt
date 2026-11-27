/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import androidx.compose.runtime.saveable.Saver
import com.baba.callvault.data.recordings.DeleteScope
import com.baba.callvault.data.recordings.PinnedCopyResolver.CopyPin
import com.baba.callvault.data.recordings.RecordingDeleter.CopyKind
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingSource

/**
 * The copies a single-recording delete dialog opened with (G11-A, N2-026, H2). A destructive dialog is pinned to them:
 * if the row's copies change while it is open (a copy vanished, one was added by an upload, a size changed), Delete does
 * nothing and the dialog asks again, so a choice made for two copies is never applied to one.
 */
data class PinnedCopies(val name: String, val device: CopyPin?, val drive: CopyPin?) {
    val isBoth: Boolean get() = device != null && drive != null

    companion object {
        /** The copies [item] shows now. */
        fun of(item: RecordingItem): PinnedCopies = when (item.source) {
            RecordingSource.BOTH -> PinnedCopies(
                item.displayName,
                item.localUri?.let { CopyPin(it.toString(), item.localSizeBytes) },
                item.driveUri?.let { CopyPin(it.toString(), item.driveSizeBytes) },
            )
            RecordingSource.LOCAL -> PinnedCopies(item.displayName, CopyPin((item.localUri ?: item.uri).toString(), item.localSizeBytes ?: item.sizeBytes), null)
            RecordingSource.DRIVE -> PinnedCopies(item.displayName, null, CopyPin((item.driveUri ?: item.uri).toString(), item.driveSizeBytes ?: item.sizeBytes))
        }
    }
}

/**
 * The dialog's saved state: the pin, the chosen scope (null: nothing chosen, Delete disabled) and whether it is asking
 * again. [pin] null means the saved pin could not be read (a downgrade), which is treated as "changed".
 */
data class DeleteDialogState(val pin: PinnedCopies?, val scope: DeleteScope?, val reasked: Boolean) {
    companion object {
        fun opened(item: RecordingItem) = DeleteDialogState(PinnedCopies.of(item), DeleteScope.BOTH, reasked = false)

        /** Ask again from the live row: a new pin, no option pre-selected. */
        fun reask(item: RecordingItem) = DeleteDialogState(PinnedCopies.of(item), null, reasked = true)

        /** What the dialog shows for [live]: the saved state while its pin matches, else a re-ask. */
        fun settle(saved: DeleteDialogState, live: RecordingItem): DeleteDialogState =
            if (saved.pin == PinnedCopies.of(live)) saved else reask(live)
    }
}

/** What a confirmed single delete acts on. */
sealed interface DeleteAction {
    /** Every copy of the recording, through the name walk (it exists for stale URIs); a BOTH row, scope BOTH. */
    object WholeRecording : DeleteAction

    /**
     * One copy: the one a one-copy row showed (the plain dialog), or one side of a BOTH row. Always resolved first
     * ([com.baba.callvault.data.recordings.PinnedCopyResolver]): a stale URI is never read as "gone" (r2 M4).
     */
    data class PinnedCopy(val kind: CopyKind, val pin: CopyPin) : DeleteAction

    /** Nothing: the row is gone, its copies changed (ask again), or nothing was chosen. */
    object Nothing : DeleteAction

    companion object {
        /** The action for a Delete pressed with [state] while the row shows [live] (null: the row is gone). */
        fun of(state: DeleteDialogState, live: RecordingItem?): DeleteAction {
            if (live == null) return Nothing
            val pin = state.pin ?: return Nothing
            if (pin != PinnedCopies.of(live)) return Nothing
            // One copy needs no scope: a re-asked plain dialog's Delete always acts (Kotlin MED).
            if (!pin.isBoth) {
                pin.device?.let { return PinnedCopy(CopyKind.DEVICE, it) }
                pin.drive?.let { return PinnedCopy(CopyKind.DRIVE, it) }
                return Nothing
            }
            val scope = state.scope ?: return Nothing
            return when (scope) {
                DeleteScope.BOTH -> WholeRecording
                DeleteScope.DEVICE -> PinnedCopy(CopyKind.DEVICE, pin.device!!)
                DeleteScope.DRIVE -> PinnedCopy(CopyKind.DRIVE, pin.drive!!)
            }
        }
    }
}

private const val NONE = ""

/**
 * Saves [DeleteDialogState] as plain strings. A value that cannot be read back restores as an unreadable pin, never as
 * null: a null would make Compose run the opening initialiser again and pre-select "Both" silently.
 */
val DeleteDialogStateSaver: Saver<DeleteDialogState, Any> = Saver(
    save = { s ->
        arrayListOf(
            s.pin?.name ?: NONE, s.pin?.device?.uri ?: NONE, s.pin?.device?.size?.toString() ?: NONE,
            s.pin?.drive?.uri ?: NONE, s.pin?.drive?.size?.toString() ?: NONE, s.scope?.name ?: NONE, s.reasked.toString(),
        )
    },
    restore = { raw -> decodeDeleteDialogState(raw) },
)

internal fun decodeDeleteDialogState(raw: Any?): DeleteDialogState {
    val unreadable = DeleteDialogState(pin = null, scope = null, reasked = true)
    val parts = (raw as? List<*>)?.map { it as? String } ?: return unreadable
    if (parts.size != 7 || parts.any { it == null } || parts[0].isNullOrEmpty()) return unreadable
    fun pin(uri: String?, size: String?) = if (uri.isNullOrEmpty()) null else CopyPin(uri, size?.toLongOrNull())
    val scope = parts[5]!!.takeIf { it.isNotEmpty() }?.let { s -> DeleteScope.entries.firstOrNull { it.name == s } ?: return unreadable }
    return DeleteDialogState(PinnedCopies(parts[0]!!, pin(parts[1], parts[2]), pin(parts[3], parts[4])), scope, parts[6] == "true")
}
