/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

/**
 * When the recording service may leave the foreground (review C110, re-review): only with no recording in progress AND no late
 * handoff finish pending. A second call that starts during a "Saving..." wait and ends first must not take the service down
 * under the first file's encoder.
 */
object ServiceForegroundPolicy {
    fun mayLeaveForeground(isStandby: Boolean, lateFinishesPending: Int): Boolean = isStandby && lateFinishesPending <= 0
}
