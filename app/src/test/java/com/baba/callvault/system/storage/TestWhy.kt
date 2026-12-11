/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RescueLines

/** Test-only: the typed "why" a waiting recording was made, where the tests once passed a sentence (BabApps #484 F-end). */
internal object TestWhy {
    val NOT_USABLE: SafeLine = SafeLine.of(RescueLines.WAITING_WHY_NOT_USABLE)
    val NO_FOLDER: SafeLine = SafeLine.of(RescueLines.WAITING_WHY_FOLDER_PROBLEM)
}
