/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.TrustAllowReply
import com.baba.callvault.server.TrustEntry
import com.baba.callvault.server.TrustSnapshot
import com.baba.callvault.server.WifiTrustWire
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag

/**
 * BabApps #554: the app's side of the recorder's `wifiTrust` op. Every call is bounded ([BoundedCall], one slot per op) so a
 * hung binder never holds a join run, a toggle or a recovery. Null always means "the recorder did not answer" (dead, busy with
 * a call, too old to know the op, or hung): never a default value.
 */
internal object TrustRecorderClient {
    /** The R0 ping and every read: a recorder that does not answer a snapshot in this long is treated as down. */
    const val PING_MS = 2_000L

    /** An allow reads the list back twice (0.5 s, then 1.5 s): 8 entries and two reads fit in this. */
    const val ALLOW_MS = 6_000L

    private fun call(op: String, args: Array<String>?, capMs: Long): String? {
        val svc = RecorderConnection.service ?: return null
        val r = BoundedCall.run(BoundedName.WIFI_TRUST, capMs, { SetupLog.w(SetupTag.ADB_SHELL, it) }, slot = op) {
            svc.wifiTrust(op, args)
        }
        return (r as? BoundedResult.Done)?.value
    }

    fun snapshot(): TrustSnapshot? = WifiTrustWire.decodeSnapshot(call(WifiTrustWire.OP_SNAPSHOT, null, PING_MS))

    fun identity(): TrustSnapshot? = WifiTrustWire.decodeSnapshot(call(WifiTrustWire.OP_IDENTITY, null, PING_MS))

    fun allow(entries: List<TrustEntry>): TrustAllowReply? =
        WifiTrustWire.decodeAllow(call(WifiTrustWire.OP_ALLOW, entries.map { WifiTrustWire.entry(it) }.toTypedArray(), ALLOW_MS))

    /** (proven, why); null when no answer. A "busy" answer is (null, "busy"). */
    fun disableProven(): Pair<Boolean?, String?>? = WifiTrustWire.decodeVerdict(call(WifiTrustWire.OP_DISABLE_PROVEN, null, PING_MS))

    fun guard(): Pair<Boolean?, String?>? = WifiTrustWire.decodeVerdict(call(WifiTrustWire.OP_GUARD, null, PING_MS))
}
