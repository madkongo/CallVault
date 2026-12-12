/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import com.baba.callvault.system.updates.ShellInstallSteps.Reply
import com.baba.callvault.utils.safelog.SafeLine
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** W3-G17 14.3 (M1): the shell install in four steps, with the call check AFTER the bytes. A fake shell answers each command. */
class ShellInstallStepsTest {

    private val apk = File.createTempFile("cv-steps", ".apk").apply { writeBytes(ByteArray(8)); deleteOnExit() }

    private class Fake(val replies: Map<String, Reply>, val onWrite: () -> Unit = {}) : ShellInstallSteps.Exec {
        val commands = mutableListOf<String>()
        override fun run(command: String, stdin: File?, readBudgetMs: Long): Reply {
            commands += command
            if (command.startsWith("pm install-write")) onWrite()
            val key = replies.keys.firstOrNull { command.startsWith(it) } ?: return Reply.Text("")
            return replies.getValue(key)
        }
    }

    private val created = "pm install-create" to Reply.Text("Success: created install session [42]\n")
    private val wrote = "pm install-write" to Reply.Text("Success: streamed 8 bytes\n")

    private fun run(fake: Fake, callFree: () -> Boolean = { true }, lines: MutableList<SafeLine> = mutableListOf()) =
        ShellInstallSteps.install(fake, apk, 8, "com.baba.callvault", callFree) { lines += it }

    @Test fun `all four steps run in order and a silent commit is a dispatched install`() {
        val fake = Fake(mapOf(created, wrote, "pm install-commit" to Reply.Text("")))
        assertEquals(UpdateInstaller.ShellResult.DISPATCHED, run(fake))
        assertEquals(listOf("pm install-create", "pm install-write", "pm install-commit"), fake.commands.map { it.substringBefore(" -").substringBefore(" 42") })
    }

    @Test fun `a call that starts during the write abandons the session and defers`() {
        var call = false
        val fake = Fake(mapOf(created, wrote), onWrite = { call = true })
        assertEquals(UpdateInstaller.ShellResult.DEFERRED_CALL_IN_PROGRESS, run(fake, callFree = { !call }))
        assertEquals("pm install-abandon 42", fake.commands.last())
        assertEquals(0, fake.commands.count { it.startsWith("pm install-commit") })
    }

    @Test fun `no session id means FAILED at create and nothing is written`() {
        val fake = Fake(mapOf("pm install-create" to Reply.Text("Failure [INSTALL_FAILED]")))
        val lines = mutableListOf<SafeLine>()
        assertEquals(UpdateInstaller.ShellResult.FAILED, run(fake, lines = lines))
        assertEquals(1, fake.commands.size)
        assertEquals(1, lines.size)
    }

    @Test fun `a write that does not answer Success abandons the session`() {
        val fake = Fake(mapOf(created, "pm install-write" to Reply.Text("Failure [x]")))
        assertEquals(UpdateInstaller.ShellResult.FAILED, run(fake))
        assertEquals("pm install-abandon 42", fake.commands.last())
    }

    @Test fun `a dropped write stream abandons the session`() {
        val fake = Fake(mapOf(created, "pm install-write" to Reply.Dropped))
        assertEquals(UpdateInstaller.ShellResult.FAILED, run(fake))
        assertEquals("pm install-abandon 42", fake.commands.last())
    }

    @Test fun `a pm Failure on the commit is FAILED but an empty answer is the app being replaced`() {
        assertEquals(UpdateInstaller.ShellResult.FAILED, run(Fake(mapOf(created, wrote, "pm install-commit" to Reply.Text("Failure [INSTALL_FAILED_VERSION_DOWNGRADE]")))))
        assertEquals(UpdateInstaller.ShellResult.DISPATCHED, run(Fake(mapOf(created, wrote, "pm install-commit" to Reply.Text("Success")))))
    }

    @Test fun `a commit that cannot even open is FAILED`() {
        assertEquals(UpdateInstaller.ShellResult.FAILED, run(Fake(mapOf(created, wrote, "pm install-commit" to Reply.Dropped))))
    }

    @Test fun `the session id is the text between the brackets, never a regex match of something else`() {
        assertEquals(7, ShellInstallSteps.parseSessionId("Success: created install session [7]"))
        assertNull(ShellInstallSteps.parseSessionId("Success: created install session []"))
        assertNull(ShellInstallSteps.parseSessionId("created install session [7]"))
        assertNull(ShellInstallSteps.parseSessionId("Success: created install session [x7]"))
    }
}
