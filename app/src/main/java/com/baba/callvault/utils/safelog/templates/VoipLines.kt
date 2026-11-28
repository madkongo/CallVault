/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class VoipLines(override val text: String) : LogTemplate {
    RING_APPROVED("ring listener: approved"),
    RING_REMOVED("ring listener: removed"),
    RING_FAILED_STILL_APPROVED("ring listener: FAILED (the system still reports approved)"),
    RING_FAILED_STILL_NOT_APPROVED("ring listener: FAILED (the system still reports not approved)"),
    RING_APPROVED_BY_USER("ring listener: approved by the user, left as it is"),
    ;
    override val area get() = "VOIP"
}
