/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class CallWatchLines(override val text: String) : LogTemplate {
    CW_ARM("CW_ARM answer={} spares={} trigger={}"),
    CW_ARM_FAILED("CW_ARM failed={}"),
    CW_DISARM("CW_DISARM why={} answer={}"),
    CW_ADOPT("CW_ADOPT result={} why={} dir={} from={}"),
    CW_ADOPT_FAILED("CW_ADOPT failed={}"),
    CW_ADOPT_REFUSED("CW_ADOPT refused={}"),
    CW_ADOPT_UNREADABLE("CW_ADOPT facts=unreadable from={}"),
    CW_ADOPT_GONE("CW_ADOPT gone=1 confirm={}"),
    CW_ADOPT_UNCONFIRMED("CW_ADOPT confirm={}"),
    CW_DELETE_FAILED("CW_DELETE left={} from={}"),
    CW_HELD("CW_HELD n={}"),
    CW_TRIM("CW_TRIM result={}"),
    CW_TRIM_FAILED("CW_TRIM failed={}"),
    CW_JOURNAL_FAILED("CW_JOURNAL carry_failed={}"),
    CW_JOURNAL_PREAMBLE_FAILED("CW_JOURNAL preamble_failed={}"),
    CW_RESCUE_LATER("CW_RESCUE later_ms={}"),
    ;
    override val area get() = "CALLWATCH"
}
