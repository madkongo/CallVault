/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.data.DataRestore
import com.baba.callvault.data.SchemaGuard
import com.baba.callvault.ui.common.NewerDataGate

/**
 * The restore path's card (G17-C r2): data put aside earlier that this build can read, one "Bring back the data put aside on <date>"
 * per set, with what that set holds. When a set was put aside because Android reported it damaged, the card says so first (r2 M1:
 * never a silent new empty library). Bringing one back first puts the library in use aside (the confirm says so), so nothing is
 * deleted. The confirm is pinned to the set it was opened for (Q9). "Not now" hides the offer until the next app version.
 */
@Composable
fun AsideOfferScreen(
    state: NewerDataGate.State.Offer,
    isBusy: Boolean,
    isPreparingReport: Boolean,
    onBringBack: (DataRestore.Offer) -> Unit,
    onNotNow: () -> Unit,
    onSendReport: () -> Unit,
) {
    val context = LocalContext.current
    var confirmingBase by rememberSaveable { mutableStateOf<String?>(null) }
    val dateOf: (DataRestore.Offer) -> String = { offer ->
        offer.stampMs?.let { DateUtils.formatDateTime(context, it, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME) } ?: offer.base
    }
    Surface(modifier = Modifier.fillMaxSize().testTag("aside_offer_card"), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(if (state.corrupt) R.string.aside_corrupt_title else R.string.aside_offer_title), style = MaterialTheme.typography.headlineSmall)
            if (state.corrupt) Text(stringResource(R.string.aside_corrupt_body), style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(R.string.aside_offer_body), style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(8.dp))
            state.offers.forEach { offer ->
                Button(onClick = { confirmingBase = offer.base }, enabled = !isBusy, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.aside_bring_back, dateOf(offer)))
                }
                Text(
                    stringResource(if (offer.db == SchemaGuard.Db.RECORDINGS) R.string.aside_part_recordings else R.string.aside_part_transcripts),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            OutlinedButton(onClick = onSendReport, enabled = !isPreparingReport, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(if (isPreparingReport) R.string.setup_report_preparing else R.string.newer_data_report))
            }
            TextButton(onClick = onNotNow, enabled = !isBusy, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(if (state.corrupt) R.string.general_continue else R.string.support_not_now))
            }
        }
    }
    val pinned = state.offers.firstOrNull { it.base == confirmingBase }
    if (pinned != null) {
        AlertDialog(
            onDismissRequest = { confirmingBase = null },
            text = { Text(stringResource(R.string.aside_restore_confirm_body, dateOf(pinned))) },
            confirmButton = {
                TextButton(onClick = {
                    confirmingBase = null
                    onBringBack(pinned)
                }) { Text(stringResource(R.string.aside_restore_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmingBase = null }) { Text(stringResource(R.string.general_cancel)) }
            },
        )
    }
}
