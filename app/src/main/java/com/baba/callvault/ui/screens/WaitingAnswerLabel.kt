/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.baba.callvault.R
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.services.recording.aftercall.AfterCallText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The small label a call shows in Home while it waits for its keep-or-delete answer (owner decision Q1, design 4.3): "Waiting for
 * your answer", and "not backed up until you decide" when no Drive copy is queued. Its own file, so HomeScreen.kt (at its size
 * ceiling) gets one call line. It follows the held store through its change listener and reads off the main thread.
 */
@Composable
internal fun WaitingAnswerLabel(displayName: String) {
    val context = LocalContext.current
    var state by remember(displayName) { mutableStateOf<WaitingAnswer?>(null) }
    var version by remember { mutableStateOf(0) }
    val listener = remember { SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> version++ } }
    DisposableEffect(Unit) {
        AfterCallDecisions.registerListener(context, listener)
        onDispose { AfterCallDecisions.unregisterListener(context, listener) }
    }
    LaunchedEffect(displayName, version) {
        state = withContext(Dispatchers.IO) { WaitingAnswerState.of(context, displayName) }
    }
    val waiting = state ?: return
    Text(
        text = stringResource(if (waiting.notBackedUp) R.string.waiting_answer_label_not_backed_up else R.string.waiting_answer_label),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** What the label needs of a waiting call. */
internal data class WaitingAnswer(val notBackedUp: Boolean)

internal object WaitingAnswerState {
    /**
     * The label state of [displayName]: null unless the call is waiting for its answer right now (held, no Delete committed, no timeout
     * delete running). An unreadable store reads as "not waiting", which only hides a label.
     */
    fun of(context: Context, displayName: String): WaitingAnswer? {
        val held = AfterCallDecisions.peek(context, displayName) ?: return null
        if (held.deleteRequested || held.isClaimed()) return null
        return WaitingAnswer(notBackedUp = AfterCallText.isNotBackedUp(held))
    }
}
