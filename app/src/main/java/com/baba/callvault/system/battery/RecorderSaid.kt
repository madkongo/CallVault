/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.battery

import com.baba.callvault.integrations.adb.RecorderWriteAnswer
import com.baba.callvault.server.BatteryAllowListWrite
import com.baba.callvault.server.DebuggingSettingWrite
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines

/**
 * What OUR recorder answered to the battery allow-list write, as a typed always-on line (BabApps #484 D2 round 2). The answer is our
 * own text ([BatteryAllowListWrite]), so it is read back into closed words, never skeletoned: each form the producer writes is a
 * [Kind], with the answer code ([RecorderWriteAnswer]) beside it. Only the one foreign part, the shell's own words after
 * `failed: exit N:`, is a skeleton. A text that is none of these forms is never printed: a salted key of it and its length.
 */
internal object RecorderSaid {

    /** The forms of the producer's answers. */
    enum class Kind { ADDED_OTHER, OK_OTHER, NOT_A_PACKAGE, BUSY_CALL, REFUSED_OTHER, DID_NOT_RUN, FAILED_EXIT, FAILED_THREW, ALREADY, NO_ANSWER }

    private const val SHELL_TAIL_MAX = 120

    fun line(answer: String?, ourPackage: String): SafeLine {
        val code = RecorderWriteAnswer.parse(answer)
        if (answer == null) return SafeLine.of(SystemLines.BATT_D_SAID_KIND, Arg.code(Kind.NO_ANSWER), Arg.code(code))
        val ok = DebuggingSettingWrite.OK
        val failed = DebuggingSettingWrite.FAILED
        val refused = DebuggingSettingWrite.REFUSED
        return when {
            answer == "$ok: ${BatteryAllowListWrite.ADDED} $ourPackage" -> SafeLine.of(SystemLines.BATT_D_SAID_ADDED, Arg.pkg(ourPackage))
            answer.startsWith("$ok: ${BatteryAllowListWrite.ADDED}") -> kind(Kind.ADDED_OTHER, code)
            answer == ok || answer.startsWith("$ok:") -> kind(Kind.OK_OTHER, code)
            answer == "$refused: ${BatteryAllowListWrite.NOT_A_PACKAGE}" -> kind(Kind.NOT_A_PACKAGE, code)
            answer.startsWith(DebuggingSettingWrite.REFUSED_CALL_PREFIX) -> kind(Kind.BUSY_CALL, code)
            answer.startsWith(refused) -> kind(Kind.REFUSED_OTHER, code)
            answer == "$failed: ${BatteryAllowListWrite.DID_NOT_RUN}" -> kind(Kind.DID_NOT_RUN, code)
            answer.startsWith("$failed: ${BatteryAllowListWrite.EXIT_WORD} ") -> exit(answer.removePrefix("$failed: ${BatteryAllowListWrite.EXIT_WORD} "), code)
            answer.startsWith("$failed:") -> kind(Kind.FAILED_THREW, code)
            answer.startsWith(DebuggingSettingWrite.ALREADY) -> kind(Kind.ALREADY, code)
            else -> SafeLine.of(SystemLines.BATT_D_SAID_UNKNOWN, Arg.code(code), Arg.key(answer), Arg.count(answer.length))
        }
    }

    private fun kind(kind: Kind, code: RecorderWriteAnswer) = SafeLine.of(SystemLines.BATT_D_SAID_KIND, Arg.code(kind), Arg.code(code))

    /** `failed: exit N: <the shell's text>`: N is a number, the shell's text is foreign, so a skeleton of its first 120 characters. */
    private fun exit(rest: String, code: RecorderWriteAnswer): SafeLine {
        val status = rest.substringBefore(':').trim().toIntOrNull() ?: return kind(Kind.FAILED_THREW, code)
        val tail = rest.substringAfter(':', "").map { if (it.isISOControl()) ' ' else it }.joinToString("").trim().take(SHELL_TAIL_MAX)
        return SafeLine.of(SystemLines.BATT_D_SAID_EXIT, Arg.status(status), Arg.code(code), Arg.skeleton(tail))
    }
}
