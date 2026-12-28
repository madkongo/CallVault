/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import com.baba.callvault.system.updates.UpdateBannerState
import com.baba.callvault.system.updates.UpdateWait
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.ui.common.CvCard
import com.baba.callvault.ui.theme.LocalCvBrand

// The Hub's banner cards, moved out of HomeScreen.kt unchanged so the shell stays under its size ceiling.

/**
 * Dismissable confirmation shown once after an update lands ("CallVault updated to X.Y.Z"). Uses a
 * success (primary) tint with a check, and a close button that clears it for good.
 */
@Composable
internal fun UpdatedBannerCard(version: String, onDismiss: () -> Unit) {
    val accent = MaterialTheme.colorScheme.primary
    val tinted = accent.copy(alpha = 0.10f).compositeOver(MaterialTheme.colorScheme.surface)
    CvCard(color = tinted, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.CheckCircle,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = stringResource(R.string.home_updated_banner_text, version),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(R.string.general_close),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Shown once per user stop (Active apps -> Stop, or Force stop): a stopped app hears no calls, and the user who
 * pressed Stop was told nothing (BabApps item 115). Warning tint, closable; a later stop shows it again.
 */
@Composable
internal fun StoppedByUserCard(onDismiss: () -> Unit) {
    val accent = LocalCvBrand.current.warning
    val tinted = accent.copy(alpha = 0.10f).compositeOver(MaterialTheme.colorScheme.surface)
    CvCard(color = tinted, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.StopCircle,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = stringResource(R.string.home_stopped_by_user_text),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(R.string.general_close),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Gentle advisory shown under the hero card when the Default USB Configuration is a DATA mode — locking
 * the screen mid-call can then stop recording. NOT a red "broken" state (recording works otherwise), so
 * it uses a soft warning tint. Tapping it applies the one-tap fix (set USB to "Charging only"); a spinner
 * replaces the action while that runs.
 */
@Composable
internal fun UsbReliabilityAdvisoryCard(fixing: Boolean, blockedByRecording: Boolean, onFix: () -> Unit) {
    val accent = LocalCvBrand.current.warning
    val tinted = accent.copy(alpha = 0.10f).compositeOver(MaterialTheme.colorScheme.surface)
    CvCard(
        color = tinted,
        onClick = if (fixing) null else onFix,
        contentPadding = PaddingValues(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.WarningAmber,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(24.dp)
            )
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.home_usb_advisory_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(
                        if (blockedByRecording) R.string.settings_usb_default_busy
                        else R.string.home_usb_advisory_text
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(10.dp))
            if (fixing) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                Text(
                    text = stringResource(R.string.home_usb_advisory_fix),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = accent,
                )
            }
        }
    }
}

/**
 * Slim banner shown under the hero card when a newer release is known. Tapping Update downloads,
 * verifies, and installs it (system confirm dialog may appear); while working the action shows a
 * small progress spinner. Auto-update users normally never see this — it appears only when the
 * silent path couldn't run (e.g. metered network or the shell being unavailable).
 */
@Composable
internal fun UpdateBannerCard(
    tag: String,
    isInstalling: Boolean,
    progressPercent: Int,
    waiting: UpdateWait,
    downloaded: Boolean,
    onUseMobileData: () -> Unit,
    onUpdate: () -> Unit
) {
    val accent = MaterialTheme.colorScheme.primary
    val tinted = accent.copy(alpha = 0.08f).compositeOver(MaterialTheme.colorScheme.surface)
    // While installing: a subtitle tracks the phase. Downloading (percent -1..99, -1 = not yet
    // reported) shows the download label; only once the download completes (percent >= 100) does it
    // switch to "Installing…". A determinate bar during download, indeterminate before/after.
    // A job that has not started says what it waits for (W3-G17 3.4), never "Downloading 0%".
    val subtitle = when {
        !isInstalling -> stringResource(if (downloaded) R.string.home_update_banner_downloaded else R.string.home_update_banner_text)
        else -> UpdateBannerState.subtitleRes(waiting, progressPercent)?.let { stringResource(it) } // null: a percent to show
            ?: stringResource(R.string.home_update_banner_downloading, progressPercent)
    }
    CvCard(color = tinted, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.SystemUpdate,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.home_update_banner_title, tag.removePrefix("v")),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (isInstalling && waiting == UpdateWait.NONE) {
                    Spacer(Modifier.height(6.dp))
                    if (progressPercent in 0..99) {
                        LinearProgressIndicator(
                            progress = { progressPercent / 100f },
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            if (isInstalling && waiting == UpdateWait.WIFI) {
                TextButton(onClick = onUseMobileData) {
                    Text(stringResource(R.string.home_update_banner_use_mobile))
                }
            } else if (isInstalling && waiting == UpdateWait.NONE) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            } else if (!isInstalling) {
                TextButton(onClick = onUpdate) {
                    Text(stringResource(R.string.home_update_banner_button))
                }
            }
        }
    }
}
