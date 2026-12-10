/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callwatch

import android.content.Context
import com.baba.callvault.data.AppPreferences

/** The beta switch's writes (design 2026-12-10 §5.17, §5.18). Off the main thread for every binder step. */
object CallWatchSettings {
    /**
     * On: saved, then the held recorder is armed. Off (§5.18): saved first (so no new arm starts), then the recorder is disarmed by
     * `switch_off`, after the ENDED watch recordings are adopted (a live one is left to end and is adopted at the next start, when the
     * switch is on again; the disarm itself stops it by its own id). Binder work runs off the main thread.
     */
    fun set(context: Context, on: Boolean) {
        val app = context.applicationContext
        AppPreferences(app).setCallWatchEnabled(on)
        if (on) CallWatchPolicyWatch.install(app) // review C1; with the switch off the listener does nothing (it checks the switch first)
        val svc = com.baba.callvault.server.RecorderConnection.service ?: return
        Thread({
            if (on) CallWatchArming.arm(app, svc, CallWatchArming.Trigger.SWITCH_ON) else {
                CallWatchAdoption.run(app, svc, CallWatchArming.levelGate(svc))
                CallWatchArming.disarm(app, svc, CallWatchArming.DisarmWhy.SWITCH_OFF)
            }
        }, "cv-callwatch-switch").start()
    }
}
