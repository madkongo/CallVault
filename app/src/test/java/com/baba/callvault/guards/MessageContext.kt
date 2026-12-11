/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.guards

/**
 * BabApps #484 F0c round 2: decides, from the source around a log call, whether the call's text prints an exception's message.
 *
 * A message reaches a line three ways: `.message` / `.localizedMessage` / `toString()` in the text; an interpolated name that
 * holds a Throwable or a message taken from one; and the implicit `it` of a failure lambda (`onFailure { }`, `getOrElse { }`,
 * `recover { }`, `exceptionOrNull()?.let { }`), where `it` IS the Throwable. A plain count named `it`, a log parameter named
 * `message` or a fixed string named `failure` outside those contexts is not flagged.
 */
object MessageContext {

    private val ALWAYS_NAMES = setOf("e", "ex", "t", "error", "msg")
    private val FAILURE_LAMBDAS = setOf("onFailure", "getOrElse", "recover", "recoverCatching")
    private val RECEIVER_LAMBDAS = setOf("let", "also", "run", "apply", "takeIf")
    private val NOT_LAMBDA_HEADS = setOf("else", "try", "finally", "do", "init", "when", "object", "class", "interface", "companion")
    private val TEXT_FORM = Regex("""\.message\b|\.localizedMessage\b|toString\(\)""")
    private val INTERPOLATION = Regex("""\$\{([^{}]*(?:\{[^{}]*\}[^{}]*)*)\}|\$([A-Za-z_]\w*)""")
    private val DERIVED_LOCAL = Regex("""\b(?:val|var)\s+(\w+)\s*(?::[^=\n]*)?=[^\n]*?(?:exceptionOrNull\(\)|\.cause\b|\.message\b|\.localizedMessage\b)""")
    private val THROWABLE_PARAM = Regex("""\b(\w+)\s*:\s*(?:Throwable|\w*Exception|\w*Error)\??\s*[,)=]""")
    private val CATCH_HEAD = Regex("""catch\s*\(\s*(\w+)\s*:""")
    private val EXPLICIT_PARAMS = Regex("""^\s*(\w+(?:\s*,\s*\w+)*)\s*->""")

    /** An enclosing block: where its brace opens and what it was opened by. */
    private class Block(val open: Int, val header: String, val params: List<String>, val isFailure: Boolean, val catchVar: String?)

    /** Null when the call's text is fine, else what leaks. [callAt] is the call, [open]..[close] its parentheses. */
    fun leak(code: String, masked: String, callAt: Int, open: Int, close: Int): String? {
        val args = code.substring(open + 1, close)
        TEXT_FORM.find(args)?.let { return "text prints ${it.value}" }
        val blocks = enclosing(code, masked, callAt)
        val throwables = throwableNames(masked, callAt, blocks)
        val itIsThrowable = itBinder(blocks)
        for (m in INTERPOLATION.findAll(args)) {
            val expr = (m.groups[1]?.value ?: m.groups[2]!!.value).trim().removeSuffix("?")
            if (!Regex("""\w+""").matches(expr)) continue
            if (expr in ALWAYS_NAMES || expr in throwables) return "interpolates the throwable or message \$$expr"
            if (expr == "it" && itIsThrowable) return "interpolates \$it inside a failure lambda"
        }
        return null
    }

    private fun throwableNames(masked: String, callAt: Int, blocks: List<Block>): Set<String> {
        val before = masked.substring(0, callAt)
        val out = mutableSetOf<String>()
        DERIVED_LOCAL.findAll(before).forEach { out += it.groupValues[1] }
        THROWABLE_PARAM.findAll(before).forEach { out += it.groupValues[1] }
        blocks.forEach { b ->
            b.catchVar?.let { out += it }
            if (b.isFailure) out += b.params
        }
        return out
    }

    /** True when the `it` the call sees is bound by a failure lambda: the innermost lambda without explicit parameters. */
    private fun itBinder(blocks: List<Block>): Boolean {
        for (b in blocks) {
            if (b.header.isEmpty() || b.header in NOT_LAMBDA_HEADS) continue
            if (b.params.isNotEmpty()) continue
            return b.isFailure
        }
        return false
    }

    /** The blocks whose braces hold [at], innermost first. */
    private fun enclosing(code: String, masked: String, at: Int): List<Block> {
        val stack = ArrayDeque<Int>()
        for (i in 0 until at) when (masked[i]) {
            '{' -> stack.addLast(i)
            '}' -> if (stack.isNotEmpty()) stack.removeLast()
        }
        return stack.reversed().map { block(code, masked, it) }
    }

    private fun block(code: String, masked: String, open: Int): Block {
        var i = open - 1
        while (i >= 0 && masked[i].isWhitespace()) i--
        val params = EXPLICIT_PARAMS.find(masked.substring(open + 1, minOf(masked.length, open + 120)))?.groupValues?.get(1)
            ?.split(',')?.map { it.trim() } ?: emptyList()
        if (i < 0) return Block(open, "", params, false, null)
        if (masked[i] == ')') {
            val openParen = matchingOpenParen(masked, i)
            val head = if (openParen >= 0) masked.substring(maxOf(0, openParen - 8), openParen).trim() else ""
            val catchVar = if (head.endsWith("catch")) CATCH_HEAD.find(code.substring(maxOf(0, openParen - 6), i + 1))?.groupValues?.get(1) else null
            return Block(open, "", params, false, catchVar)
        }
        var s = i
        while (s >= 0 && (masked[s].isLetterOrDigit() || masked[s] == '_')) s--
        val word = masked.substring(s + 1, i + 1)
        val failure = word in FAILURE_LAMBDAS || (word in RECEIVER_LAMBDAS && receiverIsFailure(masked, s))
        return Block(open, word, params, failure, null)
    }

    private fun receiverIsFailure(masked: String, beforeWord: Int): Boolean {
        val prefix = masked.substring(0, beforeWord + 1).trimEnd().trimEnd('.', '?').trimEnd()
        return prefix.endsWith("exceptionOrNull()") || prefix.endsWith(".cause")
    }

    private fun matchingOpenParen(masked: String, close: Int): Int {
        var depth = 0
        for (i in close downTo 0) when (masked[i]) {
            ')' -> depth++
            '(' -> if (--depth == 0) return i
        }
        return -1
    }
}
