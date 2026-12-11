/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import androidx.work.Constraints
import androidx.work.NetworkType
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DriveLines

/**
 * T6 of G16 §4.1: the network each Drive job waits for, in one place. The copy workers (the after-call route, routeSidecar, the
 * catch-up) and the sweep wait for a network that is not roaming, or an unmetered one while "Back up to Drive only on unmetered Wi-Fi"
 * is on. [signature] names the rule, so a scheduler whose request was built under another rule re-enqueues it. Not gated: G01's user
 * sidecars (a few hundred bytes that carry the durable star) and user deletes; presence opens and move proofs are unmetered always.
 */
object DriveNetworkRule {
    fun networkType(context: Context): NetworkType =
        if (com.baba.callvault.data.AppPreferences(context).isDriveWifiOnly()) NetworkType.UNMETERED else NetworkType.NOT_ROAMING

    fun copyConstraints(context: Context): Constraints = Constraints.Builder().setRequiredNetworkType(networkType(context)).build()

    fun sweepConstraints(context: Context): Constraints = copyConstraints(context)

    /** "net-connected" is the sweep's signature suffix since before G16, kept for the default so an update reschedules nothing. */
    fun signature(context: Context): String = if (networkType(context) == NetworkType.UNMETERED) "net-unmetered" else "net-connected"

    /** [signature] as a journal fragment: one of two words. */
    fun signatureLine(context: Context): SafeLine =
        SafeLine.of(if (networkType(context) == NetworkType.UNMETERED) DriveLines.W_NET_UNMETERED else DriveLines.W_NET_CONNECTED)

    /** A Drive job started under the Wi-Fi-only rule: an unmetered network was there (the stale notice's evidence, L5). */
    fun recordStart(context: Context, now: Long = System.currentTimeMillis()) {
        val prefs = com.baba.callvault.data.AppPreferences(context)
        if (prefs.isDriveWifiOnly()) prefs.setUnmeteredSeenAt(now)
    }
}
