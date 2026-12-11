/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/**
 * Which writes of Wireless debugging CallVault made a moment ago: one mark per value (0 = off, 1 = on), each with its own time.
 *
 * Why two: the Wi-Fi-join toggle marks 0, waits about a second, marks 1. The switch observer reads through the shell on its
 * own thread and can report the OFF a few seconds after it happened; with one slot that late OFF found the mark already at 1
 * and was judged the user's. A mark made for the opposite value therefore keeps the older one alive for [SUPERSEDED_GRACE_MS]
 * more, and no longer: after that only the newest write counts, as before, so a switch-off by the user right after our own
 * switch-on is never put down to us.
 *
 * Thread-safe (every access is under one lock; the marks are two small numbers read together). Free of Android types.
 */
class OwnWriteMarks(
    private val clock: () -> Long,
    private val windowMs: Long = WINDOW_MS,
    private val supersededGraceMs: Long = SUPERSEDED_GRACE_MS,
) {
    private val lock = Any()
    private val markedAt = longArrayOf(NONE, NONE) // index = value written (0 or 1)
    private val supersededAt = longArrayOf(NONE, NONE) // when a CONFIRMED write of the OTHER value replaced this one
    private val pending = booleanArrayOf(false, false) // marked before the write; not yet known to have been written
    private val markedBeforePending = longArrayOf(NONE, NONE) // what [markedAt] held before the pending mark
    private val supersededBeforePending = longArrayOf(NONE, NONE)

    /** A write that has just been made (or is about to be, and is certain): replaces the opposite mark at once, as the single slot did. */
    fun mark(value: Int) {
        val i = index(value) ?: return
        synchronized(lock) {
            val now = clock()
            val other = 1 - i
            if (markedAt[other] != NONE) supersededAt[other] = now
            markedAt[i] = now
            supersededAt[i] = NONE
            pending[i] = false
        }
    }

    /**
     * Marked BEFORE a write that may fail or take long (a binder or shell round trip). It counts as ours straight away, but
     * the opposite mark is not replaced until [confirm] says the write returned WRITTEN: a replacement that started at mark
     * time would run its grace out while the write was still in flight. [unmark] puts back what was there.
     */
    fun markPending(value: Int) {
        val i = index(value) ?: return
        synchronized(lock) {
            if (!pending[i]) { markedBeforePending[i] = markedAt[i]; supersededBeforePending[i] = supersededAt[i] }
            markedAt[i] = clock()
            supersededAt[i] = NONE
            pending[i] = true
        }
    }

    /** The pending write returned WRITTEN: the opposite mark now has only its grace left. */
    fun confirm(value: Int) {
        val i = index(value) ?: return
        synchronized(lock) {
            if (!pending[i]) return
            pending[i] = false
            if (markedAt[1 - i] != NONE) supersededAt[1 - i] = clock()
        }
    }

    /** A write that was marked but never happened. A pending mark gives way to what it replaced, so an earlier successful mark of the same value survives. */
    fun unmark(value: Int) {
        val i = index(value) ?: return
        synchronized(lock) {
            if (pending[i]) {
                markedAt[i] = markedBeforePending[i]
                supersededAt[i] = supersededBeforePending[i]
                markedBeforePending[i] = NONE
                pending[i] = false
            } else {
                markedAt[i] = NONE
                supersededAt[i] = NONE
                supersededAt[1 - i] = NONE // the opposite mark was never really replaced
            }
        }
    }

    /** The marks as one line, so [WdLedger] can keep them across a process death. Times are elapsed realtime of one boot. */
    fun export(): String = synchronized(lock) {
        listOf(markedAt, supersededAt, markedBeforePending, supersededBeforePending).joinToString("|") { it.joinToString(",") } +
            "|" + pending.joinToString(",") { if (it) "1" else "0" }
    }

    /** Puts back an [export]. A malformed line, or a time later than now (another boot's clock), leaves no marks at all. */
    fun restore(line: String?) {
        val now = clock()
        val parts = line?.split("|")
        val times = parts?.take(4)?.map { part -> part.split(",").map { it.toLongOrNull() } }
        val flags = parts?.getOrNull(4)?.split(",")
        val ok = parts != null && parts.size == 5 && times!!.all { it.size == 2 && it.none { v -> v == null } } && flags?.size == 2
        synchronized(lock) {
            unmarkAllLocked()
            if (!ok) return
            val t = times!!.map { pair -> pair.map { it!! } }
            // NONE (Long.MIN_VALUE) is kept as is; anything in the future cannot belong to this boot's clock.
            if (t.flatten().any { it != NONE && it > now }) return
            for (i in 0..1) {
                markedAt[i] = t[0][i]; supersededAt[i] = t[1][i]; markedBeforePending[i] = t[2][i]; supersededBeforePending[i] = t[3][i]
                pending[i] = flags!![i] == "1"
            }
        }
    }

    /** Forgets every mark. Kept for [WdLedger.resetForNewBoot] only: a caller that means one value uses [unmark]. */
    fun unmarkAll() {
        synchronized(lock) { unmarkAllLocked() }
    }

    private fun unmarkAllLocked() {
        markedAt.fill(NONE)
        supersededAt.fill(NONE)
        pending.fill(false)
        markedBeforePending.fill(NONE)
        supersededBeforePending.fill(NONE)
    }

    /** True when we wrote [value] within the window, and it was not replaced by the opposite write longer ago than the grace. */
    fun isRecent(value: Int): Boolean {
        val i = index(value) ?: return false
        synchronized(lock) {
            val at = markedAt[i]
            if (at == NONE) return false
            val now = clock()
            if (now - at >= windowMs) return false
            val replacedAt = supersededAt[i]
            return replacedAt == NONE || now - replacedAt < supersededGraceMs
        }
    }

    private fun index(value: Int): Int? = if (value == 0 || value == 1) value else null

    companion object {
        /** How long a write stays attributable to us. Long enough to cover the settings round-trip. */
        const val WINDOW_MS = 10_000L

        /** How long after the opposite write the earlier one still explains a late-read change: the shell read plus its retries. */
        const val SUPERSEDED_GRACE_MS = 3_000L
        private const val NONE = Long.MIN_VALUE
    }
}
