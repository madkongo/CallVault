/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.safelog.SafeLine

/** BabApps #484 SJ2 r2: `forceClear` and `retireShizukuService` take a closed reason, never text; tests that only reset the connection pass this one. */
object TestDropReason {
    val R: SafeLine get() = DropReasons.userStopped()
}
