/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.utils.safelog.templates.VoipLines

/** Why a held tap was withdrawn (its always-on line, G07-B r2d). A closed set; [template] holds the words. */
internal enum class TapDrop(val template: VoipLines) {
    CALL_ENDED(VoipLines.DET_DROP_CALL_ENDED),
    PHONE_CALL(VoipLines.DET_DROP_PHONE_CALL),
    NEW_CALL(VoipLines.DET_DROP_NEW_CALL),
}
