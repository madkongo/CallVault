/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import com.baba.callvault.data.search.NumberSearch
import com.baba.callvault.utils.HomeRegion
import com.google.i18n.phonenumbers.PhoneNumberUtil
import kotlinx.coroutines.runBlocking

/** G11-B: what the old `HomeUiState` getters answered, through the real [HomeListing.build] (the state's own getters are gone, N2-126). */
internal fun listingOf(
    state: HomeViewModel.HomeUiState,
    region: HomeRegion = HomeRegion(null, HomeRegion.Source.NONE),
    seeding: Boolean = false,
): HomeListing = runBlocking {
    val inputs = ListingInputs.of(state, seeding, region)
    HomeListing.build(inputs, RecordingKeys.build(state.recordings), NumberSearch.contextFor(PhoneNumberUtil.getInstance(), region))
}
