/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import androidx.annotation.StringRes
import com.baba.callvault.R
import com.baba.callvault.data.recordings.ForgottenMatcher
import com.baba.callvault.data.recordings.ForgottenRecordings.AttachResult

/** What the "this may be your renamed recording" card shows: the offer, and why the last Attach was refused. */
internal data class AttachCardState(
    val offer: ForgottenMatcher.Match? = null,
    @StringRes val refusalText: Int? = null,
)

/** The card's decisions as pure functions, so the refused case is tested and not only drawn (N2-065, BabApps #431). */
internal object AttachCardModel {

    fun found(offer: ForgottenMatcher.Match?) = AttachCardState(offer = offer)

    /** The card leaves only when the attach happened. A refusal keeps it and says one line of what to do. */
    fun afterAttach(state: AttachCardState, result: AttachResult): AttachCardState =
        if (result == AttachResult.ATTACHED) AttachCardState() else state.copy(refusalText = refusalText(result))

    @StringRes
    fun refusalText(result: AttachResult): Int? = when (result) {
        AttachResult.ATTACHED -> null
        AttachResult.REFUSED_TRANSCRIBING -> R.string.attach_refused_transcribing
        AttachResult.REFUSED_RECORD_GONE -> R.string.attach_refused_record_gone
        AttachResult.REFUSED_HAS_DATA -> R.string.attach_refused_has_data
    }
}
