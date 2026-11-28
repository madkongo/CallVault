/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.summary

import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * How a prompt is put to the model (#272, G10 §6.5). These are instruct models: they answer text that arrives inside their
 * chat template, with the model's turn opened for them.
 *
 * | llama.cpp's template engine | the model's template | Prompt | Mode |
 * |---|---|---|---|
 * | applied it | any | llama.cpp's result | [Mode.APPLIED] |
 * | could not (returns <= 0) | contains `<|turn>` (Gemma 4, which the pinned llama.cpp does not know, C125) | `<|turn>user\n` + prompt + `<turn|>\n<|turn>model\n` | [Mode.TURN] |
 * | could not | anything else, or none | the bare prompt | [Mode.BARE] |
 *
 * Gate D11 (coordinator, OP9): six real transcripts before and after; this ships only if no item becomes unfaithful.
 */
object LlamaTemplate {

    enum class Mode { APPLIED, TURN, BARE }

    private const val TURN_MARK = "<|turn>"

    /**
     * Control-token strings a transcript could carry (a hand-crafted one, or a model that echoed one), neutralised before the
     * prompt is wrapped: the tokeniser parses specials, so a literal `<turn|>` in the text would end the user turn early
     * (review G10-D r1, cpp L4). A zero-width space after the `<` keeps the text readable and stops the match.
     */
    private val CONTROL_STRINGS = listOf(
        "<|turn>", "<turn|>", "<start_of_turn>", "<end_of_turn>", "<bos>", "<eos>", "<pad>",
        "<|im_start|>", "<|im_end|>", "<|endoftext|>", "<|begin_of_text|>", "<|eot_id|>",
    )

    private const val ZERO_WIDTH_SPACE = "\u200B"

    /** [text] with every control-token string broken, so it can only ever be read as text. */
    fun neutralise(text: String): String = CONTROL_STRINGS.fold(text) { acc, token ->
        if (token in acc) acc.replace(token, "<" + ZERO_WIDTH_SPACE + token.substring(1)) else acc
    }

    /** The prompt to generate from, and how it was built. [applied] is llama.cpp's own result, null when it could not. */
    fun wrap(applied: String?, template: String?, prompt: String): Pair<String, Mode> = when {
        applied != null -> applied to Mode.APPLIED
        template != null && TURN_MARK in template -> "<|turn>user\n$prompt<turn|>\n<|turn>model\n" to Mode.TURN
        else -> prompt to Mode.BARE
    }
}

/**
 * How many generates of one summary run used each [LlamaTemplate.Mode], for the always-on summary end line. A coroutine
 * context element of the run, so the engine's session counts into the run that owns it.
 */
class SummaryTemplateCounts : AbstractCoroutineContextElement(Key) {
    private val counts = LlamaTemplate.Mode.entries.associateWith { AtomicInteger(0) }

    fun count(mode: LlamaTemplate.Mode) { counts.getValue(mode).incrementAndGet() }

    fun of(mode: LlamaTemplate.Mode): Int = counts.getValue(mode).get()

    /** For the end line: counts only. */
    val label: String get() = "applied=${of(LlamaTemplate.Mode.APPLIED)} turn=${of(LlamaTemplate.Mode.TURN)} bare=${of(LlamaTemplate.Mode.BARE)}"

    companion object Key : CoroutineContext.Key<SummaryTemplateCounts>
}
