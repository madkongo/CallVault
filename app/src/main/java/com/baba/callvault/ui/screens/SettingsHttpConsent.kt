/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.os.Parcelable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.baba.callvault.R
import com.baba.callvault.system.net.CleartextConsent
import kotlinx.parcelize.Parcelize

/**
 * One question about plain http to the custom server (W3-G13 §2.5, §17.6), pinned to the host and network it was asked
 * for (checklist Q9): an OK is stored for exactly that pair. [networkKey] null: this network cannot be told apart, so the OK
 * cannot be kept; "Send anyway" then sends only the Test it was asked for.
 */
@Parcelize
data class HttpConsentAsk(val host: String, val isPrivate: Boolean, val networkKey: String?, val forTest: Boolean) : Parcelable {
    companion object {
        fun of(ask: CleartextConsent.Status.Ask, forTest: Boolean) = HttpConsentAsk(ask.host, ask.isPrivate, ask.networkKey, forTest)
    }
}

/** "Send calls without encryption?" Cancel sends nothing; "Send anyway" is the user's OK for this host on this network. */
@Composable
internal fun HttpConsentDialog(ask: HttpConsentAsk, onSend: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        icon = { Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
        title = { Text(stringResource(R.string.g13a_http_consent_title)) },
        text = {
            Text(
                stringResource(
                    if (ask.isPrivate) R.string.g13a_http_consent_body_private else R.string.g13a_http_consent_body,
                    ask.host,
                ),
            )
        },
        confirmButton = {
            TextButton(
                onClick = onSend,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(stringResource(R.string.g13a_http_consent_send_anyway)) }
        },
        dismissButton = {
            TextButton(
                onClick = onCancel,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary),
            ) { Text(stringResource(R.string.general_cancel)) }
        },
    )
}

/** A warning under the address while nothing can be sent to it: the tap opens [HttpConsentDialog]. */
@Composable
internal fun HttpConsentWarning(ask: HttpConsentAsk, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    TextButton(
        onClick = onOpen,
        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
        modifier = modifier,
    ) {
        Icon(Icons.Filled.Warning, contentDescription = null)
        Text(stringResource(R.string.g13a_http_consent_cause, ask.host), style = MaterialTheme.typography.bodySmall)
    }
}
