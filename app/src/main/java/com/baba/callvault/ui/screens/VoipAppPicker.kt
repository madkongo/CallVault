/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.voip.SkippedAppCalls
import com.baba.callvault.data.voip.VoipAppPolicy
import com.baba.callvault.data.voip.VoipCallApps
import com.baba.callvault.ui.common.rememberResumeCount
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Which apps' calls get recorded — one switch per installed app that could place a call.
 *
 * Every switch is ON by default. Underneath, only the apps switched OFF are stored: an allow-list
 * kept literally would start empty, and an empty allow-list means "record nothing", so every
 * existing user would silently stop recording app calls the moment they upgraded. See
 * [com.baba.callvault.data.voip.VoipAppPolicy].
 *
 * G03-C (#428, #449): two groups ("Calling apps", "Other apps that can use the microphone", collapsed), a search over label AND package
 * name, per-group bulk switches whose "Turn all off" names every app it will switch off and never touches a protected app, and, per
 * row, "Treat as a calling app" (the user's own mark). Grouping is presentation only: storage stays the exclusion set, and an app in
 * "Other" or missing from the list is still recorded on IN_COMMUNICATION.
 *
 * The list is loaded off the main thread. Enumerating installed packages with their permissions is
 * tens of milliseconds on a full phone, which is enough to stutter a screen that is opening.
 */
@Composable
internal fun VoipAppPicker(prefs: AppPreferences) {
    val context = LocalContext.current
    var list by remember { mutableStateOf<AppListResult?>(null) }
    var excluded by remember { mutableStateOf(prefs.getVoipExcludedPackages()) }
    var marked by remember { mutableStateOf(prefs.getVoipUserCallApps()) }
    var expanded by remember { mutableStateOf(false) }
    var otherOpen by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var confirmOff by remember { mutableStateOf<List<CallingApp>?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    // Re-read on coming back: a calling app installed while away should be in the list.
    val resumes = rememberResumeCount()
    LaunchedEffect(resumes, marked) {
        list = withContext(Dispatchers.IO) { VoipAppList.load(context) }
    }

    val loaded = list
    SettingsToggleRow(
        label = stringResource(R.string.settings_voip_apps_label),
        description = when {
            loaded == null -> stringResource(R.string.settings_voip_apps_loading)
            excluded.isEmpty() -> stringResource(R.string.settings_voip_apps_all)
            // pluralStringResource, not stringResource: Polish and Russian need three and four forms for the same sentence.
            else -> pluralStringResource(R.plurals.settings_voip_apps_some, excluded.size, excluded.size)
        },
        checked = expanded,
        enabled = loaded != null,
        onCheckedChange = { expanded = it },
        // Which apps are recorded: a value, not an explanation.
        keepDescriptionInline = true,
        infoExtra = stringResource(R.string.settings_voip_apps_hint),
    )

    fun setRecording(pkgs: List<String>, record: Boolean) {
        excluded = pkgs.fold(excluded) { acc, pkg -> VoipAppPolicy.withRecording(acc, pkg, record) }
        prefs.setVoipExcludedPackages(excluded)
        // G03-A (#433 comment 1): the user changed these switches, so their Home rows and Keep off go.
        scope.launch(Dispatchers.IO) { pkgs.forEach { SkippedAppCalls.onSwitchChanged(context, it) } }
    }

    // The user's own "Treat as a calling app": exported with the settings; its quiet "voice audio seen" row has served its purpose.
    fun setMarked(pkg: String, mark: Boolean) {
        marked = if (mark) marked + pkg else marked - pkg
        prefs.setVoipUserCallApps(marked)
        if (mark) scope.launch(Dispatchers.IO) { VoipCallApps.clearPairSeen(context, pkg) }
    }

    AnimatedVisibility(
        visible = expanded && loaded != null,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
    ) {
        NestedGroup {
            SettingsExplanation(stringResource(R.string.settings_voip_apps_hint))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                label = { Text(stringResource(R.string.g03c_search_apps)) },
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            )
            val calling = loaded?.callingApps.orEmpty().filter { VoipAppList.matches(it, query) }
            val other = loaded?.otherApps.orEmpty().filter { VoipAppList.matches(it, query) }
            AppGroup(
                title = stringResource(R.string.g03c_group_calling_apps),
                apps = calling, excluded = excluded, marked = marked,
                onRecord = { pkg, record -> setRecording(listOf(pkg), record) },
                onTurnAllOn = { setRecording(calling.map { it.packageName }, true) },
                onTurnAllOff = { confirmOff = calling },
                onMark = ::setMarked,
            )
            if (query.isNotBlank() || otherOpen) {
                AppGroup(
                    title = stringResource(R.string.g03c_group_other_apps),
                    apps = other, excluded = excluded, marked = marked,
                    onRecord = { pkg, record -> setRecording(listOf(pkg), record) },
                    onTurnAllOn = { setRecording(other.map { it.packageName }, true) },
                    onTurnAllOff = { confirmOff = other },
                    onMark = ::setMarked,
                )
            } else if (other.isNotEmpty()) {
                SettingsToggleRow(
                    label = stringResource(R.string.g03c_group_other_apps),
                    checked = false,
                    onCheckedChange = { otherOpen = it },
                )
            }
            if (query.isNotBlank() && calling.isEmpty() && other.isEmpty()) {
                SettingsExplanation(stringResource(R.string.g03c_search_none))
            }
        }
    }

    confirmOff?.let { group ->
        val targets = VoipAppList.turnOffTargets(group, excluded)
        val staysOn = VoipAppList.staysOn(group, excluded)
        AlertDialog(
            onDismissRequest = { confirmOff = null },
            title = { Text(stringResource(R.string.g03c_turn_all_off_title)) },
            text = {
                // By name, every app that will be switched off, and (neutrally) the ones that stay on.
                Text(
                    buildString {
                        append(targets.joinToString("\n") { it.label })
                        if (staysOn.isNotEmpty()) {
                            if (isNotEmpty()) append("\n\n")
                            append(stringResource(R.string.g03c_turn_all_off_protected, staysOn.joinToString(", ") { it.label }))
                        }
                    },
                )
            },
            confirmButton = {
                TextButton(
                    enabled = targets.isNotEmpty(),
                    onClick = { setRecording(targets.map { it.packageName }, false); confirmOff = null },
                ) { Text(stringResource(R.string.g03c_turn_all_off_confirm)) }
            },
            dismissButton = { TextButton(onClick = { confirmOff = null }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
}

@Composable
private fun AppGroup(
    title: String,
    apps: List<CallingApp>,
    excluded: Set<String>,
    marked: Set<String>,
    onRecord: (String, Boolean) -> Unit,
    onTurnAllOn: () -> Unit,
    onTurnAllOff: () -> Unit,
    onMark: (String, Boolean) -> Unit,
) {
    if (apps.isEmpty()) return
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
        Row {
            TextButton(onClick = onTurnAllOn) { Text(stringResource(R.string.g03c_turn_all_on)) }
            TextButton(onClick = onTurnAllOff) { Text(stringResource(R.string.g03c_turn_all_off)) }
        }
    }
    apps.forEach { app ->
        val seen = app.voiceSeen?.takeIf { !app.isUserMarked }
        SettingsToggleRow(
            label = app.label,
            checked = app.packageName !in excluded,
            onCheckedChange = { record -> onRecord(app.packageName, record) },
            // A live status of this phone (voice audio was seen and not recorded as a call), not an explanation.
            description = seen?.let { stringResource(R.string.g03c_voice_seen, DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it.lastMs))) },
            keepDescriptionInline = true,
        )
        if (seen != null || app.packageName in marked) {
            val marking = app.packageName !in marked
            TextButton(onClick = { onMark(app.packageName, marking) }) {
                Text(stringResource(if (marking) R.string.g03c_mark_calling_app else R.string.g03c_unmark_calling_app))
            }
        }
    }
}
