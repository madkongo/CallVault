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

/**
 * Whether the call is on hold, asked of the recorder's shell (`call_state`, the telephony registry's precise call states of both
 * slots; a carrier call stays OFFHOOK to the app while held). A held call records exact zeros, which is not a lost capture
 * (BabApps #416), so the recording service samples this while a call runs. Blocking (a binder call): never on the main thread.
 */
object CallHoldProbe {

    private const val READ_CAP_MS = 3_000L

    /** True on hold, false when the call is in some other state, null when it could not be read. */
    fun isHeld(): Boolean? {
        val recorder = RecorderConnection.service?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) } ?: return null
        val outcome = BoundedCall.run("cv-call-hold-read", READ_CAP_MS) { recorder.diagnosticDump("call_state", null) }
        val text = (outcome as? BoundedResult.Done)?.value ?: return null
        return heldFrom(text)
    }

    /**
     * Held when any phone's foreground slot is HOLDING, or its background slot is HOLDING with no ACTIVE foreground (the OP9's held
     * call reads foreground 0, background 2). Foreground ACTIVE with a held background call is call waiting: the user is talking on
     * the other call, and its zeros are not a hold. False when every phone parsed and none matched; null when the text cannot be read.
     */
    fun heldFrom(text: String?): Boolean? {
        val phones = CallStateDump.parse(text) ?: return null
        return phones.any { it.fg == CallStateDump.HOLDING || (it.bg == CallStateDump.HOLDING && it.fg != CallStateDump.ACTIVE) }
    }
}
