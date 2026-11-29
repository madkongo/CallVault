/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import com.baba.callvault.guards.GuardKit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #484 D2 round 2 (M1): [MicPrivacy.KNOWN_REASONS] is held to the reason literals at the call sites, so a new caller word
 * fails the build here instead of reaching a report as an unlisted reason. Every call to `MicPrivacy.readNow/refresh/refreshIfStale`
 * must pass a string literal (the one sanctioned indirection is RecordingForegroundService's `readMic(why)`, whose own callers are
 * scanned as `readMic("...")`), and every literal must be listed; every listed reason must still have a caller.
 */
class MicPrivacyReasonsTest {

    private val call = Regex("""MicPrivacy\.(?:readNow|refresh|refreshIfStale)\(\s*[A-Za-z_.]+\s*,\s*([^,)]+)""")
    private val readMic = Regex("""\breadMic\(\s*"([^"]*)"\s*\)""")
    private val literal = Regex("^\"([^\"]*)\"$")
    private val indirection = "services/recording/RecordingForegroundService.kt" to "why"

    /** The reason literals used in [path]'s [text], and the arguments that are not literals. */
    private fun reasonsIn(path: String, text: String): Pair<Set<String>, List<String>> {
        val literals = mutableSetOf<String>()
        val nonLiterals = mutableListOf<String>()
        for (m in call.findAll(text)) {
            val arg = m.groupValues[1].trim()
            val lit = literal.matchEntire(arg)
            when {
                lit != null -> literals += lit.groupValues[1]
                path == indirection.first && arg == indirection.second -> Unit
                else -> nonLiterals += "$path: $arg"
            }
        }
        if (path == indirection.first) readMic.findAll(text).forEach { literals += it.groupValues[1] }
        return literals to nonLiterals
    }

    private fun scanMain(): Pair<Set<String>, List<String>> {
        val literals = mutableSetOf<String>()
        val nonLiterals = mutableListOf<String>()
        for ((path, text) in GuardKit.mainSources()) {
            if (path.endsWith("system/health/MicPrivacy.kt") || !text.contains("MicPrivacy")) continue
            val (l, n) = reasonsIn(path.replace('\\', '/'), text)
            literals += l
            nonLiterals += n
        }
        return literals to nonLiterals
    }

    @Test
    fun everyReasonLiteralAtACallSiteIsInTheClosedList() {
        val (literals, nonLiterals) = scanMain()
        assertTrue("the scan found almost no reasons; is it still reading the sources? $literals", literals.size >= KNOWN.size)
        assertEquals("a reason that is not a literal cannot be checked", emptyList<String>(), nonLiterals)
        assertEquals("a reason literal that is not in MicPrivacy.KNOWN_REASONS", emptySet<String>(), literals - MicPrivacy.KNOWN_REASONS.keys)
    }

    @Test
    fun everyListedReasonStillHasACaller() {
        assertEquals("a listed reason no caller uses", emptySet<String>(), MicPrivacy.KNOWN_REASONS.keys - scanMain().first)
    }

    @Test
    fun theScanSeesANewWordAndAVariable() {
        val (l, n) = reasonsIn("ui/X.kt", "MicPrivacy.readNow(context, \"a brand new reason\")\nMicPrivacy.refresh(applicationContext, why)")
        assertEquals(setOf("a brand new reason"), l)
        assertEquals(listOf("ui/X.kt: why"), n)
        assertTrue("a new word is outside the list", "a brand new reason" !in MicPrivacy.KNOWN_REASONS.keys)
        val (l2, n2) = reasonsIn(indirection.first, "MicPrivacy.readNow(applicationContext, why)\nreadMic(\"call start\")")
        assertEquals(setOf("call start"), l2)
        assertEquals(emptyList<String>(), n2)
    }

    private companion object {
        val KNOWN = setOf("Home shown", "a capture channel went to zeros", "call end", "app call end", "keep-alive tick", "call start", "call, 6 s in")
    }
}
