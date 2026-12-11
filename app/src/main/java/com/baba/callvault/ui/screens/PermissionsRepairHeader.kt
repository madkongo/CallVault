/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.onboarding.OnboardingStatus

/** What the setup list asks for, in the order the repair form shows it. */
internal enum class RepairItem { NOTIFICATIONS, TRANSPORT, PHONE, CALL_LOG, CONTACTS, BATTERY }

/** One row of the repair form: what is off and whether recording stops without it (design W3-G08 §3.4, R9). */
internal data class RepairRow(val item: RepairItem, val required: Boolean)

/**
 * The repair form after setup (N2-132): only what is off now. The Phone permission and the transport (pairing) are REQUIRED, because recording
 * stops without them; call log, contacts, battery and notifications are OPTIONAL and each only adds something (W3-G08 R9, H1).
 */
internal object PermissionsRepairRows {

    fun rows(status: OnboardingStatus.Status): List<RepairRow> = buildList {
        if (!status.notificationsGranted) add(RepairRow(RepairItem.NOTIFICATIONS, required = false))
        if (!status.adbConnected) add(RepairRow(RepairItem.TRANSPORT, required = true))
        if (!status.phoneStateGranted) add(RepairRow(RepairItem.PHONE, required = true))
        if (!status.callLogGranted) add(RepairRow(RepairItem.CALL_LOG, required = false))
        if (!status.contactsGranted) add(RepairRow(RepairItem.CONTACTS, required = false))
        if (!status.batteryExempted) add(RepairRow(RepairItem.BATTERY, required = false))
    }

    /** The bottom button reads "Done" once nothing REQUIRED is off. */
    fun isDone(status: OnboardingStatus.Status): Boolean = rows(status).none { it.required }

    /** The big button reads "Done" (and leaves) only when nothing at all is listed; otherwise it asks for the next listed item, optional ones included. */
    fun primaryIsDone(status: OnboardingStatus.Status): Boolean = rows(status).isEmpty()

    /** A second "Done" beside the grant button, so the user can leave when only optional items remain. */
    fun showsLeaveButton(status: OnboardingStatus.Status): Boolean = rows(status).let { it.isNotEmpty() && it.none { row -> row.required } }

    /** Whether the form is the repair form (setup was finished once) rather than first setup. */
    fun isRepair(status: OnboardingStatus.Status): Boolean = status.disclaimerAccepted && status.wizardCompleted
}

/**
 * T10 (design W3-G08 §3.4): what a denied permission request does on the repair form. Source: developer.android.com/training/permissions/requesting.
 * [rationale] is `shouldShowRequestPermissionRationale` read after the answer; null when it could not be read (no Activity, a throw).
 */
internal object PermissionDenialPolicy {
    fun opensAppInfo(granted: Boolean, rationale: Boolean?): Boolean = when {
        granted -> false
        rationale == true -> false // denied once: Android will still show the prompt, so stay on the screen
        else -> true               // blocked for good, or unknown: App info is the only way
    }

    /**
     * What the launcher's callback does with an answer. First setup ([repair] false) opens App info on any denial, as before. On the repair form a
     * first denial stays; [rationale] is read only then, so first setup never asks for it.
     */
    fun opensAppInfoAfterResult(granted: Boolean, repair: Boolean, rationale: () -> Boolean?): Boolean =
        !granted && (!repair || opensAppInfo(granted = false, rationale = rationale()))
}

/** The repair form's header: "Needed again" and one line that says the recordings are kept (design W3-G08 §3.4). */
@Composable
internal fun PermissionsRepairHeader() {
    Column {
        Text(
            text = stringResource(R.string.permissions_repair_title),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.permissions_repair_line),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
