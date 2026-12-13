/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The direct capture's incident lines (BabApps #569 r4, design §6.1), always on, numbers and fixed words only. Each incident has a number (shared by
 * a death, a hold and a short gap) and uses at most two keyed slots: a death (`direct death#n`, `direct reopen#n`), a hold that was then released
 * (`direct hold#n`, `direct reopen#n`), a hold that returned (`direct hold#n`), or a short gap (`direct short gap#n`). Only incidents 1 to
 * [MAX_KEYED_INCIDENTS] are keyed (the log has 8 keyed slots, two of them for the mode and witness lines); later ones are counted in
 * `incidentsNotKeyed=`. A line is replaced in place by the next one for the same key and keeps its place in the order.
 */
internal class DirectIncidents(private val log: CaptureRecoveryLog) {
    var count = 0
        private set

    /** Incidents past [MAX_KEYED_INCIDENTS]: counted, never keyed. */
    var notKeyed = 0
        private set

    /** The number of the next incident. */
    fun next(): Int {
        count++
        if (count > MAX_KEYED_INCIDENTS) notKeyed++
        return count
    }

    private fun write(key: String, n: Int, text: String) {
        if (n <= MAX_KEYED_INCIDENTS) log.noteKeyed("$key#$n", text)
    }

    /** L1: the record died (or a zero run was released); [free] says whether it used the free look. */
    fun death(n: Int, code: Int, atMs: Long, route: String, kind: String, free: Boolean) =
        write("direct death", n, "code=$code(${CaptureFaultLines.codeName(code)}) at=$atMs route=$route kind=$kind free=${if (free) "yes" else "no"}")

    /** L2: where the reopen stands. [last] is `open`, `start`, `state`, `ok` or `gate(<why>)`; [extra] is ` ch=a>b` and ` new-call=…`. */
    fun reopen(n: Int, attempts: Int, last: String, outcome: String, deadMs: Long, extra: String = "") =
        write("direct reopen", n, "attempts=$attempts/${CaptureReopenPolicy.BURST_ATTEMPTS} last=$last outcome=$outcome deadMs=$deadMs$extra")

    /** L3: a dead or suspect record is kept; [outcome] and [tail] say how it ended (`kept`, `released`, `returned`, `ended`, `call-resumed`). */
    fun hold(n: Int, kind: String, why: String, outcome: String, tail: String) =
        write("direct hold", n, "kind=$kind gate=$why outcome=$outcome$tail")

    /** L4: a run on the same record. [filledMs] null = it was not filled and [why] says why. */
    fun shortGap(n: Int, atMs: Long, lostMs: Long, filledMs: Long?, why: String) = write(
        "direct short gap", n,
        if (filledMs != null) "at=$atMs lostMs=$lostMs filledMs=$filledMs same-record" else "at=$atMs lostMs=$lostMs outcome=unfilled gate=$why",
    )

    companion object {
        /** Only the first incidents of a call are keyed in the recovery log (it has 8 keyed slots; two go to the mode and witness lines). */
        const val MAX_KEYED_INCIDENTS = 3
    }
}
