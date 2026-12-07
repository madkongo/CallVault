/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.baba.callvault.R
import com.baba.callvault.system.health.OemKillNotice.Variant
import com.baba.callvault.system.health.OemKillNoticeRunner
import com.baba.callvault.system.health.OemKillWording
import com.baba.callvault.system.health.OemKillWording.Body
import com.baba.callvault.system.health.OemKillWording.Where
import com.baba.callvault.system.phone.MakerBackgroundScreens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Your phone closed CallVault" (BabApps #533, design 3.4): the card for the FIRST phone kill and every later one. It names the phone's feature
 * (chosen from the exit's text) and says how to stop it; the button opens the phone's own screen when this phone has one (probed, never by brand).
 * Shown above [KillCard]; the two never show for the same events ([com.baba.callvault.system.health.KillReport.isNamedPhoneKill]).
 */
@Composable
internal fun OemKillCard() {
    val context = LocalContext.current
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    var closedAt by remember { mutableIntStateOf(0) }
    val model by produceState<OemKillNoticeRunner.CardModel?>(null, resumes, closedAt) {
        value = withContext(Dispatchers.IO) { OemKillNoticeRunner.card(context) }
    }
    val shown = model ?: return
    val screen by produceState<MakerBackgroundScreens.MakerScreen?>(null, context) {
        value = withContext(Dispatchers.IO) { MakerBackgroundScreens.resolve(context) }
    }
    val scope = rememberCoroutineScope()
    val body = OemKillWording.bodyOf(shown.kill.cause)
    val suffix = OemKillWording.countSuffix(shown.killsLastDay)
    val text = when (shown.variant) {
        Variant.CAPPED -> stringResource(R.string.oem_kill_capped, shown.killsLastDay)
        Variant.CLOSED_AGAIN -> stringResource(R.string.oem_kill_again)
        Variant.CLOSED_UNCONFIRMED -> stringResource(R.string.oem_kill_unconfirmed, suffix)
        Variant.PHONE_CLOSED -> when (body) {
            Body.HONOR -> stringResource(R.string.oem_kill_honor, OemKillWording.featureWord(shown.kill.cause).orEmpty(), suffix)
            Body.MEMORY -> stringResource(R.string.oem_kill_memory, suffix)
            Body.LOCK_CLEAN -> stringResource(R.string.oem_kill_lock_clean, suffix)
            Body.RECENTS_CLEAN -> stringResource(R.string.oem_kill_recents_clean, suffix)
            Body.VIVO -> stringResource(R.string.oem_kill_vivo, suffix)
            Body.GENERIC -> stringResource(R.string.oem_kill_generic, suffix)
        }
    }
    val where = if (body == Body.HONOR && shown.variant != Variant.CAPPED) {
        stringResource(
            R.string.oem_kill_where,
            stringResource(
                when (OemKillWording.whereOf(shown.rom)) {
                    Where.MAGICOS -> R.string.oem_kill_where_magicos
                    Where.EMUI -> R.string.oem_kill_where_emui
                    Where.EMUI_OLD -> R.string.oem_kill_where_emui_old
                    Where.UNKNOWN -> R.string.oem_kill_where_unknown
                },
            ),
        )
    } else null
    val offersScreen = shown.variant == Variant.CAPPED || body == Body.HONOR || body == Body.LOCK_CLEAN || body == Body.VIVO
    ExitCardFrame(
        text = stringResource(R.string.oem_kill_title) + "\n" + text + (where?.let { "\n" + it } ?: ""),
        onDismiss = {
            scope.launch {
                withContext(Dispatchers.IO) { OemKillNoticeRunner.dismiss(context, shown.kill) }
                closedAt++
            }
        },
    ) {
        val found = screen
        if (offersScreen) {
            TextButton(
                onClick = {
                    // The tap is remembered (design 3.2 held check) and says which screen opened, once; then the phone's own screen or App info.
                    scope.launch(Dispatchers.IO) { OemKillNoticeRunner.screenOpened(context, OemKillNoticeRunner.screenIdOf(found)) }
                    MakerBackgroundScreens.open(context, found)
                },
            ) {
                Text(
                    if (found != null) stringResource(R.string.maker_steps_open_screen, found.label.toString())
                    else stringResource(R.string.maker_steps_open_app_info),
                )
            }
        }
    }
}
