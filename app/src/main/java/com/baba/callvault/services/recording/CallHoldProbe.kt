/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines

/**
 * Whether the call is on hold, asked of the recorder's shell (`call_state`, the telephony registry's precise call states of both
 * slots; a carrier call stays OFFHOOK to the app while held). A held call records exact zeros, which is not a lost capture
 * (BabApps #416), so the recording service samples this while a call runs. Blocking (a binder call): never on the main thread.
 */
object CallHoldProbe {

    private const val READ_CAP_MS = 3_000L

    /**
     * True on hold, false when the call is in some other state, null when it could not be read. [onRaw] is told the text the
     * recorder returned (null when it returned nothing), so the caller can log the real format once (BabApps #432).
     */
    fun isHeld(onRaw: (String?) -> Unit = {}): Boolean? {
        val recorder = RecorderConnection.service?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) } ?: return null
        val outcome = BoundedCall.run(BoundedName.CALL_HOLD_READ, READ_CAP_MS) { recorder.diagnosticDump("call_state", null) }
        val text = (outcome as? BoundedResult.Done)?.value
        runCatching { onRaw(text) }
        return heldFrom(text)
    }

    private const val RAW_SNIPPET_CHARS = 240

    /**
     * What the recorder's call-state answer holds, as a typed line for the always-on log: each phone's foreground, background and
     * ringing state, "unreadable" for none, or the length of an answer the parser cannot read. Our recorder's text is parsed, never skeletoned.
     */
    fun describeRawLine(text: String?): SafeLine {
        if (text.isNullOrBlank()) return SafeLine.of(CallLines.CALL_HOLD_RAW_UNREADABLE)
        val phones = CallStateDump.parse(text) ?: return SafeLine.of(CallLines.CALL_HOLD_RAW_UNPARSED, Arg.count(text.length))
        val rows = phones.map { Arg.line(SafeLine.of(CallLines.CALL_HOLD_RAW_PHONE, Arg.status(it.fg), Arg.status(it.bg), Arg.status(it.ringing))) }
        return SafeLine.of(CallLines.CALL_HOLD_RAW_PHONES, Arg.count(phones.size), Arg.list(rows, ListSep.BAR))
    }

    /** [describeRawLine] preceded by what it was read for: the line the guard writes while a channel is zero. */
    fun zeroRunReadLine(text: String?): SafeLine = SafeLine.of(CallLines.CALL_HOLD_ZERO_RUN_READ, Arg.line(describeRawLine(text)))

    /** The raw call-state text as one short line for the always-on log, so a report holds the real format; "unreadable" for none. */
    @LegacyAlwaysOnLine
    fun describeRaw(text: String?): String =
        text?.replace(Regex("\\s+"), " ")?.trim()?.take(RAW_SNIPPET_CHARS)?.ifEmpty { null } ?: "unreadable"

    /**
     * Held when any phone's foreground slot is HOLDING, or its background slot is HOLDING with no ACTIVE foreground (the OP9's held
     * call reads foreground 0, background 2). Foreground ACTIVE with a held background call is call waiting: the user is talking on
     * the other call, and its zeros are not a hold. False when every phone parsed and none matched; null when the text cannot be read or a held call and an active call are on different SIMs.
     */
    fun heldFrom(text: String?): Boolean? {
        val phones = CallStateDump.parse(text) ?: return null
        fun held(p: CallStateDump.PhoneCallState) = p.fg == CallStateDump.HOLDING || (p.bg == CallStateDump.HOLDING && p.fg != CallStateDump.ACTIVE)
        val heldIndexes = phones.indices.filter { held(phones[it]) }
        if (heldIndexes.isEmpty()) return false
        // A call held on one SIM while another SIM has an active call: the dump does not say which of the two is the call being
        // recorded (it carries no slot), so the answer is unknown, never a guess either way.
        val otherActive = phones.indices.any { i -> i !in heldIndexes && phones[i].fg == CallStateDump.ACTIVE }
        return if (otherActive) null else true
    }
}
