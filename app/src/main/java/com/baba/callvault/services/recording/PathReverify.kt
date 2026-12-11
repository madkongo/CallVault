/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.IRecorderService

/**
 * W3-G06 §2.4 (#253, H2, NH1): a capture path verifies its host right before its binder start. `isBinderAlive` can go stale between
 * the bring-up and the start (the host died during the handoff, or was replaced), so a held binder that reads dead, is not the host
 * the bring-up verified, or none at all after a bring-up that said "up", gets ONE more bring-up at once; the start then runs on
 * whatever host that gives. Never skipped on an earlier verdict (NH1: no "futile" skip). An unreadable liveness counts as alive (UNKNOWN keeps today's start).
 */
object PathReverify {

    /**
     * The host to start on, or null (the path then falls through, as today). §2.4: the host must be the one the bring-up verified
     * ([verified], by binder identity) AND alive; a replaced host (a successor, a hand-over since) is verified again too.
     */
    fun hostForStart(
        connected: Boolean,
        verified: android.os.IBinder?,
        held: () -> IRecorderService?,
        bringUpOnce: () -> Boolean,
    ): IRecorderService? {
        if (!connected) return null
        held()?.takeIf { alive(it) && sameHost(it, verified) }?.let { return it }
        if (!bringUpOnce()) return null
        return held()?.takeIf { alive(it) }
    }

    private fun sameHost(service: IRecorderService, verified: android.os.IBinder?): Boolean =
        verified == null || runCatching { service.asBinder() === verified }.getOrDefault(true)

    private fun alive(service: IRecorderService): Boolean =
        runCatching { service.asBinder()?.isBinderAlive ?: false }.getOrDefault(true)
}
