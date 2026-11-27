/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.CallAppIdentity.Kind

/**
 * The identity job of one RECORDED app call: what each later read may do (G03-A, BabApps #433 §2.3, H2, M5, M11.8).
 *
 * Pure; the coordinator runs the reads at [VoipLateCaller.RETRY_DELAYS_MS] on the start worker.
 *
 * - The label (the file's app slot) is the last CONFIRMED app, else the start's capture owner, else none. Once there is a
 *   CONFIRMED label, a different app needs two consecutive CONFIRMED reads to replace it. PLAYBACK_ONLY and the mode owner
 *   never name a file.
 * - A late discard (APP_SWITCHED_OFF_LATE) needs ALL of: not [manual]; two consecutive reads, [VoipLateCaller.CONFIRM_DELAY_MS]
 *   apart, both a skip candidate for the same excluded app; and NO read in this call (the start's included) that had a
 *   non-excluded app capturing or playing call voice. Otherwise the recording is kept. A manual Record tap is never discarded.
 */
internal class VoipIdentityJob(start: CallAppIdentity.Verdict, private val manual: Boolean) {

    companion object {
        /** The file label for a call whose app the recorder never answered about: generic, never a guessed app. */
        const val GENERIC_LABEL = "App call"
    }

    sealed interface Action {
        object None : Action

        /** Take one more read [VoipLateCaller.CONFIRM_DELAY_MS] from now: this read can only act as one of two in a row. */
        object ConfirmRead : Action

        data class Relabel(val pkg: String) : Action

        data class Discard(val pkg: String) : Action
    }

    /** The package whose label the file gets at publish, or null for none. */
    var labelPkg: String? = when (start.identity.kind) {
        Kind.CONFIRMED, Kind.DISAGREE, Kind.CAPTURE_ONLY -> start.identity.label?.pkg
        else -> null
    }
        private set

    /** The recorder answered something about this call's identity in some read (the start's included). */
    @Volatile private var answered = start.identity.kind != Kind.UNKNOWN

    /** The label came from a CONFIRMED read: replacing it needs two CONFIRMED reads in a row. */
    private var labelConfirmed = start.identity.kind == Kind.CONFIRMED

    /** A non-excluded app captured or played call voice in some read of this call: no late discard, ever. */
    private var nonExcludedSeen = start.nonExcludedSeen

    /** The previous read, when it can be the first of a pair: what it CONFIRMED and what it would skip. */
    private var previousConfirmed: String? = null
    private var previousSkip: String? = null

    fun onRead(read: CallAppIdentity.Verdict): Action {
        if (read.identity.kind != Kind.UNKNOWN) answered = true
        nonExcludedSeen = nonExcludedSeen || read.nonExcludedSeen
        val confirmed = read.identity.label?.pkg.takeIf { read.identity.kind == Kind.CONFIRMED }
        val skip = read.skipCandidate
        val pairedSkip = skip != null && skip == previousSkip
        val pairedConfirmed = confirmed != null && confirmed == previousConfirmed
        previousConfirmed = confirmed
        previousSkip = skip

        if (skip != null && !manual && !nonExcludedSeen) {
            return if (pairedSkip) Action.Discard(skip) else Action.ConfirmRead
        }
        if (confirmed == null || confirmed == labelPkg) return Action.None
        if (!labelConfirmed || pairedConfirmed) {
            labelPkg = confirmed
            labelConfirmed = true
            return Action.Relabel(confirmed)
        }
        return Action.ConfirmRead
    }

    /** [GENERIC_LABEL] while the recorder has answered nothing about this call's identity (old recorder, every read failed). */
    val fallbackLabel: String? get() = if (answered || labelPkg != null) null else GENERIC_LABEL

    /** A read failed or was not taken: the pair is broken. */
    fun onReadMissed() {
        previousConfirmed = null
        previousSkip = null
    }
}
