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

/** A file (or a stand-in) that says "a daemon of ours wrote [A11yUids.SHELL_UID] to the list": the proof the next daemon needs before it removes a stale uid. */
internal interface A11yMarker {
    fun isSet(): Boolean
    /** True when it was written. */
    fun set(): Boolean
    fun clear()

    companion object {
        val NONE: A11yMarker = object : A11yMarker {
            override fun isSet() = false
            override fun set() = true // no marker is kept: nothing to write, nothing failed
            override fun clear() {}
        }
    }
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
    private val marker: A11yMarker = A11yMarker.NONE,
) {
    sealed class Outcome {
        /** [uid] is on the list, confirmed by a read; [wrote] says whether this call had to write it. */
        data class On(val wrote: Boolean) : Outcome()
        data class Failed(val word: A11yWord) : Outcome()
        val isOn: Boolean get() = this is On
    }

    @Volatile private var confirmedAtMs = NEVER

    /** After [closeAndRemove] no write happens any more (a late re-assert is a logged no-op). Read and set under the lock. */
    private var closed = false

    /** True while this keeper wrote [uid] and has not taken it off: only then does the call's end remove it. */
    @get:Synchronized val owns: Boolean get() = owned
    private var owned = false

    /** The list as read once now (no retry); null when unreadable. For the settle loop. */
    @Synchronized fun snapshot(): List<Int>? = readList(retry = false)

    /**
     * One read, no write: whether [uid] is on the list now. Null when unreadable. A missing uid forgets the confirmation at once, so no re-take
     * trusts a list that no longer holds us (Android can rewrite it when a service binds or unbinds, with no Settings change).
     */
    @Synchronized fun checkPresent(): Boolean? = checkList()?.let { A11yUids.holds(it, uid) }

    /** [checkPresent] that hands back the list it read (BabApps #545 S1-H3: the hold compares it with the binder's set); null when closed or unreadable. */
    @Synchronized fun checkList(): List<Int>? {
        if (closed) return null
        val epochAtStart = epoch.get()
        val read = readList(retry = false) ?: return null
        if (!A11yUids.holds(read, uid) && epoch.get() == epochAtStart) clearConfirmation()
        return read
    }

    /** An accessibility change was seen: "ON" is no longer known, so no re-take trusts it until a read says so. */
    fun clearConfirmation() { epoch.incrementAndGet(); confirmedAtMs = NEVER }

    /** Bumped by every [clearConfirmation]: a job confirms ON only when no clear came between its read and its answer (a stale ON after a clear would let a re-take trust a list that was just rewritten). */
    private val epoch = java.util.concurrent.atomic.AtomicLong(0)
    @Volatile var lastOutcome: Outcome? = null; private set

    fun isConfirmedWithin(windowMs: Long): Boolean = confirmedAtMs.let { it != NEVER && nowMs() - it <= windowMs }

    /** Reads the list; one retry when the first read is unreadable. */
    private fun readList(retry: Boolean = true): List<Int>? = A11yUids.parse(access.readDump()) ?: if (retry) A11yUids.parse(access.readDump()) else null

    /** Puts [uid] on the list and reads it back. [action] and [why] only name the line. */
    @Synchronized
    fun assertList(action: A11yWord, why: A11yWord, retry: Boolean = true): Outcome =
        assertWith(action, why, retry) { A11yUids.withUid(it, uid) }

    /** Like [assertList], writing [A11yUids.reconcile] of the settled read and the app's set (design C). */
    @Synchronized
    fun assertReconciled(action: A11yWord, why: A11yWord, app: Set<Int>?, removed: Set<Int>): Outcome =
        assertWith(action, why, true) { A11yUids.reconcile(it, app, removed, uid) }

    private fun assertWith(action: A11yWord, why: A11yWord, retry: Boolean, target: (List<Int>) -> List<Int>): Outcome {
        if (closed) return fail(action, why, emptyList(), false, emptyList(), A11yWord.CLOSED)
        val epochAtStart = epoch.get()
        val before = readList(retry)
        if (before == null) return fail(action, why, emptyList(), false, emptyList(), A11yWord.FAILED_UNREADABLE)
        val wanted = target(before)
        if (wanted == before) {
            // Our own marker says a daemon of ours wrote this entry and its removal failed: it is ours to take off at this call's end (never a uid that was there on its own).
            if (action == A11yWord.SET && A11yUids.holds(before, uid) && marker.isSet()) owned = true
            return on(action, why, before, false, before, epochAtStart)
        }
        // Ours to take off at the end only when this write adds it (never a uid that was already there); an unconfirmed write may still have landed.
        if (!A11yUids.holds(before, uid)) {
            if (!marker.set()) sink(SafeLine.of(V.RT_A11Y_OWN, Arg.code(A11yWord.MARKER_FAILED), Arg.uid(uid)))
            owned = true
        }
        val status = try { access.write(wanted) } catch (t: Throwable) {
            if (t is InterruptedException) Thread.currentThread().interrupt()
            return fail(action, why, before, false, emptyList(), A11yWord.FAILED_SETTER_THREW)
        }
        if (status != 0) return fail(action, why, before, true, emptyList(), A11yWord.FAILED_SETTER_STATUS)
        val after = readList(retry) ?: return fail(action, why, before, true, emptyList(), A11yWord.FAILED_UNREADABLE)
        return if (A11yUids.holds(after, uid)) on(action, why, before, true, after, epochAtStart) else fail(action, why, before, true, after, A11yWord.FAILED_NOT_STORED)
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

    private fun on(action: A11yWord, why: A11yWord, before: List<Int>, wrote: Boolean, after: List<Int>, epochAtStart: Long): Outcome {
        if (epoch.get() == epochAtStart) {
            confirmedAtMs = nowMs()
            if (epoch.get() != epochAtStart) confirmedAtMs = NEVER // a clear landed between the check and the set
        }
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

    /** The call's end: closes the keeper, then takes [uid] off only when this call wrote it; otherwise nothing is touched (NOT_OURS). */
    @Synchronized
    fun closeAndRemove(action: A11yWord, why: A11yWord): A11yWord {
        closed = true
        confirmedAtMs = NEVER
        if (!owned) return finishRemove(action, why, emptyList(), false, emptyList(), A11yWord.NOT_OURS)
        return remove(action, why)
    }

    private fun finishRemove(action: A11yWord, why: A11yWord, before: List<Int>, wrote: Boolean, after: List<Int>, result: A11yWord): A11yWord {
        if (result == A11yWord.REMOVED || result == A11yWord.NOT_PRESENT) { owned = false; marker.clear() }
        sink(line(action, why, before, wrote, after, result))
        return result
    }

    private fun line(action: A11yWord, why: A11yWord, before: List<Int>, wrote: Boolean, after: List<Int>, result: A11yWord): SafeLine =
        SafeLine.of(V.RT_A11Y_LIST, Arg.code(action), Arg.code(why), uids(before), Arg.flag(wrote), uids(after), Arg.code(result))

    companion object {
        private const val NEVER = Long.MIN_VALUE

        /** A confirmation this young answers a re-take's "is the list on" without a read (design §3). */
        const val CONFIRM_WINDOW_MS = 2_000L

        /** `u10320,u2000`: each uid carries a letter, so a list can never read as a phone number to the redactor. */
        fun uids(list: List<Int>): Arg = Arg.list(list.map { Arg.line(SafeLine.of(V.RT_A11Y_UID, Arg.uid(it))) }, ListSep.COMMA_TIGHT)
    }
}
