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
import androidx.compose.runtime.LaunchedEffect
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
import com.baba.callvault.data.RestoreRestart
import com.baba.callvault.data.SchemaGuard
import com.baba.callvault.ui.common.NewerDataGate
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * The restore path's card (G17-C r2): data put aside earlier that this build can read, one "Bring back the data put aside on <date>"
 * per set, with what that set holds. When a set was put aside because Android reported it damaged, the card says so first (r2 M1:
 * never a silent new empty library). Bringing one back first puts the library in use aside (the confirm says so), so nothing is
 * deleted. The confirm is pinned to the set it was opened for (Q9). "Not now" hides the offer until the next app version.
 *
 * r3: when a restore waits for the next start ([NewerDataGate.State.Offer.staged]), the card says so and offers "Restart CallVault
 * now", enabled only while [RestoreRestart] reads the phone idle (read again every [READINESS_REFRESH_MS] while the card shows),
 * and otherwise says why it waits. Without the tap the restore still comes at the next start.
 */
@Composable
fun AsideOfferScreen(
    state: NewerDataGate.State.Offer,
    isBusy: Boolean,
    isPreparingReport: Boolean,
    onBringBack: (DataRestore.Offer) -> Unit,
    onNotNow: () -> Unit,
    onSendReport: () -> Unit,
    readReadiness: suspend () -> RestoreRestart.Readiness = { RestoreRestart.Readiness.Waiting(RestoreRestart.Wait.CANT_CHECK) },
    onRestart: () -> Unit = {},
) {
    val context = LocalContext.current
    // Saveable, as a dialog file keeps its state across a recreation (G-5): "READY", a Wait name, or null before the first read.
    var readinessWord by rememberSaveable { mutableStateOf<String?>(null) }
    val readiness: RestoreRestart.Readiness? = readinessWord?.let { word ->
        if (word == READY_WORD) RestoreRestart.Readiness.Ready
        else RestoreRestart.Wait.entries.firstOrNull { it.name == word }?.let { RestoreRestart.Readiness.Waiting(it) }
    }
    if (state.staged.isNotEmpty()) {
        LaunchedEffect(state.staged) {
            while (isActive) {
                readinessWord = when (val read = readReadiness()) {
                    RestoreRestart.Readiness.Ready -> READY_WORD
                    is RestoreRestart.Readiness.Waiting -> read.why.name
                }
                delay(READINESS_REFRESH_MS)
            }
        }
    }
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
            if (state.staged.isNotEmpty()) {
                Text(stringResource(R.string.aside_restore_later), style = MaterialTheme.typography.bodyLarge)
                Text(stringResource(R.string.aside_restart_body), style = MaterialTheme.typography.bodyMedium)
                val ready = readiness == RestoreRestart.Readiness.Ready
                Button(onClick = onRestart, enabled = ready && !isBusy, modifier = Modifier.fillMaxWidth().testTag("aside_restart_now")) {
                    Text(stringResource(R.string.aside_restart_now))
                }
                (readiness as? RestoreRestart.Readiness.Waiting)?.let { waiting ->
                    restartWaitText(waiting.why)?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall) }
                }
            }
            state.offers.filter { it.db !in state.staged }.forEach { offer ->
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
    val pinned = state.offers.firstOrNull { it.base == confirmingBase && it.db !in state.staged }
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

/** How often the card reads the restart's readiness again while a restore is staged (in-process reads and one bounded query). */
internal const val READINESS_REFRESH_MS = 2_000L

private const val READY_WORD = "READY"

/** The words for why "Restart now" waits; null when there is nothing to say (nothing staged any more: the card reads the gate again). */
internal fun restartWaitText(why: RestoreRestart.Wait): Int? = when (why) {
    RestoreRestart.Wait.CALL -> R.string.aside_restart_wait_call
    RestoreRestart.Wait.RECORDING -> R.string.aside_restart_wait_recording
    RestoreRestart.Wait.CANT_CHECK -> R.string.aside_restart_wait_unknown
    RestoreRestart.Wait.NOT_SCHEDULED -> R.string.aside_restart_failed
    RestoreRestart.Wait.NOTHING_STAGED -> null
}
