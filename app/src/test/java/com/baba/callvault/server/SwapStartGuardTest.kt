/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import com.baba.callvault.guards.GuardKit
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W3-G13 §3.6 (source scan): every capture start goes through [SwapStartGate], so a successor swap and a start never overlap. An AIDL start
 * (`startRecording`, `startRecording2`, `startVoipRecording`, `startVoipRecording2`) called on a service anywhere under main/ other than inside
 * RecorderStart.kt is a violation; the sample must trip, and RecorderStart must name the gate at every one.
 */
class SwapStartGuardTest {

    private val starts = listOf("startRecording(", "startRecording2(", "startVoipRecording(", "startVoipRecording2(")

    private fun callsOnAService(source: String): List<String> = source.lines().withIndex()
        .filter { (_, line) -> !line.trimStart().startsWith("*") && !line.trimStart().startsWith("//") && !line.contains("fun ") }
        .filter { (_, line) -> starts.any { s -> Regex("\\b(svc|service|recorder|daemon|stub)\\??\\.${Regex.escape(s)}").containsMatchIn(line) } }
        .map { (i, line) -> "line ${i + 1}: ${line.trim()}" }

    @Test fun `the sample that starts a capture outside the gate trips the guard`() {
        assertEquals(1, callsOnAService("service.startVoipRecording(codec, bitRate, fd)").size)
        assertEquals(1, callsOnAService("val ok = recorder?.startRecording2(a, b, c, d, e)").size)
        assertTrue(callsOnAService("fun startRecording(a: Int)").isEmpty())
    }

    @Test fun `no capture start is made outside RecorderStart`() {
        val found = GuardKit.mainRoot.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "RecorderStart.kt" }
            .flatMap { f -> callsOnAService(f.readText()).map { "${f.name}: $it" } }.toList()
        assertTrue("capture starts outside the swap gate: $found", found.isEmpty())
    }

    @Test fun `RecorderStart makes each of the four starts inside SwapStartGate start`() {
        val text = File(GuardKit.mainRoot, "server/RecorderStart.kt").readText()
        starts.forEach { s -> assertTrue("$s is called in RecorderStart", text.contains("svc.$s")) }
        assertEquals("both entry points take the gate", 2, Regex("SwapStartGate\\.start\\(").findAll(text).count())
        // Each svc.start* call sits after a SwapStartGate.start( in its own function: the svc variable exists only inside the gate's block.
        assertTrue(text.indexOf("SwapStartGate.start(") < text.indexOf("svc.startRecording("))
    }
}
