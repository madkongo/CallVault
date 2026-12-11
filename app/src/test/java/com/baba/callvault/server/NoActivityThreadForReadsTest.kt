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
 * W3-G13 round 1, finding 1 (source scan): the recorder process never creates an `ActivityThread` for a package read. `systemMain` makes the process
 * claim package "android" under uid 2000 (see VoipAudioPolicy), which breaks AudioRecord attribution and the VoIP policy. The only place it may be
 * named under server/ is the delivery's path 2, which runs only after path 1 failed and already existed. Reads go through IPackageManager.
 */
class NoActivityThreadForReadsTest {

    private fun mentions(source: String, token: String): Int = source.lines().count { line ->
        val t = line.trimStart()
        !t.startsWith("*") && !t.startsWith("//") && line.contains(token)
    }

    @Test fun `the sample that creates an activity thread trips the guard`() {
        assertEquals(1, mentions("""at.getMethod("systemMain").invoke(null)""", "\"systemMain\""))
    }

    @Test fun `systemMain is named only by the delivery path 2`() {
        val per = GuardKit.mainRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .map { it.name to mentions(it.readText(), "\"systemMain\"") }.filter { it.second > 0 }.toList()
        assertEquals("only BinderDelivery.deliverViaSystemContext may create an ActivityThread: $per", listOf("BinderDelivery.kt" to 1), per)
    }

    @Test fun `the files that read packages never create or ask for an activity thread or a system context`() {
        val readers = listOf("DeliveryPackageCheck.kt", "SystemPackageReads.kt", "RecorderClientPolicy.kt", "RecorderServiceImpl.kt")
        val offenders = readers.flatMap { name ->
            val text = File(GuardKit.mainRoot, "server/$name").readText()
            // RecorderServiceImpl names ActivityThread elsewhere (an unrelated, older use); the reads files must not name it at all.
            val tokens = listOf("SystemContextProvider", "getSystemContext", "systemMain") + if (name == "RecorderServiceImpl.kt") emptyList() else listOf("ActivityThread")
            tokens.filter { mentions(text, it) > 0 }.map { "$name: $it" }
        }
        assertTrue("package reads through an activity thread: $offenders", offenders.isEmpty())
        assertTrue("the old provider is gone", !File(GuardKit.mainRoot, "server/SystemContextProvider.kt").exists())
    }
}
