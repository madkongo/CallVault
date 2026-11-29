/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import com.baba.callvault.utils.safelog.SafeLine

/**
 * The phone-call rules' answer for one call (G03 design note §3.1, §3.4).
 *
 * @param record auto-record this call.
 * @param ruleSkip the rule that kept a call from auto-recording while its direction's auto-record is on (null when
 *   it records, or when auto-record is simply off for that direction).
 * @param lines always-on lines explaining a doubt or a rule that could not apply; no numbers or names.
 */
internal data class AutoRecord(val record: Boolean, val ruleSkip: String? = null, val lines: List<SafeLine> = emptyList()) {
    companion object {
        const val RULE_ANONYMOUS = "ignore-anonymous"
        const val RULE_CROSS_COUNTRY = "ignore-cross-country"
        const val RULE_CONTACTS = "ignore-contacts"
        const val RULE_RECORD_ONLY = "record-only-selected"
    }
}
