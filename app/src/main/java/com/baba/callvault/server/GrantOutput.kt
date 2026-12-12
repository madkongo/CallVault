/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * Reads back what a grant actually did, because the commands that perform them lie.
 *
 * `appops set --user 0 --uid <uid> RECORD_AUDIO allow` exits **0 and changes nothing** on Android 14+:
 * the system logs `Ignored setUidMode call for runtime permission app op` and moves on. Measured on an
 * emulator on 2026-08-24. Reporting that as a granted permission would send a user to look for a
 * problem somewhere else entirely — so [PrivilegedGrants] asks the system what is true afterwards, and
 * this object is the reading half.
 */
object GrantOutput {

    /**
     * Whether `appops get <pkg> <op>` says the **package** mode is `allow`.
     *
     * The "Uid mode:" line is deliberately excluded. It is the line a uid-level grant leaves behind,
     * usually still reading `ignore`, and it appears *first* — so anything that scans for the op name
     * and takes the first match reads the wrong answer, confidently.
     *
     * Once an op has been used the line carries more after the mode (`allow; time=+1h ago; duration=+3s`,
     * `allow (running)`, `allow; rejectTime=…`), so the mode is the token up to the first `;`, space or
     * end of line. The op name must be followed by `: ` (so `RECORD_AUDIO_X` is another op). Two package
     * lines that disagree make no claim.
     */
    fun appOpAllowed(output: String, opName: String): Boolean {
        val prefix = "$opName: "
        val modes = output.lineSequence()
            .map { it.trim() }
            .filterNot { it.startsWith("Uid mode:") }
            .filter { it.startsWith(prefix) }
            .map { line -> line.substring(prefix.length).takeWhile { it != ';' && it != ' ' } }
            .toList()
        return modes.isNotEmpty() && modes.all { it == "allow" }
    }

    /**
     * Whether `cmd role get-role-holders <role>` lists exactly [packageName].
     *
     * Matched entry by entry rather than by `contains`, because `com.baba.callvault.instrtest` is a real
     * package this project installs during instrumented runs, and it is not us.
     */
    fun holdsRole(output: String, packageName: String): Boolean =
        output.lineSequence()
            .flatMap { it.split(';').asSequence() }
            .map { it.trim() }
            .any { it == packageName }
}
