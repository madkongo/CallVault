/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

/**
 * What to do with a Drive document that has the recording's name and reports 0 bytes (review C50, audit #12, BabApps #197).
 *
 * Two facts pull against each other. Drive reports 0 bytes for a file it is still uploading, and deleting on that
 * signal made recordings disappear from Drive (quirk Q47), so an empty document is "unsettled" and left alone at first.
 * But an empty document an interrupted upload left behind is never completed by anyone, and counted as the Drive copy it
 * would let retention delete the only real one. So: once the document is old enough to have settled and still reports
 * 0, a NEW copy is uploaded under the staging name, checked, and only then swapped in. Nothing is deleted before the new
 * copy is whole; and what is deleted is an empty document.
 *
 * Pure, so the rules are tested.
 */
object EmptyDriveCopyPolicy {

    /** How long an upload is given to settle before a document still reporting 0 bytes counts as an empty leftover. */
    const val SETTLE_MS = 24L * 60 * 60 * 1000

    enum class Swap {
        /** The staged copy is whole and the old document is still empty: delete the old one, rename the staged one. */
        PUBLISH,

        /** The old document filled in meanwhile, so it is the copy: drop the staged one. */
        KEEP_EXISTING,

        /** The staged copy is not the whole recording: drop it and leave everything as it was. */
        DISCARD_STAGED,
    }

    /**
     * Whether the existing document is an empty leftover to replace. Only a measured 0 for a source of known size, and only
     * when its age is known and at least [SETTLE_MS]: an unknown age or a time in the future is never a reason to act.
     */
    fun isStaleEmpty(existingSize: Long, sourceSize: Long, existingModifiedMs: Long, nowMs: Long): Boolean =
        existingSize == 0L && sourceSize > 0L && existingModifiedMs > 0L && nowMs - existingModifiedMs >= SETTLE_MS

    /**
     * After the new copy was streamed into the staging document: [existingSizeNow] is the old document's length asked
     * again, [stagedBytes] what was written, [sourceSize] the recording's size.
     */
    fun swapDecision(existingSizeNow: Long, stagedBytes: Long, sourceSize: Long): Swap = when {
        sourceSize <= 0L || stagedBytes != sourceSize -> Swap.DISCARD_STAGED
        existingSizeNow > 0L -> Swap.KEEP_EXISTING
        else -> Swap.PUBLISH
    }

    /**
     * A staging document left by an earlier attempt (its rename failed after the empty document was removed) holds the
     * whole recording: publish it instead of uploading again. Only when no document has the final name and its size is
     * exactly the source's.
     */
    fun canPublishLeftover(stagedSize: Long, sourceSize: Long, finalNameExists: Boolean): Boolean =
        !finalNameExists && sourceSize > 0L && stagedSize == sourceSize
}
