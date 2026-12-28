/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import com.baba.callvault.system.storage.UploadLeases

/**
 * Tests only (BabApps #582): holds names the way a live merge or un-merge does, with its journal on disk and its claim in this process,
 * and puts the process-wide hold state back between tests.
 */
internal object TestHolds {
    fun hold(
        context: Context,
        names: Collection<String>,
        kind: RunJournal.Kind = RunJournal.Kind.UNMERGE,
        key: String = names.first(),
        draining: Boolean = false,
    ): CallBusy.Claim {
        val first = if (kind == RunJournal.Kind.MERGE) RunJournal.Role.OUTPUT else RunJournal.Role.MERGED
        val rest = if (kind == RunJournal.Kind.MERGE) RunJournal.Role.INPUT else RunJournal.Role.PART
        val j = RunJournal.Journal(kind, key, names = names.map { RunJournal.Named(if (it == key) first else rest, it) })
        RunJournal.write(context.filesDir, j)
        val claim = checkNotNull(CallBusy.claim(names, RunJournal.fileNameOf(kind, key))) { "already claimed: $names" }
        if (!draining) CallBusy.activate(claim)
        return claim
    }

    /** Ends a hold from [hold]: the journal file goes, then the claim. */
    fun release(context: Context, claim: CallBusy.Claim) {
        RunJournal.deleteFile(context.filesDir, claim.journalFile)
        CallBusy.release(claim)
    }

    fun reset() {
        CallBusy.resetForTest()
        UploadLeases.resetForTest()
        MergeGuard.resetForTest()
    }
}
