/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import java.io.File

/**
 * The shell install as four bounded steps (W3-G17 14.3, M1): create the session, write the verified bytes, ask the call gate
 * AFTER the bytes, commit. The last call check used to come before the 70 MB stream; now a call that started during the stream
 * calls the install off (the session is abandoned) instead of being replaced under.
 *
 * The shell is a seam ([Exec]) so every row is testable with a fake; [UpdateInstaller] supplies the embedded-ADB one.
 */
internal object ShellInstallSteps {

    /** The step an install stopped at, for the always-on line. */
    enum class Step { CREATE, WRITE, COMMIT }

    /** What one command printed. [Dropped] = the stream could not be opened or written (not "the app was replaced"). */
    sealed class Reply {
        class Text(val text: String) : Reply()
        object Dropped : Reply()
    }

    /** Runs one `exec:` command; streams [stdin] to it when given. Blocking. */
    fun interface Exec {
        fun run(command: String, stdin: File?, readBudgetMs: Long): Reply
    }

    /** `Success: created install session [123]` to 123; anything else to null. Not a regex: the id is what sits between the brackets. */
    internal fun parseSessionId(text: String): Int? {
        if (!text.contains("Success")) return null
        val inside = text.substringAfter('[', "").substringBefore(']', "")
        return inside.trim().toIntOrNull()
    }

    fun install(
        exec: Exec,
        apk: File,
        size: Long,
        pkg: String,
        callFree: () -> Boolean,
        log: (SafeLine) -> Unit,
    ): UpdateInstaller.ShellResult {
        val created = exec.run("pm install-create -r -S $size", null, CREATE_BUDGET_MS)
        val id = (created as? Reply.Text)?.text?.let(::parseSessionId)
        if (id == null) return failed(log, Step.CREATE)

        val written = exec.run("pm install-write -S $size $id base -", apk, WRITE_BUDGET_MS)
        if ((written as? Reply.Text)?.text?.contains("Success") != true) {
            abandon(exec, id, log)
            return failed(log, Step.WRITE)
        }

        // After the bytes, before the commit: the last moment the install can still be called off.
        if (!callFree()) {
            abandon(exec, id, log)
            return UpdateInstaller.ShellResult.DEFERRED_CALL_IN_PROGRESS
        }

        // On success the SHELL process (adb/shell uid, survives the replace) re-grants WRITE_SECURE_SETTINGS and `am start`s the
        // launcher activity, bypassing the background-launch limits the app itself is under.
        val grant = "pm grant $pkg android.permission.WRITE_SECURE_SETTINGS"
        val committed = exec.run("pm install-commit $id && { $grant; am start -n $pkg/$pkg.MainActivity; }", null, COMMIT_BUDGET_MS)
        if (committed !is Reply.Text) return failed(log, Step.COMMIT)
        // "Failure" is pm's verdict. No verdict, or an EOF, means the app is being replaced: the install is under way.
        return if (committed.text.contains("Failure")) failed(log, Step.COMMIT) else UpdateInstaller.ShellResult.DISPATCHED
    }

    private fun abandon(exec: Exec, id: Int, log: (SafeLine) -> Unit) {
        val reply = runCatching { exec.run("pm install-abandon $id", null, CREATE_BUDGET_MS) }.getOrNull()
        if (reply !is Reply.Text) log(SafeLine.of(SystemLines.UPDATE_ABANDON_FAILED, Arg.code(AbandonPlace.SHELL_STEPS)))
    }

    private fun failed(log: (SafeLine) -> Unit, step: Step): UpdateInstaller.ShellResult {
        log(SafeLine.of(SystemLines.UPDATE_SHELL_STEP_FAILED, Arg.code(step)))
        return UpdateInstaller.ShellResult.FAILED
    }

    private const val CREATE_BUDGET_MS = 10_000L
    private const val WRITE_BUDGET_MS = 60_000L
    private const val COMMIT_BUDGET_MS = 20_000L
}

/** Where an abandon failed, for the always-on line. */
internal enum class AbandonPlace { SHELL_STEPS, SESSION_API, OLDER_SESSION, CONFIRM_WATCH }
