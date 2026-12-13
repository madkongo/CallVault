/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class ConditionLines(override val text: String) : LogTemplate {
    RUN_CONDITION_LOST("{}: run condition {} lost after {}s; the run stops"),
    RUN_CONDITION_UNMET_AT_START("{}: run condition {} not met at the start; nothing was started"),
    RUN_CONDITION_UNREAD("{}: run condition {} could not be read at the start (taken as met: {}); its events still decide"),
    RUN_CONDITION_POLLING("{}: the {} events could not be watched ({}); the run reads its conditions every 10 s instead"),
    RUN_CONDITION_REHOLD_TIMED_OUT("{}: the hold after run condition {} could not finish within {}s; the run retries on its back-off"),
    RUN_CONDITION_REHOLD_FAILED("{}: the hold after run condition {} failed ({}); the run retries on its back-off"),
    RUN_CONDITION_REHOLD_UNFINISHED("{}: the hold after run condition {} was queued, then a later step did not finish ({}); the hold stands"),
    RUN_CONDITION_UNREGISTER_FAILED("{}: the {} watch could not be removed ({}); it may stay until the app's process ends"),
    RUN_CONDITION_UNREGISTER_NOT_REGISTERED("{}: the {} watch was already removed when the run ended ({}); nothing stays"),
    ;
    override val area get() = "CONDITION"
}
