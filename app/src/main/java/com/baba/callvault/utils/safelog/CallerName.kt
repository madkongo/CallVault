/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

/**
 * A VoIP caller's display name, as the recorder answers it (BabApps #484, design W3-G12B2 §1.2). It is data for the file
 * name and the library, never for a log: its text form is `CallerName(<hidden>)`, and no [Arg] factory accepts it
 * (SafeLogApiInventoryTest). Read [value] only where the name itself is needed.
 */
@JvmInline
value class CallerName(val value: String) {
    override fun toString(): String = "CallerName(<hidden>)"
}
