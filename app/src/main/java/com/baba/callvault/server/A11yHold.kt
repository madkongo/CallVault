/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines as V
import java.util.concurrent.CopyOnWriteArrayList

/** How an app call keeps both sides (BabApps #522, design §4), with the reason. Printed once per call: `app-call mic path: A11Y (LIST_CONFIRMED)`. */
internal data class MicPath(val path: A11yWord, val reason: A11yWord) {
    fun line(): SafeLine = SafeLine.of(V.RT_A11Y_PATH, Arg.code(path), Arg.code(reason))

    companion object {
        /** ON read back: the list path. Anything else: the no-list path (the 2.5.2 gate), with the failure as the reason. */
        fun of(o: A11yUidKeeper.Outcome): MicPath = when (o) {
            is A11yUidKeeper.Outcome.On -> MicPath(A11yWord.A11Y, A11yWord.LIST_CONFIRMED)
            is A11yUidKeeper.Outcome.Failed -> MicPath(A11yWord.NO_LIST, o.word)
        }

        /** The list was confirmed and our capture was still silenced, or silenced the call app: the phone does not honour it. */
        val QUIRK = MicPath(A11yWord.QUIRK, A11yWord.A11Y_NOT_HONOURED)
    }
}

/**
 * One app call's hold on the accessibility-uid list: sets it before the captures open, answers the near re-take's "is it ON", re-asserts on evidence,
 * and takes ours off at the call's end. Every step leaves an always-on line (capped) that rides on the capture health to the app's log.
 * Calls come from the capture start, the near feeder, the worker and the app's request; the keeper holds the one lock.
 */
internal class A11yHold(
    access: A11yUidAccess = A11yUidAccessReal,
    nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) : A11yNear {
    private val lines = CopyOnWriteArrayList<String>()
    private val keeper = A11yUidKeeper(access, nowMs, sink = ::record)

    @Volatile var path: MicPath = MicPath(A11yWord.NO_LIST, A11yWord.LIST_NOT_SET); private set
    @Volatile private var held = false
    @Volatile override var retakesStopped = false; private set

    /** Whether this call set the list and has not taken ours off yet. */
    val isActive: Boolean get() = held

    fun record(line: SafeLine) {
        val text = line.render()
        AppLogger.i(TAG, text)
        if (lines.size < MAX_LINES) lines += text
    }

    /** Before the captures open: puts ours on the list and decides the path (design §3 step 1-3). Never throws. */
    fun begin() {
        held = true
        val outcome = runCatching { keeper.assertList(A11yWord.SET, A11yWord.CALL_START) }
            .getOrElse { A11yUidKeeper.Outcome.Failed(A11yWord.FAILED_SETTER_THREW) }
        path = MicPath.of(outcome)
        record(path.line())
    }

    override fun confirmOn(why: A11yWord): Boolean = runCatching {
        if (why == A11yWord.BEFORE_RETAKE) keeper.confirmOn(why) else keeper.assertList(A11yWord.REASSERT, why).isOn
    }.getOrDefault(false)

    /** Puts the list back now (a trigger, not a read from the cache); true when ON is read back. When the path was NO_LIST and this worked, it is A11Y from here on. */
    fun reassert(why: A11yWord): A11yUidKeeper.Outcome {
        val o = runCatching { keeper.assertList(A11yWord.REASSERT, why) }.getOrElse { A11yUidKeeper.Outcome.Failed(A11yWord.FAILED_SETTER_THREW) }
        if (o.isOn && path.path == A11yWord.NO_LIST && path.reason != A11yWord.LIST_NOT_SET) { path = MicPath.of(o); record(path.line()) }
        return o
    }

    /** The phone did not honour a confirmed list: the path becomes QUIRK (logged once more, as the change). */
    fun markQuirk() {
        if (path == MicPath.QUIRK) return
        path = MicPath.QUIRK
        record(path.line())
    }

    /** The guard gave up: no more re-takes this call. */
    fun stopRetakes() { retakesStopped = true }

    /** At the call's end, after the captures are released: takes ours off the list (the list as read now, minus ours), once. */
    fun end() {
        if (!held) return
        held = false
        runCatching { keeper.remove(A11yWord.REMOVE, A11yWord.CALL_END) }
    }

    /** The lines this call wrote, for the capture health; "" when the list was never touched. */
    fun diagnostics(): String = lines.joinToString("\n")

    companion object {
        private const val TAG = "CV:A11yHold"
        private const val MAX_LINES = 60

        @Volatile private var startupNote = ""

        /** Daemon start: takes a stale uid 2000 left by a crash off the list (design §3). Only ours; never another uid. Never throws. */
        fun cleanStale(access: A11yUidAccess = A11yUidAccessReal, nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() }) {
            runCatching {
                val k = A11yUidKeeper(access, nowMs, sink = { line ->
                    AppLogger.i(TAG, line.render())
                    // Only a stale uid that was really there is worth a line in the next call's health.
                    if (!line.render().contains("result=NOT_PRESENT")) startupNote = line.render()
                })
                k.remove(A11yWord.CLEAN_STALE, A11yWord.DAEMON_START)
            }
        }

        /** The daemon-start line, once: the next call's health carries it. */
        fun takeStartupNote(): String = startupNote.also { startupNote = "" }
    }
}
