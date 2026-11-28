/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.content.Context
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import com.baba.callvault.utils.safelog.SafeLine

/**
 * The always-on decisions file, `filesDir/call_decisions.txt` (G12-A1, design §2.1, BabApps #442): only the rare lines that
 * answer "why was my call not recorded?" (CH11), so a busy transport day can never push them out of the shared file.
 *
 * One decision line per call (CarrierDecision, the app-call detector), every call outcome line ("call verdict for …",
 * `VoipOutcome`, the carrier discard and "not started" lines); A2 adds the settings changes and the gap sweep, C the notice
 * posts. Written only through [CallEndLog.decision], which also writes the shared file. 256 KB (review L6; 📐 about 1 800 lines
 * of about 140 bytes, about 15 days for a 40-calls-a-day user), trimmed on `cv-always-on`. The report prints it first among the
 * always-on log sections, sorted by event time.
 *
 * In `filesDir`, which no backup and no device transfer includes (BackupRulesExcludeLogsTest).
 */
object CallDecisionJournal {

    const val FILE_NAME = "call_decisions.txt"
    private const val MAX_BYTES = 256 * 1024

    /** Its own lane (round 2 M1): a decision line is never pushed out by a burst of transport lines. */
    private val alwaysOnFile = AlwaysOnFile(FILE_NAME, MAX_BYTES, AlwaysOnWriter.JOURNAL_QUEUE_MAX, oneLine = true)

    /** One line at [atMs]; cleaned by [AlwaysOnRedactor.clean] before the file's lock, on the thread that writes. */
    @LegacyAlwaysOnLine
    fun record(context: Context, line: String, atMs: Long = System.currentTimeMillis()) = alwaysOnFile.record(context, line, atMs)

    /** One [SafeLine] at [atMs]; built, cleaned and written on the thread that writes (design §3.1). */
    fun record(context: Context, line: SafeLine, atMs: Long = System.currentTimeMillis()) = alwaysOnFile.record(context, line, atMs)

    /** The file, after a bounded flush of everything still queued. */
    fun readForReport(context: Context): String? = alwaysOnFile.readForReport(context)
}
