/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.KeepAliveLines
import java.util.concurrent.ConcurrentHashMap

/**
 * The keep-alive's per-tick blocking work on ONE owned worker (G07-E, #368), replacing a new raw thread per tick for the timeline snapshot and the
 * USB-debugging read (about 2,900 thread creations a day on an awake phone).
 *
 * Only the snapshot (per kind) and the USB read are coalesced: a request while an equal one still waits is absorbed, because its run would see the same
 * state. G04-A's per-tick "the watch is alive" mark and the reboot decision's retry are [latest] on workers of their own, so a slow snapshot or USB read never delays
 * the heartbeat the reboot is judged against; one mark is as good as five for a judgement that reads the newest.
 * A request made while its own run is under way is kept (the key is released before the work starts). A run that throws is logged by class and never
 * stops the worker or leaves its key held.
 */
internal class KeepAliveIo(private val post: (Runnable) -> Boolean) {

    private val pending = ConcurrentHashMap.newKeySet<String>()

    /** A timeline snapshot (and what rides it), coalesced per [kind]. False when the worker is stopped. */
    fun snapshot(kind: String, work: () -> Unit): Boolean = coalesced("snapshot/$kind", work)

    /** The USB-debugging read, coalesced per [kind] (a tick's due-check must not absorb an event's read-at-once). False when the worker is stopped. */
    fun usbRead(kind: String, work: () -> Unit): Boolean = coalesced("usb-read/$kind", work)

    /**
     * Latest-wins: a request while an equal one still waits is absorbed, so a worker stalled behind a slow run holds at most one of [key]
     * (the heartbeat mark and the reboot retry each run on a worker of their own, G07-E r2). False when the worker is stopped.
     */
    fun latest(key: String, work: () -> Unit): Boolean = coalesced("latest/$key", work)

    private fun coalesced(key: String, work: () -> Unit): Boolean {
        if (!pending.add(key)) return true
        val posted = post(Runnable { pending.remove(key); run(work) })
        if (!posted) pending.remove(key)
        return posted
    }

    private fun run(work: () -> Unit) {
        try {
            work()
        } catch (t: Throwable) {
            AppLogger.w(TAG, SafeLine.of(KeepAliveLines.IO_STEP_FAILED, Arg.cls(t)).render())
        }
    }

    private companion object {
        const val TAG = "CV:KeepAliveIo"
    }
}
