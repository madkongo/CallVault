/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.services.playback.PlaybackLevel
import com.baba.callvault.ui.viewmodels.RecordingPlaybackController.EffectTrouble
import java.util.Locale

/**
 * The playback speed, as a chip between the elapsed and total times.
 *
 * A cycling control rather than a menu: one tap per step is fewer taps than opening a list to change
 * by one notch, and it is pressed repeatedly while listening.
 *
 * Sized deliberately rather than left to wrap. As a bare `TextButton` in its own row it had a large
 * target for free; sitting on a text row it needs stating, or it becomes a 16dp-tall thing to hit
 * while holding the phone one-handed.
 */
@Composable
internal fun SpeedChip(speed: Float, onClick: () -> Unit) {
    val accent = MaterialTheme.colorScheme.primary

    Surface(
        onClick = onClick,
        shape = CircleShape,
        // Stated, not defaulted: this theme resolves M3's tonal container to CoralDeep, which comes
        // out maroon and reads as an error rather than as a control.
        color = accent.copy(alpha = SPEED_CHIP_ALPHA),
        contentColor = accent,
        modifier = Modifier.heightIn(min = PLAYER_CONTROL_SIZE)
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 14.dp)) {
            Text(
                text = stringResource(R.string.playback_speed, formatSpeed(speed)),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

/** "1×", "1.5×" — a trailing ".0" on a speed reads like a measurement rather than a setting. */
private fun formatSpeed(speed: Float): String =
    if (speed == speed.toInt().toFloat()) speed.toInt().toString()
    else String.format(Locale.US, "%.2f", speed).trimEnd('0').trimEnd('.')
private const val SPEED_CHIP_ALPHA = 0.14f

/**
 * One recording's saved volume and what the page does with a change (BabApps #689): [onPreview] while the slider moves
 * (heard, not kept), [onSave] when it settles, the switch flips or Reset is tapped (heard and kept).
 */
data class VolumeControls(
    val level: PlaybackLevel = PlaybackLevel.NORMAL,
    val onPreview: (PlaybackLevel) -> Unit = {},
    val onSave: (PlaybackLevel) -> Unit = {},
)

/**
 * The bottom of the player card (layout B1, owner 2026-12-20): "Volume" with Reset, a slider from normal to +200 %, "Even
 * out a quiet side", and the line that says the file is not changed. Always usable: a change to a recording that is not
 * playing is kept and heard at its next play. [trouble] is the loaded recording's reason the setting is not heard.
 */
@Composable
internal fun VolumeSection(volume: VolumeControls, trouble: EffectTrouble?) {
    val accent = MaterialTheme.colorScheme.primary
    // The moving value while a finger is on the slider; null otherwise, so a saved change shows the saved value.
    var dragging by remember(volume.level) { mutableStateOf<Int?>(null) }
    val shown = dragging ?: volume.level.boostPercent
    // An LTR isolate around "+120%", so a right-to-left locale does not move the sign to the other end (r1 L4).
    val valueText = LTR_ISOLATE + stringResource(R.string.playback_volume_value, shown) + POP_ISOLATE
    val title = stringResource(R.string.playback_volume_title)

    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(
                onClick = { volume.onSave(PlaybackLevel.NORMAL) },
                enabled = !volume.level.isNormal,
                shape = CircleShape,
            ) { Text(stringResource(R.string.playback_volume_reset)) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.AutoMirrored.Filled.VolumeDown, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Slider(
                value = shown.toFloat(),
                onValueChange = { v ->
                    val snapped = PlaybackLevel.snap(v.toInt())
                    dragging = snapped
                    volume.onPreview(volume.level.copy(boostPercent = snapped))
                },
                onValueChangeFinished = {
                    dragging?.let { volume.onSave(volume.level.copy(boostPercent = it)) }
                },
                valueRange = 0f..PlaybackLevel.MAX_BOOST_PERCENT.toFloat(),
                steps = PlaybackLevel.MAX_BOOST_PERCENT / PlaybackLevel.STEP_PERCENT - 1,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 8.dp)
                    // TalkBack reads "Volume, +120%" rather than a bare share of the range (r1 L3).
                    .semantics {
                        contentDescription = title
                        stateDescription = valueText
                    }
            )
            Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null, tint = accent)
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = accent,
                textAlign = TextAlign.End,
                maxLines = 1,
                modifier = Modifier.widthIn(min = VALUE_WIDTH)
            )
        }
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.playback_volume_even_out),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f)
            )
            Switch(
                checked = volume.level.evenOut,
                onCheckedChange = { on -> volume.onSave(volume.level.copy(evenOut = on)) }
            )
        }
        Text(
            text = stringResource(R.string.playback_volume_kept),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        trouble?.let {
            Text(
                text = stringResource(
                    if (it == EffectTrouble.UNAVAILABLE) R.string.playback_volume_unavailable else R.string.playback_volume_not_in_control
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}

private val VALUE_WIDTH = 52.dp
private const val LTR_ISOLATE = "\u2066"
private const val POP_ISOLATE = "\u2069"
