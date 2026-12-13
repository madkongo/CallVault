/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

/**
 * The merges and un-merges running in this process right now (BabApps #582, design D3). It no longer decides protection: that is
 * [MergeGuard], from the journals on disk. It says which journal a live run owns, and whether that run is still waiting for uploads
 * already out on its names to finish ([Phase.DRAINING]) or is working ([Phase.ACTIVE]).
 *
 * A claim is taken only through [RunClaim] (inside the one delete lock, after the journal is on disk) and released in its `finally`.
 */
object CallBusy {

    enum class Phase { DRAINING, ACTIVE }

    class Claim internal constructor(internal val names: Set<String>, internal val journalFile: String)

    private val lock = Any()
    private val held = HashMap<String, Phase>()
    private val files = HashMap<String, Claim>()

    /** Claims all of [wanted] for the journal [journalFile], or none: null when any is already held. Only [RunClaim] calls this. */
    internal fun claim(wanted: Collection<String>, journalFile: String): Claim? = synchronized(lock) {
        if (wanted.any { it in held } || journalFile in files) return null
        wanted.forEach { held[it] = Phase.DRAINING }
        Claim(wanted.toSet(), journalFile).also { files[journalFile] = it }
    }

    /** The drain is over (D5): the run may read its rows. */
    internal fun activate(claim: Claim) = synchronized(lock) {
        claim.names.forEach { if (it in held) held[it] = Phase.ACTIVE }
    }

    fun release(claim: Claim) = synchronized(lock) {
        held -= claim.names
        if (files[claim.journalFile] === claim) files -= claim.journalFile
    }

    fun isBusy(name: String): Boolean = synchronized(lock) { name in held }

    /** The phase of the live claim holding [name]'s base name, or null when none does. */
    fun phaseOf(name: String): Phase? = synchronized(lock) {
        val base = name.substringBeforeLast('.', name)
        held.entries.firstOrNull { it.key == name || it.key.substringBeforeLast('.', it.key) == base }?.value
    }

    /** The journal files a live run in this process owns: never quarantined (D16), never listed on the card (D12). */
    fun liveJournalFiles(): Set<String> = synchronized(lock) { files.keys.toSet() }

    /** Forgets every claim, as a process death does (tests only). */
    internal fun resetForTest() = synchronized(lock) {
        held.clear()
        files.clear()
    }
}
