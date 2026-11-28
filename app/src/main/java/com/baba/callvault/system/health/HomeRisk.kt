/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.system.health

import android.content.Context

/**
 * What Home does about risk on every refresh (G12-A3): ONE tri-state reading serves the card and the notice's Home check, so the
 * two cannot disagree (review H2, M8). HomeViewModel.refresh calls only this; a source-text test holds it to that.
 */
object HomeRisk {
    fun refresh(context: Context): RecordingRiskReasons.CardRisk {
        val reading = RecordingRiskReasons.readRaw(context)
        val card = RecordingRiskReasons.forCard(reading, RecordingRiskNotice.postedSet(context))
        RecordingRiskNotice.evaluate(context, RecordingRiskNotice.Trigger.HOME, reading = reading)
        return card
    }
}
