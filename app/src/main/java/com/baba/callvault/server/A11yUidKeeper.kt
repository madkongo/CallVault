/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines as V

/** What the accessibility-uid list has to offer the recorder: the dump to read it from and the setter to write it with. */
internal interface A11yUidAccess {
    /** `dumpsys media.audio_policy`; null when it timed out, failed or was cut short. */
    fun readDump(): String?

    /** Writes the WHOLE list; answers the status AudioSystem gave (0 = OK). Throws when the setter cannot be called at all. */
    fun write(uids: List<Int>): Int
}

/**
 * Keeps the recorder's own uid on the accessibility-uid list for the length of an app call, and takes it off again (BabApps #522, design §3).
 *
 * Rules, each held by a test:
 *  - the list is READ first; an unreadable list is never written (a write would drop other apps' uids), it is a failure with its reason;
 *  - what is written is "the list as read now, plus [uid]" or "minus [uid]", never a stale copy and never [uid] alone;
 *  - every write is read back, and only the read-back says ON (or removed); the setter's return value alone proves nothing;
 *  - ON is confirmed at a moment ([confirmedAtMs]): [isConfirmedWithin] answers from that moment without a read.
 *
 * Calls may come from the capture start (worker), the near feeder and the app's re-assert request, so every method that reads or writes
 * holds one lock. A read is bounded by the access ([A11yUidAccessReal.READ_MS]); the longest [assertList] is two reads, a write and one retry read.
 */
internal class A11yUidKeeper(
    private val access: A11yUidAccess,
    private val nowMs: () -> Long,
    private val uid: Int = A11yUids.SHELL_UID,
    private val sink: (SafeLine) -> Unit = {},
) {
    sealed class Outcome {
        /** [uid] is on the list, confirmed by a read; [wrote] says whether this call had to write it. */
        data class On(val wrote: Boolean) : Outcome()
        data class Failed(val word: A11yWord) : Outcome()
        val isOn: Boolean get() = this is On
    }

    @Volatile private var confirmedAtMs = NEVER
    @Volatile var lastOutcome: Outcome? = null; private set

    fun isConfirmedWithin(windowMs: Long): Boolean = confirmedAtMs.let { it != NEVER && nowMs() - it <= windowMs }

    /** Reads the list; one retry when the first read is unreadable. */
    private fun readList(): List<Int>? = A11yUids.parse(access.readDump()) ?: A11yUids.parse(access.readDump())

    /** Puts [uid] on the list and reads it back. [action] and [why] only name the line. */
    @Synchronized
    fun assertList(action: A11yWord, why: A11yWord): Outcome {
        val before = readList()
        if (before == null) return fail(action, why, emptyList(), false, emptyList(), A11yWord.FAILED_UNREADABLE)
        if (A11yUids.holds(before, uid)) return on(action, why, before, false, before)
        val status = try { access.write(A11yUids.withUid(before, uid)) } catch (t: Throwable) {
            if (t is InterruptedException) Thread.currentThread().interrupt()
            return fail(action, why, before, false, emptyList(), A11yWord.FAILED_SETTER_THREW)
        }
        if (status != 0) return fail(action, why, before, true, emptyList(), A11yWord.FAILED_SETTER_STATUS)
        val after = readList() ?: return fail(action, why, before, true, emptyList(), A11yWord.FAILED_UNREADABLE)
        return if (A11yUids.holds(after, uid)) on(action, why, before, true, after) else fail(action, why, before, true, after, A11yWord.FAILED_NOT_STORED)
    }

    /**
     * ON now, for a re-take: from the last confirmation when it is at most [windowMs] old, else after a fresh [assertList]. An unreadable or failed
     * list is false, never "still on".
     */
    @Synchronized
    fun confirmOn(why: A11yWord, windowMs: Long = CONFIRM_WINDOW_MS): Boolean {
        if (isConfirmedWithin(windowMs)) return true
        return assertList(A11yWord.REASSERT, why).isOn
    }

    /** Takes [uid] off the list (the list as read now, minus [uid]) and reads it back. Other uids are never touched. */
    @Synchronized
    fun remove(action: A11yWord, why: A11yWord): A11yWord {
        confirmedAtMs = NEVER
        val before = readList()
        if (before == null) return finishRemove(action, why, emptyList(), false, emptyList(), A11yWord.FAILED_UNREADABLE)
        if (!A11yUids.holds(before, uid)) return finishRemove(action, why, before, false, before, A11yWord.NOT_PRESENT)
        val status = try { access.write(A11yUids.withoutUid(before, uid)) } catch (t: Throwable) {
            if (t is InterruptedException) Thread.currentThread().interrupt()
            return finishRemove(action, why, before, false, emptyList(), A11yWord.FAILED_SETTER_THREW)
        }
        val after = readList()
        val word = when {
            status != 0 -> A11yWord.FAILED_SETTER_STATUS
            after == null -> A11yWord.FAILED_UNREADABLE
            A11yUids.holds(after, uid) -> A11yWord.NOT_REMOVED
            else -> A11yWord.REMOVED
        }
        return finishRemove(action, why, before, true, after.orEmpty(), word)
    }

    private fun on(action: A11yWord, why: A11yWord, before: List<Int>, wrote: Boolean, after: List<Int>): Outcome {
        confirmedAtMs = nowMs()
        return done(Outcome.On(wrote), action, why, before, wrote, after, A11yWord.ON)
    }

    private fun fail(action: A11yWord, why: A11yWord, before: List<Int>, wrote: Boolean, after: List<Int>, word: A11yWord): Outcome {
        confirmedAtMs = NEVER
        return done(Outcome.Failed(word), action, why, before, wrote, after, word)
    }

    private fun done(o: Outcome, action: A11yWord, why: A11yWord, before: List<Int>, wrote: Boolean, after: List<Int>, result: A11yWord): Outcome {
        lastOutcome = o
        sink(line(action, why, before, wrote, after, result))
        return o
    }

    private fun finishRemove(action: A11yWord, why: A11yWord, before: List<Int>, wrote: Boolean, after: List<Int>, result: A11yWord): A11yWord {
        sink(line(action, why, before, wrote, after, result))
        return result
    }

    private fun line(action: A11yWord, why: A11yWord, before: List<Int>, wrote: Boolean, after: List<Int>, result: A11yWord): SafeLine =
        SafeLine.of(V.RT_A11Y_LIST, Arg.code(action), Arg.code(why), uids(before), Arg.flag(wrote), uids(after), Arg.code(result))

    companion object {
        private const val NEVER = Long.MIN_VALUE

        /** A confirmation this young answers a re-take's "is the list on" without a read (design §3). */
        const val CONFIRM_WINDOW_MS = 2_000L

        fun uids(list: List<Int>): Arg = Arg.list(list.map { Arg.uid(it) }, ListSep.SPACE)
    }
}
