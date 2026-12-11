/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

/** One preference write a deleting row makes. The rows only run these; the decision is made here, where tests can see it. */
internal sealed interface RetentionWrite {
    data class Linked(val on: Boolean) : RetentionWrite
    data class LocalDays(val days: Int) : RetentionWrite
    data class DriveDays(val days: Int) : RetentionWrite
    data class CapBytes(val bytes: Long) : RetentionWrite
}

/** What a deleting row does with a pick: ask first, or write at once. */
internal sealed interface DeletingOutcome {
    data class Ask(val change: PendingDeletingChange) : DeletingOutcome
    data class Apply(val writes: List<RetentionWrite>) : DeletingOutcome
}

/**
 * The decisions of the deleting rows in Settings (G09-B, r1 repair): which writes a pick makes, whether it is asked first,
 * what Confirm writes, and how a stored link is shown. The Compose rows hold no decision of their own.
 */
internal object DeletingChangeDecisions {

    /** Linked is SHOWN only when both periods agree; a mismatch (an import can leave one) shows the two selectors, link off. */
    fun isLinkedShown(linkedStored: Boolean, local: Int, drive: Int): Boolean = linkedStored && local == drive

    private fun ask(change: PendingDeletingChange?, writes: List<RetentionWrite>): DeletingOutcome =
        if (change != null) DeletingOutcome.Ask(change) else DeletingOutcome.Apply(writes)

    /** The link switch. Linking copies the device period onto Drive, asked when that deletes more. Unlinking deletes nothing. */
    fun linkSwitch(nowLinked: Boolean, local: Int, drive: Int): DeletingOutcome =
        if (nowLinked) ask(DeletingChangeRules.link(local, drive), listOf(RetentionWrite.Linked(true), RetentionWrite.DriveDays(local)))
        else DeletingOutcome.Apply(listOf(RetentionWrite.Linked(false)))

    /** The one period of the linked view. */
    fun linkedPeriodPick(local: Int, drive: Int, days: Int): DeletingOutcome =
        ask(DeletingChangeRules.linkedPeriod(local, drive, days), listOf(RetentionWrite.LocalDays(days), RetentionWrite.DriveDays(days)))

    /** A pick in the two-selector view also settles a stored link to what is shown (link off). */
    fun localPeriodPick(linkedStored: Boolean, local: Int, days: Int): DeletingOutcome =
        ask(DeletingChangeRules.localPeriod(local, days), unlinkThen(linkedStored, RetentionWrite.LocalDays(days)))

    fun drivePeriodPick(linkedStored: Boolean, drive: Int, days: Int): DeletingOutcome =
        ask(DeletingChangeRules.drivePeriod(drive, days), unlinkThen(linkedStored, RetentionWrite.DriveDays(days)))

    fun capPick(from: Long, bytes: Long): DeletingOutcome =
        ask(DeletingChangeRules.cap(from, bytes), listOf(RetentionWrite.CapBytes(bytes)))

    private fun unlinkThen(linkedStored: Boolean, write: RetentionWrite): List<RetentionWrite> =
        if (linkedStored) listOf(RetentionWrite.Linked(false), write) else listOf(write)

    /**
     * What Confirm writes for [change]: nothing when what it was asked from no longer stands ([now]), otherwise the writes
     * of its kind. [linkedStored] is the stored link, which a LOCAL or DRIVE pick settles to off.
     */
    fun confirmWrites(change: PendingDeletingChange, now: DeletingChangeRules.Snapshot, linkedStored: Boolean): List<RetentionWrite> {
        if (!DeletingChangeRules.isCurrent(change, now)) return emptyList()
        val to = change.to
        return when (change.kind) {
            PendingDeletingChange.Kind.LOCAL -> unlinkThen(linkedStored, RetentionWrite.LocalDays(to.toInt()))
            PendingDeletingChange.Kind.DRIVE -> unlinkThen(linkedStored, RetentionWrite.DriveDays(to.toInt()))
            PendingDeletingChange.Kind.LINKED_PERIOD ->
                listOf(RetentionWrite.Linked(true), RetentionWrite.LocalDays(to.toInt()), RetentionWrite.DriveDays(to.toInt()))
            PendingDeletingChange.Kind.LINK -> listOf(RetentionWrite.Linked(true), RetentionWrite.DriveDays(to.toInt()))
            PendingDeletingChange.Kind.CAP -> listOf(RetentionWrite.CapBytes(to))
            PendingDeletingChange.Kind.ASK_PAIR, PendingDeletingChange.Kind.ASK_DELAY -> emptyList() // not a storage row
        }
    }

    /** "When a call ends" picked Ask: asked BEFORE the permission step when the pair would delete, else go on to it. */
    fun askModePick(modeIsKeep: Boolean, unansweredDeletes: Boolean): PendingDeletingChange? =
        DeletingChangeRules.askOn(modeIsKeep, unansweredDeletes)

    /** "If I don't answer" picked Delete: asked while the mode is Ask. Null means apply the pick at once. */
    fun unansweredPick(pickedDelete: Boolean, modeIsAsk: Boolean, wasDelete: Boolean): PendingDeletingChange? =
        if (pickedDelete) DeletingChangeRules.unansweredDelete(modeIsAsk, wasDelete) else null

    /** True when an Ask or Delete confirm may go on: what it was asked from still stands. */
    fun mayProceed(change: PendingDeletingChange, now: DeletingChangeRules.Snapshot): Boolean = DeletingChangeRules.isCurrent(change, now)
}
