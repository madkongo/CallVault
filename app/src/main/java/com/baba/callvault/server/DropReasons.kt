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
 * Why a live recorder binder was dropped on purpose (BabApps #484 SJ2): a closed list of our own reasons, each a template. Every caller of
 * `RecorderConnection.forceClear` and `RecorderBackend.retireShizukuService` passes one of these; neither takes text. SetupSj2ClosedWordsCoverageTest
 * holds every call site to this list, so a reason can neither be free text nor a computed value.
 */
internal object DropReasons {
    fun heldDeadLaunch(): SafeLine = SafeLine.of(SetupLines.DR_HELD_DEAD_LAUNCH)
    fun heldDeadCall(): SafeLine = SafeLine.of(SetupLines.DR_HELD_DEAD_CALL)
    fun debugFaultHostDies(): SafeLine = SafeLine.of(SetupLines.DR_DEBUG_FAULT_HOST_DIES)
    fun wedgedEndedByPid(): SafeLine = SafeLine.of(SetupLines.DR_WEDGED_ENDED_BY_PID)
    fun apkReplaced(): SafeLine = SafeLine.of(SetupLines.DR_APK_REPLACED)
    fun userStopped(): SafeLine = SafeLine.of(SetupLines.DR_USER_STOPPED)
    fun micStayedOn(): SafeLine = SafeLine.of(SetupLines.DR_MIC_STAYED_ON)
    fun hostDoesNotAnswer(): SafeLine = SafeLine.of(SetupLines.DR_HOST_DOES_NOT_ANSWER)

    /** The switch's teardown reason: the mode left and the mode entered. */
    fun belongsTo(from: PrivilegedMode, to: PrivilegedMode): SafeLine = SafeLine.of(SetupLines.DR_BELONGS_TO, Arg.code(from), Arg.code(to))

    /** The restore's reason: the mode that did not come up. */
    fun switchDidNotComeUp(target: PrivilegedMode): SafeLine = SafeLine.of(SetupLines.DR_SWITCH_DID_NOT_COME_UP, Arg.code(target))
}
