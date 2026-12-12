/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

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

    fun release(claim: Claim) = synchronized(lock) {
        held -= claim.names
        names = held.toSet()
    }

    fun isBusy(name: String): Boolean = synchronized(lock) { name in held }
}
