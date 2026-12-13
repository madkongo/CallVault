/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines

/**
 * The calls a merge or an un-merge is working on right now (BabApps #582, review round 2). A merge claims every call it joins and an
 * un-merge claims the merged call, all or nothing, so the two can never touch the same call at once and two merges can never share one.
 *
 * [names] is Compose state: the list reads it to stop offering Merge and Un-merge on a call that is busy.
 */
object CallBusy {

    class Claim internal constructor(internal val names: Set<String>)

    private val lock = Any()
    private val held = HashSet<String>()

    /** The names held now, for the screen. */
    var names: Set<String> by mutableStateOf(emptySet())
        private set

    /** Claims all of [wanted], or none of them: null when any is already held. */
    fun claim(wanted: Collection<String>): Claim? = synchronized(lock) {
        if (wanted.any { it in held }) return null
        held += wanted
        names = held.toSet()
        Claim(wanted.toSet())
    }

    /**
     * [claim] taken while the one delete lock is held (BabApps #582, round 4): a delete, trash or sweep that looked at [isBusy] inside the
     * lock finishes before this claim exists, and one that comes after sees it. The merge and un-merge start through this.
     */
    suspend fun claimUnderDeleteLock(wanted: Collection<String>): Claim? = RecordingDeleter.withDeleteLock { claim(wanted) }

    /**
     * Runs [block] under the delete lock unless [name] is held: the check and the action cannot be split by a claim. Null when held (the
     * always-on line says so). For a caller that is not already inside the lock.
     */
    suspend fun <T> unlessBusy(context: Context, name: String, action: Action, block: suspend () -> T): T? =
        RecordingDeleter.withDeleteLock { if (refuse(context, name, action)) null else block() }

    fun release(claim: Claim) = synchronized(lock) {
        held -= claim.names
        names = held.toSet()
    }

    fun isBusy(name: String): Boolean = synchronized(lock) { name in held }

    /** What a caller was about to do to a call that a merge or un-merge holds; the always-on line carries it as a word. */
    enum class Action { DELETE, TRASH, RETENTION, RENAME, UPLOAD, RESCAN }

    /**
     * True when [name] is held: the caller must not delete, trash, rename, sweep or upload it now, and it says so in the always-on log
     * (the action, never the call). A refused caller leaves its own record (a pending delete, a queued copy) for a later turn.
     */
    fun refuse(context: Context, name: String, action: Action): Boolean {
        if (!isBusy(name)) return false
        runCatching { CallEndLog.record(context, SafeLine.of(UnMergeLines.BUSY_SKIPPED, Arg.code(action))) }
        return true
    }
}
