/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.baba.callvault.R
import com.baba.callvault.system.phone.BatteryAdvice
import com.baba.callvault.system.phone.MakerBackgroundScreens
import com.baba.callvault.ui.common.CvCard
import com.baba.callvault.ui.viewmodels.MakerStepsViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The steps text for this phone: chosen by maker for the WORDS only; whether a screen button is offered is the probe's call. */
@Composable
private fun makerStepsText(): String =
    stringResource(BatteryAdvice.stepsRes(BatteryAdvice.makerOf(Build.MANUFACTURER, Build.BRAND)))

/**
 * Home tip for the maker's background steps (G08-C, W3-G08 §4.1). Only for a phone where a probe resolved the maker's own screen, until
 * "Done" or "Not now"; the Settings row ([MakerStepsRow]) stays either way.
 */
@Composable
internal fun MakerStepsCard(model: MakerStepsViewModel = viewModel()) {
    val tip by model.tip.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { model.refresh() }
    val screen = tip.screen ?: return
    if (!tip.show) return
    val context = LocalContext.current
    CvCard(color = MaterialTheme.colorScheme.surfaceVariant, contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.maker_steps_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = makerStepsText(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { MakerBackgroundScreens.open(context, screen) }) {
                    Text(stringResource(R.string.maker_steps_open_screen, screen.label.toString()))
                }
                TextButton(onClick = { MakerBackgroundScreens.open(context, null) }) {
                    Text(stringResource(R.string.maker_steps_open_app_info))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = model::notNow) { Text(stringResource(R.string.popup_permission_not_now)) }
                TextButton(onClick = model::done) { Text(stringResource(R.string.permissions_repair_done)) }
            }
        }
    }
}

/**
 * The permanent Settings row (CONNECTION group): the steps for this phone, always there (the Home tip can be dismissed, this cannot go).
 * "Open App info" always; "Open <screen>" only when the probe resolved one, so no button leads nowhere.
 */
@Composable
internal fun MakerStepsRow() {
    val context = LocalContext.current
    val screen by produceState<MakerBackgroundScreens.MakerScreen?>(initialValue = null, context) {
        // The probe blocks on the package manager: never on the main thread.
        value = withContext(Dispatchers.IO) { MakerBackgroundScreens.resolve(context) }
    }
    NavigationRow(
        icon = Icons.Filled.BatteryAlert,
        label = stringResource(R.string.maker_steps_title),
        value = stringResource(R.string.maker_steps_open_app_info),
        supporting = makerStepsText(),
        keepSupportingInline = true,
        onClick = { MakerBackgroundScreens.open(context, null) },
    )
    screen?.let { found ->
        SettingsDivider()
        NavigationRow(
            icon = Icons.Filled.BatteryAlert,
            label = stringResource(R.string.maker_steps_open_screen, found.label.toString()),
            value = "",
            onClick = { MakerBackgroundScreens.open(context, found) },
        )
    }
}
