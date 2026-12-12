/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.OrphanLines as O

/**
 * Why the orphan-session check runs (BabApps #484 R3B): the closed set of every real caller, so the line's `[trigger]` is a code and not
 * a caller's free text. [word] prints the text each trigger has always printed (a template each, since a LogKeyed code cannot hold spaces), so the log keeps its bytes.
 */
enum class SettleTrigger(val word: O) {
    /** The app's own start ([CallVaultApplication]). */
    APP_START(O.TR_APP_START),

    /** A phone call ended (IDLE), after the short wait. */
    PHONE_CALL_ENDED(O.TR_PHONE_CALL_ENDED),

    /** The WorkManager safety net queued at a phone call's end. */
    CALL_END_CHECK(O.TR_CALL_END_CHECK),

    /** The cut-off rescue worker's own run. */
    RESCUE_CHECK(O.TR_RESCUE_CHECK),
    APP_CALL_START(O.TR_APP_CALL_START),
    APP_CALL_ENDED(O.TR_APP_CALL_ENDED),

    /** A phone call's recording is about to start, per start path ([AudioRecordingEngine.admitStart]); the second set after the wait for the app-call owner. */
    CALL_START_APP_CALL_MIX(O.TR_CALL_START_APP_CALL_MIX),
    CALL_START_DAEMON(O.TR_CALL_START_DAEMON),
    CALL_START_HANDOFF(O.TR_CALL_START_HANDOFF),
    CALL_START_APP_CALL_MIX_AFTER_WAITING(O.TR_CALL_START_APP_CALL_MIX_AFTER_WAITING),
    CALL_START_DAEMON_AFTER_WAITING(O.TR_CALL_START_DAEMON_AFTER_WAITING),
    CALL_START_HANDOFF_AFTER_WAITING(O.TR_CALL_START_HANDOFF_AFTER_WAITING),
    ;

    /** The trigger as the lines print it: `[phone call ended]`. */
    fun arg(): Arg = Arg.line(SafeLine.of(word))

    override fun toString(): String = word.text
}
