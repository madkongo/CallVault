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
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrustLines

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
        // TimedOut, Busy and Threw are logged by BoundedCall itself; an empty answer is said here (sf M7).
        if (r is BoundedResult.NoValue) said(op, TrustAnswer.NO_VALUE)
        return (r as? BoundedResult.Done)?.value
    }

    /** A reply that is not the op's shape: the recorder's own reason when it sent one ("busy", "threw", "op"), said once per op and reason. */
    private fun <T> decoded(op: String, raw: String?, decode: (String?) -> T?): T? {
        if (raw == null) return null
        return decode(raw) ?: run {
            said(op, TrustAnswer.of(WifiTrustWire.fields(raw)?.get("why") ?: WifiTrustWire.fields(raw)?.get("refused")))
            null
        }
    }

    private val saidOnce = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    internal fun forgetSaidForTest() = saidOnce.clear()

    private fun said(op: String, why: TrustAnswer) {
        // Each (op, reason) once per process: a dead op on an old recorder must not log at every tick.
        val name = TrustOpName.of(op) ?: return // every op this client sends is listed
        if (saidOnce.add("$op/$why")) SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(TrustLines.TW_RECORDER, Arg.code(name), Arg.code(why)))
    }

    fun snapshot(): TrustSnapshot? = decoded(WifiTrustWire.OP_SNAPSHOT, call(WifiTrustWire.OP_SNAPSHOT, null, PING_MS), WifiTrustWire::decodeSnapshot)

    fun identity(): TrustSnapshot? = decoded(WifiTrustWire.OP_IDENTITY, call(WifiTrustWire.OP_IDENTITY, null, PING_MS), WifiTrustWire::decodeSnapshot)

    fun allow(entries: List<TrustEntry>): TrustAllowReply? = decoded(
        WifiTrustWire.OP_ALLOW,
        call(WifiTrustWire.OP_ALLOW, entries.map { WifiTrustWire.entry(it) }.toTypedArray(), ALLOW_MS),
        WifiTrustWire::decodeAllow,
    )?.also { r -> r.refused?.let { said(WifiTrustWire.OP_ALLOW, TrustAnswer.of(it)) } }

    /** (proven, why); null when no answer. A "busy" answer is (null, "busy"), said once. */
    fun disableProven(): Pair<Boolean?, String?>? = verdict(WifiTrustWire.OP_DISABLE_PROVEN)

    fun guard(): Pair<Boolean?, String?>? = verdict(WifiTrustWire.OP_GUARD)

    private fun verdict(op: String): Pair<Boolean?, String?>? =
        decoded(op, call(op, null, PING_MS), WifiTrustWire::decodeVerdict)?.also { v -> if (v.first == null) said(op, TrustAnswer.of(v.second)) }
}

/** sf M7: why a recorder answer could not be used (always-on, a closed set: the recorder's free text never reaches a line). */
enum class TrustAnswer(override val logKey: String) : com.baba.callvault.utils.safelog.LogKeyed {
    NO_VALUE("no-value"), BUSY("busy"), THREW("threw"), UNKNOWN_OP("op-unknown"), UNDECODABLE("undecodable");

    companion object {
        fun of(why: String?): TrustAnswer = when (why) { "busy" -> BUSY; "threw" -> THREW; "op" -> UNKNOWN_OP; else -> UNDECODABLE }
    }
}

enum class TrustOpName(override val logKey: String) : com.baba.callvault.utils.safelog.LogKeyed {
    SNAPSHOT("snapshot"), IDENTITY("identity"), ALLOW("allow"), DISABLE_PROVEN("disable-proven"), GUARD("guard");

    companion object {
        fun of(op: String): TrustOpName? = when (op) {
            WifiTrustWire.OP_SNAPSHOT -> SNAPSHOT
            WifiTrustWire.OP_IDENTITY -> IDENTITY
            WifiTrustWire.OP_ALLOW -> ALLOW
            WifiTrustWire.OP_DISABLE_PROVEN -> DISABLE_PROVEN
            WifiTrustWire.OP_GUARD -> GUARD
            else -> null
        }
    }
}
