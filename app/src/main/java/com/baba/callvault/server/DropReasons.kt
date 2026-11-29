/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines

/**
 * Why a live recorder binder was dropped on purpose (BabApps #484 SJ2): a closed list of our own reasons, each a template. [of] maps the text
 * the callers in other files still pass (`RecorderConnection.forceClear(String)`, `RecorderBackend.retireShizukuService(String)`) to its template;
 * DropReasonsCoverageTest holds the list to every literal in the code, so a real caller cannot fall into [SetupLines.DR_UNLISTED].
 */
internal object DropReasons {

    private val BY_TEXT: Map<String, SetupLines> = listOf(
        SetupLines.DR_HELD_DEAD_LAUNCH, SetupLines.DR_HELD_DEAD_CALL, SetupLines.DR_DEBUG_FAULT_HOST_DIES, SetupLines.DR_WEDGED_ENDED_BY_PID,
        SetupLines.DR_APK_REPLACED, SetupLines.DR_USER_STOPPED, SetupLines.DR_MIC_STAYED_ON,
    ).associateBy { it.text }

    /** The text of a reason that carries no value: the closed ones, and nothing else. */
    fun knownTexts(): Set<String> = BY_TEXT.keys

    fun of(text: String): SafeLine = BY_TEXT[text]?.let { SafeLine.of(it) } ?: SafeLine.of(SetupLines.DR_UNLISTED)

    /** The switch's teardown reason: the mode left and the mode entered. */
    fun belongsTo(from: PrivilegedMode, to: PrivilegedMode): SafeLine = SafeLine.of(SetupLines.DR_BELONGS_TO, Arg.code(from), Arg.code(to))

    /** The restore's reason: the mode that did not come up. */
    fun switchDidNotComeUp(target: PrivilegedMode): SafeLine = SafeLine.of(SetupLines.DR_SWITCH_DID_NOT_COME_UP, Arg.code(target))
}
