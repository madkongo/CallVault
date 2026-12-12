/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.data.recordings.CallOrigin
import com.baba.callvault.ui.common.CvCard
import com.baba.callvault.ui.viewmodels.AppFilterOption

/** One entry of the Home app filter's menu: [key] is the [CallOrigin.key] it selects, or null for "All". */
internal data class AppFilterChoice(val key: String?, val label: String)

/** The menu entries and the chip's current value label ([valueLabel]), for the origins present in the library (#428 part 4, G11 §3.4). */
internal data class AppFilterChoices(val options: List<AppFilterChoice>, val valueLabel: String)

/**
 * The app filter's menu: "All", then each origin present with its count, most recordings first. An origin that is the current filter
 * but not in the list (the first build has not landed yet) still names itself, so the chip never reads "All" while a filter is on.
 */
@Composable
internal fun appFilterChoices(options: List<AppFilterOption>, selected: String?): AppFilterChoices {
    val all = stringResource(R.string.home_filter_source_all)
    val phone = stringResource(R.string.home_call_origin_phone)
    val other = stringResource(R.string.home_filter_app_other)
    val imported = stringResource(R.string.home_row_imported)
    fun nameOf(option: AppFilterOption) = when (val origin = option.origin) {
        is CallOrigin.App -> origin.label
        CallOrigin.Phone -> phone
        CallOrigin.UnnamedApp -> other
        CallOrigin.Imported -> imported
    }
    val choices = listOf(AppFilterChoice(null, all)) + options.map { AppFilterChoice(it.key, "${nameOf(it)} (${it.count})") }
    val valueLabel = if (selected == null) all else options.firstOrNull { it.key == selected }?.let { nameOf(it) } ?: selected
    return AppFilterChoices(choices, valueLabel)
}

/** The empty card while the catalog is still being seeded: the recordings are being found, so "no recordings yet" would be wrong (G16-B, G11 §3.1). */
@Composable
internal fun FindingRecordingsCard() {
    CvCard(contentPadding = PaddingValues(vertical = 28.dp, horizontal = 24.dp)) {
        Text(
            stringResource(R.string.home_finding_recordings),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
