/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

/**
 * The order of a late handoff finish (review C110, fix round 2): wait for the encoder and publish, run the after-call steps on
 * the result, and only then let the service stop itself. A failure in either of the first two never skips the next, and the
 * service is always ended, so it can neither be stopped under a still-writing encoder nor be left up for ever.
 */
object LateFinishSteps {
    fun run(complete: () -> Unit, afterRelease: () -> Unit, endService: () -> Unit) {
        try {
            runCatching(complete).onFailure { com.baba.callvault.utils.AppLogger.e("CV:LateFinish", "finishing the late handoff file failed", it) }
            runCatching(afterRelease).onFailure { com.baba.callvault.utils.AppLogger.e("CV:LateFinish", "the after-call steps failed", it) }
        } finally {
            endService()
        }
    }
}
