/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import com.baba.callvault.ui.screens.LocalOpenSettingsGroup
import com.baba.callvault.ui.screens.SettingsGroup
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.summary.CallSummary
import com.baba.callvault.data.settings.FreezeTapRequests
import com.baba.callvault.data.settings.FrozenConsumer
import com.baba.callvault.summary.SummaryBlocker

/** What the summary area of the playback screen is showing. */
sealed interface SummaryCardState {

    /** A summary exists. */
    data class Ready(val summary: CallSummary) : SummaryCardState {
        /** Long enough to start folded; a short one is shown whole. */
        val isFoldable: Boolean get() = CollapsePolicy.isLongSummary(summary)
    }

    /** No summary, and one can be asked for. */
    data object Offered : SummaryCardState

    /** Being written right now. */
    data class Running(val percent: Int) : SummaryCardState

    /** No summary and one cannot be asked for yet. */
    data class Blocked(val reason: SummaryBlocker) : SummaryCardState

    /** The last attempt produced nothing usable. */
    data object Failed : SummaryCardState
}

/**
 * The summary, on the recording it belongs to.
 *
 * **A summary is part of a recording, not a place of its own**, so it sits on the playback screen
 * above the transcript row — it answers the question the transcript answers more slowly.
 *
 * Sections rather than a paragraph, because the decisions and the follow-ups are what someone
 * returns to a call for and a paragraph buries them. Items that begin `[m:ss]` render the stamp as a
 * chip and **seek on tap**: a summary made of jump points is a table of contents for a conversation,
 * and it is the one thing this can offer that reading the transcript cannot.
 *
 * Empty lists render as nothing at all, never as "No decisions" — a call that decided nothing should
 * look like a shorter card, not like a form with blanks in it.
 */
@Composable
fun SummaryCard(
    state: SummaryCardState,
    onCreate: () -> Unit,
    onRedo: () -> Unit,
    onStop: () -> Unit,
    onSeek: (Long) -> Unit,
    /** A finished summary starts folded to a few lines; the caller owns this so the player's icon can open it. */
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    // Asking for a summary is the icon in the player box now, so with nothing to show there is no card.
    if (state == SummaryCardState.Offered) return

    CvCard(modifier = modifier, contentPadding = PaddingValues(16.dp)) {
        Header()
        Spacer(Modifier.height(12.dp))

        when (state) {
            is SummaryCardState.Ready -> {
                // A short summary is shown whole, with no "More": folding three lines to three lines
                // would only add a button that does nothing.
                if (!state.isFoldable || expanded) {
                    ReadySummary(state.summary, onRedo, onSeek)
                } else {
                    CollapsedSummary(state.summary)
                }
                if (state.isFoldable) {
                    TextButton(onClick = { onExpandedChange(!expanded) }) {
                        Text(stringResource(if (expanded) R.string.general_show_less else R.string.general_show_more))
                    }
                }
            }
            SummaryCardState.Offered -> Unit // returned above
            is SummaryCardState.Running -> {
                RunningRow(state.percent, onStop)
                // The cost, where someone waiting on it is looking.
                Spacer(Modifier.height(6.dp))
                Explanation(stringResource(R.string.summary_card_create_subtitle))
            }
            is SummaryCardState.Blocked -> {
                Explanation(stringResource(reasonTextOf(state.reason)))
                // No summariser yet: the one blocker the person can clear from here, so offer the way
                // there, straight to the summary group where it is downloaded.
                val openGroup = LocalOpenSettingsGroup.current
                if (state.reason == SummaryBlocker.FROZEN) {
                    TextButton(onClick = { FreezeTapRequests.offer(FrozenConsumer.SUMMARY) }) {
                        Text(stringResource(R.string.g09_review_button))
                    }
                }
                if (state.reason == SummaryBlocker.MODEL_MISSING && openGroup != null) {
                    TextButton(onClick = { openGroup(SettingsGroup.TRANSCRIPTION_AND_SUMMARIES) }) {
                        Text(stringResource(R.string.summary_card_blocked_model_action))
                    }
                }
            }
            SummaryCardState.Failed -> {
                Explanation(stringResource(R.string.summary_card_failed))
                Spacer(Modifier.height(4.dp))
                ActionRow(
                    label = stringResource(R.string.summary_card_create),
                    supporting = stringResource(R.string.summary_card_create_subtitle),
                    onClick = onCreate
                )
            }
        }
    }
}

/**
 * The same summary, folded into the transcript sheet.
 *
 * The sheet is for reading the transcript, so this stays one row until asked. **A stored summary is
 * shown, never rewritten** — it cost about ninety seconds of the phone's CPU, and the sheet is a
 * place to read it rather than a second button that spends that again.
 *
 * Expanding reuses the card's own rendering, so the two cannot drift, and taps on a `[m:ss]` seek
 * through the sheet's existing `onSeekTo` — the same path a tapped transcript line already takes.
 */
@Composable
fun SummarySheetStrip(
    state: SummaryCardState,
    onCreate: () -> Unit,
    onStop: () -> Unit,
    /**
     * Plays from a cited timestamp, or **null when there is no audio to play** — a transcript can
     * outlive its recording, and a citation chip that answered a tap with nothing would be the same
     * dead control the transport below it no longer draws.
     */
    onSeek: ((Long) -> Unit)?,
    modifier: Modifier = Modifier,
    initiallyExpanded: Boolean = false,
) {
    // Collapsed by default, because the transcript is what the page is for. Opened from the Summaries
    // list it is the other way round: the summary IS the thing tapped, and a one-line strip above
    // someone else's words is not what that tap asked for.
    var expanded by rememberSaveable(initiallyExpanded) { mutableStateOf(initiallyExpanded) }

    Column(modifier = modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
        when (state) {
            is SummaryCardState.Ready -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .expandableHeader(
                            expanded = expanded,
                            onToggle = { expanded = !expanded },
                        )
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Filled.AutoAwesome,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        // Collapsed, the intent is the summary in one line — more use than the word
                        // "Summary", which says nothing the icon has not already said.
                        text = state.summary.intent.ifEmpty { stringResource(R.string.summary_card_title) },
                        style = MaterialTheme.typography.titleSmall.copy(textDirection = TextDirection.Content),
                        fontWeight = FontWeight.SemiBold,
                        maxLines = if (expanded) Int.MAX_VALUE else 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Icon(
                        imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = stringResource(R.string.summary_card_title),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
                if (expanded) {
                    ReadySummary(state.summary, onRedo = onCreate, onSeek = onSeek)
                    Spacer(Modifier.height(8.dp))
                }
            }

            // Asking for one lives in the page's ⋮ menu now: here it read as a line of the transcript.
            SummaryCardState.Offered -> Unit

            // Still said, so a summary that came back empty is not a mystery; trying again is in the menu.
            SummaryCardState.Failed -> Explanation(stringResource(R.string.summary_card_failed))

            is SummaryCardState.Running -> RunningRow(state.percent, onStop)

            // Silent rather than explaining itself here. Reading a transcript is the one moment the
            // user is *not* asking about summaries, and "transcribe this call first" is nonsense on
            // a screen that is showing the transcript.
            is SummaryCardState.Blocked -> Unit
        }
    }
}

/** The folded summary: the intent and the first lines of the text, tap to open. */
@Composable
private fun CollapsedSummary(summary: CallSummary) {
    if (summary.intent.isNotEmpty()) {
        Text(
            text = summary.intent,
            style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Content),
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(6.dp))
    }
    Text(
        text = summary.summary,
        style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = CollapsePolicy.COLLAPSED_LINES,
        overflow = TextOverflow.Ellipsis
    )
}

/**
 * The summary's one-slot icon for the player box, like [TranscriptActionButton] beside it:
 * summarise, in progress, open the finished one, try again.
 *
 * [onOpen] opens (or folds) the card below the player. While it is running the ring is shown and
 * Stop stays in the card, so a second tap cannot queue the same work again.
 */
@Composable
fun SummaryActionButton(
    state: SummaryCardState,
    onCreate: () -> Unit,
    /**
     * Brings the card below the player into view (and opens or folds a foldable summary). Also the
     * tap for Running and Blocked, where the card holds Stop and the explanation.
     */
    onOpen: () -> Unit,
    /** Whether the finished summary is currently open, for the screen reader. */
    expanded: Boolean,
    modifier: Modifier = Modifier
) {
    // The slot is the touch target (48dp, set by the caller); the ring and the icon inside keep
    // their own, smaller, look.
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        if (state is SummaryCardState.Running) {
            val running = stringResource(R.string.summary_card_running, state.percent)
            WorkProgressRing(
                percent = state.percent,
                modifier = Modifier
                    .size(RING_SIZE)
                    .clickable(role = Role.Button, onClick = onOpen)
                    .semantics { contentDescription = running }
            )
            return@Box
        }
        val ready = state is SummaryCardState.Ready
        val failed = state == SummaryCardState.Failed
        val blocked = state is SummaryCardState.Blocked
        // What state the control is in, said once, instead of leaving TalkBack with one label for
        // five different situations.
        val stateText: String? = when (state) {
            is SummaryCardState.Ready -> if (state.isFoldable) {
                stringResource(
                    if (expanded) R.string.summary_card_state_expanded else R.string.summary_card_state_collapsed
                )
            } else null
            is SummaryCardState.Blocked -> stringResource(reasonTextOf(state.reason))
            SummaryCardState.Failed -> stringResource(R.string.summary_card_failed)
            else -> stringResource(R.string.summary_card_create_subtitle)
        }
        IconButton(
            // Blocked stays tappable: it takes you to the card, which says why and what to do.
            onClick = if (ready || blocked) onOpen else onCreate,
            modifier = Modifier
                .size(ACTION_SLOT)
                .semantics { stateText?.let { stateDescription = it } }
        ) {
            Icon(
                imageVector = if (failed) Icons.Filled.ErrorOutline else Icons.Filled.AutoAwesome,
                contentDescription = stringResource(
                    if (ready || blocked) R.string.summary_card_title else R.string.summary_card_create
                ),
                modifier = Modifier.size(ICON_SIZE),
            // Colours stated: an un-tinted M3 icon resolves to coral in this theme.
            tint = when {
                failed -> MaterialTheme.colorScheme.error
                ready -> MaterialTheme.colorScheme.primary
                blocked -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            )
        }
    }
}

private val ACTION_SLOT = 48.dp
private val RING_SIZE = 40.dp
private val ICON_SIZE = 24.dp

@Composable
private fun Header() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            imageVector = Icons.Filled.AutoAwesome,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.summary_card_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun ReadySummary(summary: CallSummary, onRedo: () -> Unit, onSeek: ((Long) -> Unit)?) {
    // The call's own language, which is rarely the app's. Content direction rather than a fixed one
    // so a Hebrew summary lays out right-to-left inside an English UI.
    if (summary.intent.isNotEmpty()) {
        Text(
            text = summary.intent,
            style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Content),
            fontWeight = FontWeight.SemiBold
        )
        Spacer(Modifier.height(6.dp))
    }
    Text(
        text = summary.summary,
        style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    Section(R.string.summary_card_decisions, summary.decisions, onSeek)
    Section(R.string.summary_card_actions, summary.actionItems, onSeek)
    Section(R.string.summary_card_key_points, summary.keyPoints, onSeek)
    Section(R.string.summary_card_facts, summary.keyFacts, onSeek)

    Spacer(Modifier.height(12.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        // Not optional. This is the honest label for a machine's reading of a machine's
        // transcription of a call, it explains without apologising why a summary can be wrong, and
        // it is the thing that sends someone to the transcript when it looks off.
        Text(
            text = stringResource(R.string.summary_card_provenance),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        TextButton(onClick = onRedo) {
            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.summary_card_redo))
        }
    }
}

/** A titled list, or nothing at all when the list is empty. */
@Composable
private fun Section(titleRes: Int, items: List<String>, onSeek: ((Long) -> Unit)?) {
    if (items.isEmpty()) return

    Spacer(Modifier.height(12.dp))
    Text(
        text = stringResource(titleRes),
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary
    )
    items.forEach { item ->
        Spacer(Modifier.height(6.dp))
        SummaryItem(item, onSeek)
    }
}

/** One bullet. A `[m:ss]` prefix becomes a chip that seeks. */
@Composable
private fun SummaryItem(item: String, onSeek: ((Long) -> Unit)?) {
    val stamp = TranscriptTimestamp.parseLeading(item)

    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        if (stamp != null) {
            Surface(
                color = MaterialTheme.colorScheme.primary.copy(alpha = STAMP_ALPHA),
                shape = RoundedCornerShape(6.dp),
                // Still drawn without audio — it says when in the call the point was made, which is
                // worth reading on its own — but not clickable, so it cannot ripple and do nothing.
                modifier = if (onSeek == null) Modifier
                           else Modifier.clickable { onSeek(stamp.millis) }
            ) {
                Text(
                    text = TranscriptTimestamp.format(stamp.millis),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                )
            }
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = stamp?.text ?: item,
            style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun ActionRow(label: String, supporting: String?, onClick: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().clickable { onClick() }) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Medium
        )
        if (supporting != null) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = supporting,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun RunningRow(percent: Int, onStop: () -> Unit) {
    // Both colours stated: left to the theme, M3 resolves the track to CoralDeep here and the bar
    // renders teal-on-pink, which reads as an error rather than as progress.
    val accent = MaterialTheme.colorScheme.primary

    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = stringResource(R.string.summary_card_running, percent),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f)
        )
        TextButton(onClick = onStop) {
            Icon(Icons.Filled.Close, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.summary_card_stop))
        }
    }
    Spacer(Modifier.height(6.dp))
    LinearProgressIndicator(
        progress = { percent / PERCENT },
        modifier = Modifier.fillMaxWidth(),
        color = accent,
        trackColor = accent.copy(alpha = TRACK_ALPHA)
    )
}

@Composable
private fun Explanation(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

/** Why it cannot be summarised, in words the user can act on. */
private fun reasonTextOf(reason: SummaryBlocker): Int = when (reason) {
    SummaryBlocker.FROZEN -> R.string.g09_frozen_toast
    SummaryBlocker.NO_TRANSCRIPT -> R.string.summary_card_blocked_no_transcript
    SummaryBlocker.TRANSCRIPT_UNFINISHED -> R.string.summary_card_blocked_unfinished
    SummaryBlocker.TRANSCRIPT_EMPTY -> R.string.summary_card_blocked_empty
    SummaryBlocker.MODEL_MISSING -> R.string.summary_card_blocked_model
    SummaryBlocker.TRANSCRIBING -> R.string.summary_card_blocked_transcribing
    SummaryBlocker.SUMMARISING -> R.string.summary_card_blocked_summarising
}

private const val PERCENT = 100f
private const val STAMP_ALPHA = 0.14f
private const val TRACK_ALPHA = 0.20f
