/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class CallEndLines(override val text: String) : LogTemplate {
    CALL_LINE("call: {}"),
    PROBE_START("end-of-call duration probe start ({}): {}"),
    PROBE_END("end-of-call duration probe end ({}): {} elapsed={}ms result={}ms"),
    ;
    override val area get() = "CALL_END"
}
