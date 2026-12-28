/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SwitchLines

/**
 * How the last Shizuku bring-up ended, for the always-on timeline (BabApps #701): the outcome reached only the setup log, which stops after the first
 * connection. One line when the outcome changes and is not a success, at most [MAX_LINES] per app process. It only says; nothing is decided on it.
 */
internal object ShizukuBindTold {
    /** [ShizukuBind] as a closed word. */
    enum class Word {
        READY_BOUND, NOT_INSTALLED, NOT_RUNNING, NO_PERMISSION, NOT_READY_BUT_READY, NOT_ANSWERING, START_FAILED, BIND_TIMED_OUT, STALE_RETIRED_OUT,
        MODE_CHANGED, LOCK_TIMED_OUT, SPARED_RECORDING_HOST, STOPPED_BY_CALL;

        companion object {
            fun of(bind: ShizukuBind): Word = when (bind) {
                ShizukuBind.ReadyBound -> READY_BOUND
                is ShizukuBind.NotReady -> when (bind.status) {
                    ShizukuStatus.NOT_INSTALLED -> NOT_INSTALLED
                    ShizukuStatus.NOT_RUNNING -> NOT_RUNNING
                    ShizukuStatus.NO_PERMISSION -> NO_PERMISSION
                    ShizukuStatus.READY -> NOT_READY_BUT_READY
                    ShizukuStatus.NOT_ANSWERING -> NOT_ANSWERING
                }
                ShizukuBind.StartFailed -> START_FAILED
                ShizukuBind.BindTimedOut -> BIND_TIMED_OUT
                ShizukuBind.StaleRetiredOut -> STALE_RETIRED_OUT
                ShizukuBind.ModeChanged -> MODE_CHANGED
                ShizukuBind.LockTimedOut -> LOCK_TIMED_OUT
                ShizukuBind.SparedRecordingHost -> SPARED_RECORDING_HOST
                ShizukuBind.StoppedByCall -> STOPPED_BY_CALL
            }
        }
    }

    const val MAX_LINES = 50
    private var last: Word? = null
    private var lines = 0

    /** The line for [bind], or null when it says nothing new (the same outcome again, a success, or the cap). */
    @Synchronized
    fun onBindOutcome(bind: ShizukuBind): SafeLine? {
        val word = Word.of(bind)
        val changed = word != last
        last = word
        if (!changed || word == Word.READY_BOUND || lines >= MAX_LINES) return null
        lines++
        return SafeLine.of(SwitchLines.SW_BIND_OUTCOME, Arg.code(word))
    }

    /** The mode changed, or a test starts again: the next outcome is new. The line cap stays for the process. */
    @Synchronized
    fun reset() { last = null }

    @Synchronized
    internal fun forgetForTest() { last = null; lines = 0 }
}
