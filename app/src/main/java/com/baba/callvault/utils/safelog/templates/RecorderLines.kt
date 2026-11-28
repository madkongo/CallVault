/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class RecorderLines(override val text: String) : LogTemplate {
    UNTRUSTED_TEXT("{}"),
    VOIP_START_FAILED("{}"),
    RECORDER_TEXT_UNTRUSTED("the recorder's text is kept as skeletons: its APK did not match this install or could not be read"),
    ;
    override val area get() = "RECORDER"
}
