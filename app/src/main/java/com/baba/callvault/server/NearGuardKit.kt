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
import com.baba.callvault.utils.safelog.templates.VoipLines as V
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One app call's guard and list hold, wired together (BabApps #522): the [NearGuard] reads the call app's captures and acts, through the session's own
 * release, re-open and give-up; the [A11yHold] keeps the list. Also carries the one pending "re-take now" the list change asks for.
 */
internal class NearGuardKit(
    val hold: A11yHold,
    readCaps: () -> List<VoipCallCandidates.RawCap>?,
    callUid: () -> Int,
    userMuted: () -> Boolean?,
    private val releaseNear: () -> Unit,
    private val reopenNear: () -> Boolean,
    private val giveUpNear: (Int) -> Unit,
) : NearGuard.Actions {
    val guard = CallAppGuard()
    val near = NearGuard(guard, readCaps, callUid, userMuted, this, hold::record)
    private val retakeWanted = AtomicBoolean(false)

    /** True once, after a list change asked for a re-take (a start makes Android recalculate who is silenced). */
    fun takeRetakeRequest(): Boolean = retakeWanted.getAndSet(false)

    /**
     * The app saw an accessibility change (design §3 trigger a): put the list back. When it had to be written, one re-take is wanted at once and a reading
     * is due soon; returns whether the list had to be written.
     */
    fun reassertFromApp(nowMs: () -> Long): Boolean {
        val o = hold.reassert(A11yWord.APP_OBSERVER)
        val wrote = o is A11yUidKeeper.Outcome.On && o.wrote
        if (wrote) { retakeWanted.set(true); near.soon(nowMs()) }
        return wrote
    }

    override fun releaseNear() = releaseNear.invoke()

    override fun reassert(): Boolean = hold.reassert(A11yWord.CALL_APP_SILENCED).isOn

    override fun reopen(): Boolean = reopenNear()

    override fun giveUp(uid: Int) {
        hold.stopRetakes()
        if (hold.path.path == A11yWord.A11Y) hold.markQuirk()
        hold.record(SafeLine.of(V.RT_A11Y_GUARD, Arg.code(A11yWord.GUARD_GAVE_UP), Arg.uid(uid)))
        giveUpNear(uid)
    }
}
