/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class EchoStartLines(override val text: String) : LogTemplate {
    OPENING_NONE("opening: none (no late copy settled)"),
    OPENING_OFF("opening: off reason={}"),
    OPENING_READY("opening: ready id={} rule={} delayMs={} swapFrames={} codec={} bitRate={} channels={}"),
    OPENING_LATE("opening: late id={} delayMs={} atMs={}"),
    OPENING_DROPPED("opening: dropped unread after 60 s"),
    FIX_STARTED("echo start: started rule={} delayMs={}"),
    FIX_OPENING("echo start: opening stretches={} tried={} heard={} delays={} minMs={} maxMs={}"),
    FIX_DONE("echo start: fixed rule={} delayMs={} delays={} minMs={} maxMs={} swapFrames={} copy={} took={}ms"),
    FIX_BY_FRAME("echo start: not copied page by page, reason={}; frame by frame instead"),
    FIX_KEPT("echo start: kept as recorded, reason={}"),
    FIX_KEPT_ERROR("echo start: kept as recorded, reason={} ({})"),
    FIX_NOT_MARKED("echo start: the recording's note could not be marked complete; going on"),
    FOLDER_REMOVED("echo start: removed {} leftover folder"),
    ;
    override val area get() = "ECHO_START"
}
