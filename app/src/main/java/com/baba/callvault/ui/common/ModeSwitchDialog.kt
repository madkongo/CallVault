/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.baba.callvault.R
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.server.AfterFailureChoice
import com.baba.callvault.server.ModeSwitchResult
import com.baba.callvault.server.ModeSwitchRunner
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.SwitchOutcome
import com.baba.callvault.server.SwitchState
import com.baba.callvault.ui.theme.LocalCvBrand
import kotlinx.coroutines.delay

/**
 * The one place a screen shows the mode switch (W3-G05 §2.1, N2-039): it reads [ModeSwitchRunner.state], which belongs to the
 * process, so a rotation or leaving the screen neither drops the dialog nor starts a second switch. [onSettled] runs once when a
 * switch the user saw ends (Finished or a question), so the screen re-reads the mode.
 */
/** One dialog for the one switch, whichever switch screens are composed (r2, general L2). */
private val dialogOwner = ModeSwitchDialogOwner()

@Composable
fun ModeSwitchHost(onSettled: () -> Unit = {}) {
    val context = LocalContext.current
    val state by ModeSwitchRunner.state.collectAsStateWithLifecycle()
    val token = remember { Any() }
    DisposableEffect(token) {
        dialogOwner.claim(token)
        onDispose { dialogOwner.release(token) }
    }
    val shown = state ?: return
    if (!dialogOwner.owns(token)) return
    LaunchedEffect(shown) { if (shown !is SwitchState.Running) onSettled() }
    ModeSwitchDialog(
        state = shown,
        onAcknowledge = { ModeSwitchRunner.acknowledge(it); onSettled() },
        onAnswerNotPaired = { id, proceed -> ModeSwitchRunner.answerNotPaired(context, id, proceed); onSettled() },
        onAnswerAfterFailure = { id, choice -> ModeSwitchRunner.answerAfterFailure(context, id, choice); onSettled() },
    )
}

/**
 * Shown while a privileged-mode switch is actually happening, and until it is known to have worked.
 *
 * Switching used to be silent — the toggle flipped and background work stopped one backend and started
 * another with nothing on screen to say whether it had succeeded. On a phone where both backends ended
 * up alive at once, that silence hid the problem for hours.
 *
 * So: **no dismiss while working** (no back, no outside tap, no button), because leaving mid-switch is
 * how you end up with neither backend running. Past the switch's lease (§15.2, display only) it says the switch is taking too
 * long and may be hidden; the switch itself goes on and its answer replaces this.
 */
@Composable
fun ModeSwitchDialog(
    state: SwitchState,
    onAcknowledge: (Long) -> Unit,
    onAnswerNotPaired: (Long, Boolean) -> Unit,
    onAnswerAfterFailure: (Long, AfterFailureChoice) -> Unit,
) {
    when (state) {
        is SwitchState.Running -> RunningDialog(state)
        is SwitchState.AskingNotPaired -> AlertDialog(
            onDismissRequest = { onAnswerNotPaired(state.id, false) },
            title = { Text(stringResource(R.string.mode_switch_not_paired_title)) },
            text = { Text(stringResource(R.string.mode_switch_not_paired_text), style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                TextButton(onClick = { onAnswerNotPaired(state.id, true) }) { Text(stringResource(R.string.mode_switch_not_paired_go)) }
            },
            dismissButton = {
                TextButton(onClick = { onAnswerNotPaired(state.id, false) }) { Text(stringResource(R.string.mode_switch_not_paired_stay)) }
            },
        )
        is SwitchState.AskingAfterFailure -> AfterFailureDialog(state, onAnswerAfterFailure)
        is SwitchState.Finished -> FinishedDialog(state, onAcknowledge)
    }
}

/** How often the overdue check looks again while no lease is set (between the transaction's end and its answer). */
private const val LEASE_RECHECK_MS = 1_000L

@Composable
private fun RunningDialog(state: SwitchState.Running) {
    var overdue by rememberSaveable(state.id) { mutableStateOf(false) }
    var hidden by rememberSaveable(state.id) { mutableStateOf(false) }
    // Follows the lease as each phase renews it (§16.2): overdue only once the CURRENT lease has passed. UI only, no app timer.
    LaunchedEffect(state.id) {
        while (true) {
            val end = ModeSwitchRunner.leaseEndsAt
            val now = SystemClock.elapsedRealtime()
            // Clears again when a later step renews the lease (r2, L5); the loop ends with the composable.
            overdue = end in 1..now
            delay(if (end > now) end - now else LEASE_RECHECK_MS)
        }
    }
    if (hidden) return
    AlertDialog(
        onDismissRequest = { if (overdue) hidden = true },
        icon = { CircularProgressIndicator(Modifier.size(24.dp)) },
        title = { Text(stringResource(if (state.target.needsShizuku) R.string.mode_switch_to_shizuku else R.string.mode_switch_to_standalone)) },
        text = {
            Text(
                stringResource(if (overdue) R.string.mode_switch_timed_out else R.string.mode_switch_working),
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            if (overdue) TextButton(onClick = { hidden = true }) { Text(stringResource(R.string.general_ok)) }
        },
    )
}

@Composable
private fun FinishedDialog(state: SwitchState.Finished, onAcknowledge: (Long) -> Unit) {
    val outcome = state.outcome
    val ready = outcome.result.isReady
    AlertDialog(
        onDismissRequest = { onAcknowledge(state.id) },
        title = {
            TitleRow(
                stringResource(
                    when {
                        // Named, not generic. "Ready to record" alone does not say WHICH recorder is
                        // now serving the phone, which is the entire question the switch just answered.
                        ready && state.target.needsShizuku -> R.string.mode_switch_done_shizuku
                        ready -> R.string.mode_switch_done_standalone
                        else -> R.string.mode_switch_problem_title
                    }
                ),
                ok = ready,
            )
        },
        text = { Body(finishedText(state.target, outcome), outcome.listenerLeftOpen) },
        confirmButton = { TextButton(onClick = { onAcknowledge(state.id) }) { Text(stringResource(R.string.general_ok)) } },
    )
}

@Composable
private fun finishedText(target: PrivilegedMode, outcome: SwitchOutcome): String {
    val cause = outcome.cause?.let { stringResource(it.textRes) }.orEmpty()
    return when {
        // The success line names the backend too, so the modal reads as a statement about this phone.
        outcome.result.isReady && target.needsShizuku -> stringResource(R.string.mode_switch_ready_shizuku)
        outcome.result.isReady -> stringResource(R.string.mode_switch_ready_standalone)
        outcome.result == ModeSwitchResult.TargetDown && target.needsShizuku ->
            stringResource(R.string.mode_switch_down_by_choice_shizuku, cause)
        outcome.result == ModeSwitchResult.TargetDown -> stringResource(R.string.mode_switch_down_by_choice_builtin, cause)
        else -> stringResource(outcome.result.messageRes)
    }
}

@Composable
private fun AfterFailureDialog(state: SwitchState.AskingAfterFailure, onAnswer: (Long, AfterFailureChoice) -> Unit) {
    val cause = stringResource(state.cause.textRes)
    val text = when {
        !state.sourceUp -> stringResource(R.string.mode_switch_restored_both_down, cause)
        // R3-L1: an unanswered app-call setup is not "the recorder did not start".
        state.cause.code == RecorderBackend.VOIP_NO_ANSWER -> stringResource(R.string.mode_switch_restored_voip)
        state.target.needsShizuku -> stringResource(R.string.mode_switch_restored_shizuku_failed, cause)
        else -> stringResource(R.string.mode_switch_restored_builtin_failed, cause)
    }
    AlertDialog(
        // Back, outside tap and leaving the screen keep the restored mode (§14.2).
        onDismissRequest = { onAnswer(state.id, AfterFailureChoice.KEEP) },
        title = {
            TitleRow(
                stringResource(
                    when {
                        !state.sourceUp -> R.string.mode_switch_problem_title
                        state.source.needsShizuku -> R.string.mode_switch_done_shizuku
                        else -> R.string.mode_switch_done_standalone
                    }
                ),
                ok = state.sourceUp,
            )
        },
        text = { Body(text, listenerLeftOpen = false) },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton(onClick = { onAnswer(state.id, AfterFailureChoice.TRY_AGAIN) }) { Text(stringResource(R.string.mode_switch_try_again)) }
                TextButton(onClick = { onAnswer(state.id, AfterFailureChoice.USE_ANYWAY) }) {
                    Text(stringResource(if (state.target.needsShizuku) R.string.mode_switch_use_shizuku_anyway else R.string.mode_switch_use_builtin_anyway))
                }
                TextButton(onClick = { onAnswer(state.id, AfterFailureChoice.KEEP) }) {
                    Text(stringResource(if (state.source.needsShizuku) R.string.mode_switch_keep_shizuku else R.string.mode_switch_keep_builtin))
                }
            }
        },
    )
}

@Composable
private fun TitleRow(title: String, ok: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, modifier = Modifier.weight(1f, fill = false))
        Spacer(Modifier.width(6.dp))
        // Tinted explicitly. Left to the M3 default this comes out coral, so a "ready"
        // dialog announced success in the colour the app uses for failure.
        Icon(
            imageVector = if (ok) Icons.Filled.CheckCircle else Icons.Filled.WarningAmber,
            contentDescription = null,
            tint = if (ok) LocalCvBrand.current.success else LocalCvBrand.current.warning,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun Body(text: String, listenerLeftOpen: Boolean) {
    Column {
        Text(text, style = MaterialTheme.typography.bodyMedium)
        // N2-071 (§3.5): under any Shizuku result, only when our listener was read open.
        if (listenerLeftOpen) {
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.mode_switch_listener_left_open), style = MaterialTheme.typography.bodyMedium)
        }
    }
}
