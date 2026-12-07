/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.baba.callvault.R
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.health.ExitReports
import com.baba.callvault.system.health.ForceStopReport
import com.baba.callvault.system.health.KillReport
import com.baba.callvault.system.phone.MakerBackgroundScreens
import com.baba.callvault.ui.common.CvCard
import com.baba.callvault.ui.theme.LocalCvBrand
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The two cards of G07-D (W3-G07 §5.4 and §5.5). Each reads its own state off the main thread (the exit history is a binder call) and
 * again at every resume, and shows nothing while the history is unreadable.
 */
@Composable
internal fun ForceStopCard() {
    val context = LocalContext.current
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    var closedAt by remember { mutableIntStateOf(0) }
    val card by produceState<ForceStopReport.Card>(ForceStopReport.Card.None, resumes, closedAt) {
        value = withContext(Dispatchers.IO) { ExitReports.forceStopCard(context) }
    }
    val show = card as? ForceStopReport.Card.Show ?: return
    val scope = rememberCoroutineScope()
    ExitCardFrame(
        text = pluralStringResource(R.plurals.exit_force_stop_text, show.count, show.count),
        onDismiss = {
            scope.launch {
                withContext(Dispatchers.IO) { ExitReports.dismissForceStop(context, show.newestAtMillis) }
                closedAt++
            }
        },
    ) {
        when (show.named.size) {
            0 -> Unit
            1 -> TextButton(onClick = { openAppInfo(context, show.named.single().packageName) }) {
                Text(stringResource(R.string.exit_force_stop_named, show.named.single().label))
            }
            else -> Text(
                text = stringResource(R.string.exit_force_stop_many),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun KillCard() {
    val context = LocalContext.current
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    var closedAt by remember { mutableIntStateOf(0) }
    val message by produceState<KillReport.Message?>(null, resumes, closedAt) {
        value = withContext(Dispatchers.IO) { ExitReports.killCard(context) }
    }
    val shown = message ?: return
    // The probe blocks on the package manager (cached per process): never on the main thread. null = App info.
    val screen by produceState<MakerBackgroundScreens.MakerScreen?>(null, context) {
        value = withContext(Dispatchers.IO) { MakerBackgroundScreens.resolve(context) }
    }
    val scope = rememberCoroutineScope()
    val reason = stringResource(
        when (shown.reason) {
            KillReport.Reason.LOW_MEMORY -> R.string.exit_kill_reason_low_memory
            KillReport.Reason.BATTERY_MANAGER -> R.string.exit_kill_reason_battery
            KillReport.Reason.RESOURCES -> R.string.exit_kill_reason_resources
            KillReport.Reason.SEVERAL -> R.string.exit_kill_reason_several
        },
    )
    ExitCardFrame(
        text = pluralStringResource(R.plurals.exit_kill_text, shown.count, shown.count, reason),
        onDismiss = {
            scope.launch {
                withContext(Dispatchers.IO) { ExitReports.dismissKill(context, shown.newestAtMillis) }
                closedAt++
            }
        },
    ) {
        val found = screen
        TextButton(onClick = { MakerBackgroundScreens.open(context, found) }) {
            Text(
                if (found != null) stringResource(R.string.maker_steps_open_screen, found.label.toString())
                else stringResource(R.string.maker_steps_open_app_info),
            )
        }
    }
}

@Composable
internal fun ExitCardFrame(text: String, onDismiss: () -> Unit, actions: @Composable () -> Unit) {
    val accent = LocalCvBrand.current.warning
    val tinted = accent.copy(alpha = 0.10f).compositeOver(MaterialTheme.colorScheme.surface)
    CvCard(color = tinted, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(imageVector = Icons.Filled.StopCircle, contentDescription = null, tint = accent, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(12.dp))
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = stringResource(R.string.general_close),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            actions()
        }
    }
}

/** The App info page of another package; a refusal opens nothing (the card stays). */
private fun openAppInfo(context: Context, packageName: String) {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (e: RuntimeException) {
        UsbDebuggingEvents.record(context, SafeLine.of(SystemLines.MAKER_APPINFO_REFUSED, Arg.cls(e)))
    }
}
