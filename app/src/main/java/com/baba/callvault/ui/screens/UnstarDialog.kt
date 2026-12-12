/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import android.content.BroadcastReceiver
import android.os.SystemClock
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.Composable
import androidx.core.content.ContextCompat
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.baba.callvault.R
import com.baba.callvault.system.storage.UnstarGuard
import com.baba.callvault.system.storage.UnstarRisk
import com.baba.callvault.system.storage.UnstarWording
import com.baba.callvault.system.storage.UnstarWhen
import com.baba.callvault.ui.common.BidiText
import com.baba.callvault.ui.common.RecordingWhen
import java.util.Date

/**
 * Asked when removing a star would let a clean-up in the coming week delete the recording (BabApps #426). "Keep starred" is
 * the default and the way out (also back / tap outside): it changes nothing.
 */
@Composable
fun UnstarDialog(ask: UnstarGuard.Ask, onKeep: () -> Unit, onUnstar: () -> Unit) {
    val context = LocalContext.current
    // The day ("today" / "tomorrow") and the locale's own time both come from the scheduler's next-run instant (O1,
    // BabApps #441). The time is isolated so a Latin "AM/PM" or digits keep their order inside an Arabic or Persian sentence.
    // Row 54 (#528): the clock is a state, read again when the local date changes (midnight, or a date / zone change) while the dialog is open.
    var nowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    DateChangeTick(nowMillis) { nowMillis = System.currentTimeMillis() }
    val next = UnstarWhen.of(ask.nextSweepAtMillis, ask.hour, ask.minute, nowMillis)
    val clock = BidiText.isolate(android.text.format.DateFormat.getTimeFormat(context).format(Date(next.atMillis)))
    val time = stringResource(
        when (next.day) {
            UnstarWhen.Day.TODAY -> R.string.unstar_when_today
            UnstarWhen.Day.TOMORROW -> R.string.unstar_when_tomorrow
        },
        clock,
    )
    val resources = context.resources
    // The parts come from settings (UnstarWording). Counts use plurals, joiners are per-locale patterns.
    val parts = UnstarWording.of(ask.verdict)
    val items = listOfNotNull(
        parts.device.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.unstar_past_device, UnstarWording.clampQuantity(it.toLong()), it) },
        parts.drive.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.unstar_past_drive, UnstarWording.clampQuantity(it.toLong()), it) },
        if (parts.cap) stringResource(R.string.unstar_past_cap) else null,
    )
    val from = stringResource(
        when (parts.where) {
            UnstarWording.Where.PHONE -> R.string.unstar_from_phone
            UnstarWording.Where.DRIVE -> R.string.unstar_from_drive
            UnstarWording.Where.BOTH -> R.string.unstar_from_both
        },
    )
    val past = when (items.size) {
        1 -> items[0]
        2 -> stringResource(R.string.unstar_join_two, items[0], items[1])
        3 -> stringResource(R.string.unstar_join_three, items[0], items[1], items[2])
        else -> null
    }
    // Nothing nameable (or the check could not decide): the plain "could not check" wording, never a half-built sentence.
    val body = if (ask.verdict.kind == UnstarRisk.Kind.ASK && past != null) {
        stringResource(R.string.unstar_body_ask, past, time, from)
    } else {
        stringResource(R.string.unstar_body_unknown, time)
    }
    val ageLine = parts.ageDays?.takeIf { past != null }?.let { days ->
        // Today is its own sentence: "0 days old" reads as a glitch.
        if (days == 0L) stringResource(R.string.unstar_age_today)
        else resources.getQuantityString(R.plurals.unstar_age, UnstarWording.clampQuantity(days), UnstarWording.clampQuantity(days))
    }
    AlertDialog(
        onDismissRequest = onKeep,
        title = { Text(stringResource(R.string.unstar_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // Which recording, as the list shows it (contact or number, date).
                Text(listOfNotNull(ask.label, ask.startedAtMillis?.let { RecordingWhen.label(LocalContext.current, it) }).joinToString(", "), style = MaterialTheme.typography.titleSmall)
                ageLine?.let { Text(it) }
                Text(body)
                if (parts.mayBeOnlyCopy && past != null) Text(stringResource(R.string.unstar_only_copy))
            }
        },
        confirmButton = { TextButton(onClick = onKeep) { Text(stringResource(R.string.unstar_keep)) } },
        dismissButton = { TextButton(onClick = onUnstar) { Text(stringResource(R.string.unstar_confirm)) } },
    )
}

/** Calls [onTick] just after the next local midnight, and at once when the system date, time or zone changes. */
@Composable
private fun DateChangeTick(nowMillis: Long, onTick: () -> Unit) {
    val context = LocalContext.current
    val latest by rememberUpdatedState(onTick)
    LaunchedEffect(nowMillis) {
        // The due time is on the clock that counts deep sleep; the wait is cut into short pieces and checked against it, so a phone that
        // slept past midnight refreshes at the next piece instead of waiting out the whole uptime delay.
        val due = SystemClock.elapsedRealtime() + UnstarWhen.millisUntilDateChange(nowMillis)
        while (true) {
            val left = due - SystemClock.elapsedRealtime()
            if (left <= 0L) break
            delay(left.coerceAtMost(UnstarWhen.MAX_WAIT_PIECE_MS))
        }
        latest()
    }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) = latest()
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        val registered = try {
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            true
        } catch (e: RuntimeException) {
            AppLogger.w(TAG, SafeLine.of(UiLines.UNSTAR_TICK_REGISTER_FAILED, Arg.cls(e)).render())
            false
        }
        onDispose {
            if (registered) {
                try {
                    context.unregisterReceiver(receiver)
                } catch (e: RuntimeException) {
                    AppLogger.w(TAG, SafeLine.of(UiLines.UNSTAR_TICK_UNREGISTER_FAILED, Arg.cls(e)).render())
                }
            }
        }
    }
}

private const val TAG = "CV:UnstarDialog"
