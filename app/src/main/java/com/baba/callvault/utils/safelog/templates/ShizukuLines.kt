/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class ShizukuLines(override val text: String) : LogTemplate {
    SZR_ALREADY_RUNNING("Shizuku restart already running: it runs once more when it ends (another adbd restart came in)"),
    SZR_LOOP_ENDED("Shizuku restart loop ended by an unexpected throw"),
    SZR_LOOP_ENDED_DROPPED("Shizuku restart loop ended by an unexpected throw; a queued restart request was dropped"),
    SZR_NOT_ANSWERING_NO_START("Shizuku restart: the server did not answer a ping in time; nothing started over it"),
    SZR_NOT_STARTED("Shizuku restart: nothing started, the origin of the running server is not proven"),
    SZR_SAMPLED("Shizuku origin read before the adbd restart"),
    SZR_DIR_CHANGED("Shizuku restart: the install dir of the manager changed since the origin was proven; nothing started"),
    SZR_NO_STARTER("Shizuku restart: no starter found inside the proven install dir"),
    SZR_ADBD_RESTARTED_ROOT("adbd was restarted deliberately; the Shizuku server runs as root, which an adbd restart does not stop (the check after it says what happened)"),
    SZR_ADBD_RESTARTED_SHELL("adbd was restarted deliberately, which stops a Shizuku server running as shell"),
    SZR_ADBD_RESTARTED_UID_UNKNOWN("adbd was restarted deliberately; the uid of the Shizuku server is unknown, so whether it stopped is not known (the check after it says what happened)"),
    SB_OWED_RESTORED("an earlier app process left a Shizuku recorder removal owed; the next stop or bind settles it and says how"),
    SB_OWED_NOT_SAVED("the owed Shizuku recorder removal could not be saved; a new app process will not know it"),
    SB_OWED_UNREADABLE("the saved Shizuku recorder removal debt could not be read; it is taken as not owed (a standalone start still removes a stray service)"),
    SB_OWED_NOT_SAVED_NO_CONTEXT("the owed Shizuku recorder removal changed before the app context was known; it is saved as soon as it is"),
    ;
    override val area get() = "SHIZUKU"
}
