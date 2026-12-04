/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import com.baba.callvault.utils.safelog.templates.ShizukuLines

/**
 * Wraps the handful of operations that deliberately restart `adbd`, so one that stops somebody else's
 * Shizuku server starts it again and says so, instead of leaving it a mystery.
 *
 * There are exactly three of them: arming the off-Wi-Fi loopback listener (`tcpip:`), closing it again
 * (`usb:`), and changing the Default USB Configuration (`svc usb setScreenUnlockedFunctions`). Writing
 * `adb_wifi_enabled` is deliberately **not** on the list: measured on the OP9 on 2026-09-18, a full
 * off-and-on of Wireless debugging with USB debugging enabled left `adbd`'s pid unchanged and Shizuku
 * running, and the one path that cycles it when USB debugging is off ([AdbShell.reviveAdbdIfStopped])
 * only ever runs when `adbd` is already stopped — by which time any Shizuku server is already gone.
 *
 * See [ShizukuChurnPolicy] for why this only ever *tells* and never cancels, and [ShizukuHealPolicy]
 * for what it does about it afterwards.
 */
object AdbdChurnNotice {

    private const val TAG = "CV:AdbdChurn"

    /**
     * Runs [block], which restarts `adbd`, then starts Shizuku again if the restart stopped a running
     * server, from the install dir that server was PROVEN to come from, and tells the user either way.
     *
     * The check is taken **before** the block, because afterwards the evidence is gone — that is the
     * whole difficulty with this class of failure, and why the reporter could only describe it as
     * Shizuku "disabling automatically". It is also what keeps the heal honest: only a server that was
     * answering a moment ago is one CallVault stopped and owes a restart. The same look reads the origin of that
     * server (N2-044, [ShizukuOriginSample]): after the restart nothing is left to read.
     *
     * Order: sample, then [recheck] (the caller's own last veto, asked AFTER the read because the read takes a moment: audit #15),
     * then [block]. A veto means [block] never runs, nothing is restarted, nothing is healed, and [onVetoed] gives the result.
     * A read that fails is an unknown origin and never stops the restart (the ADB work is the point of the call).
     *
     * The heal itself does not run here. [ShizukuRestarter.healAfterAdbdRestart] hands it to a thread
     * that queues behind [AdbShell.heavyAdbLock], so it can never get in front of the ADB work
     * this wraps, and [block]'s result reaches the caller with no added delay.
     *
     * @param what a short description of the operation, for the log.
     * @param underDialog true when a dialog on screen already warned the user; what it covered is not
     *   repeated, but what it could not know — that CallVault tried to start Shizuku again — is.
     */
    fun <T> around(
        context: Context,
        what: String,
        underDialog: Boolean = false,
        recheck: () -> CallBlock?,
        onVetoed: (CallBlock) -> T,
        block: () -> T,
    ): T {
        val advice = ShizukuChurnPolicy.decide(
            shizukuServerRunning = runCatching { com.baba.callvault.server.ShizukuStatusRead.isRunning(context) }.getOrDefault(false),
            underDialog = underDialog,
        )
        val origin = if (advice == ShizukuChurnAdvice.NOTHING) null else sampleOrigin(context)
        // Read before the restart, with the origin: afterwards a shell server is gone and a root one says nothing new. A binder call, bounded by probe().
        val kind = if (advice == ShizukuChurnAdvice.NOTHING) ShizukuServerKind.UNKNOWN else serverKind()
        val vetoed = try { recheck() } catch (e: Exception) { CallBlock.UNREADABLE }
        if (vetoed != null) return onVetoed(vetoed)
        val result = block()
        when (advice) {
            ShizukuChurnAdvice.NOTHING -> Unit
            ShizukuChurnAdvice.WARN_FIRST, ShizukuChurnAdvice.TELL_AFTER -> {
                AppLogger.w(TAG, SafeLine.of(ShizukuChurnPolicy.restartLine(kind)).render())
                runCatching {
                    ShizukuRestarter.healAfterAdbdRestart(
                        context,
                        what,
                        underDialog = advice == ShizukuChurnAdvice.WARN_FIRST,
                        origin = origin ?: ShizukuOrigin.Unknown(OriginWhy.NOT_SAMPLED),
                    )
                }.onFailure { AppLogger.w(TAG, "Could not start the Shizuku heal: ${it.javaClass.simpleName}") }
            }
        }
        return result
    }

    /** The running server's kind from its uid; a hung, silent or unreadable probe is UNKNOWN, never a guess. */
    private fun serverKind(): ShizukuServerKind =
        ShizukuServerKind.ofUid(runCatching { com.baba.callvault.server.ShizukuBackend.probe().uid }.getOrNull())

    /** The origin of the running server, said once on the timeline; a failure is an unknown origin, never a throw. */
    private fun sampleOrigin(context: Context): ShizukuOrigin {
        val origin = try {
            ShizukuOriginSample.forContext(context)
        } catch (e: Exception) {
            ShizukuOrigin.Unknown(OriginWhy.NO_ANSWER)
        }
        runCatching {
            TransportTimeline.event(context, SafeLine.of(ShizukuLines.SZR_SAMPLED))
            TransportTimeline.event(context, SafeLine.of(origin.whyNot?.word ?: AdbLines.OW_PROVEN))
            // The class of what threw, never its message: 2026-12-03 "the shell could not be opened" was all the log said.
            (origin as? ShizukuOrigin.Unknown)?.cause?.let { TransportTimeline.event(context, SafeLine.of(AdbLines.OW_FAILED_WITH, Arg.cls(it))) }
        }
        return origin
    }
}
