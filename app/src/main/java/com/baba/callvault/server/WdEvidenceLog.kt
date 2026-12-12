/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.AppLogger

/** The one always-on line of [WdEvidenceProbe], kept out of that file so its wire-field names are not scanned as log keys (KnownLogKeysTest). */
internal object WdEvidenceLog {
    fun displaysIncomplete() = AppLogger.i("CV:WdEvidence", "dumpsys window displays lacks a focus field; read the full dump once")
}
