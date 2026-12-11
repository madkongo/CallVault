/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Counting privileged recorder processes.
 *
 * The healthy fixture is real `ps` output from a device with no symptom, captured 2026-09-01. It
 * contains the app's own process as well as the daemon, which is what makes it worth keeping: the
 * first version of this counted both and would have reported a problem on a healthy phone.
 */
class RecorderProcessReportTest {

    private fun fixture(name: String): String =
        checkNotNull(javaClass.classLoader?.getResourceAsStream(name)) { "missing fixture $name" }
            .bufferedReader().readText()

    @Test
    fun `the app's own process is not a recorder`() {
        // Act
        val procs = RecorderProcessReport.parse(fixture("ps_recorder_healthy.txt"))

        // Assert — exactly the daemon, not the app beside it.
        assertEquals(1, procs.size)
        assertEquals("shell", procs.single().user)
        assertTrue(procs.single().args, "RecorderServer" in procs.single().args)
    }

    @Test
    fun `one recorder reads as correct`() {
        assertTrue(RecorderProcessReport.render(fixture("ps_recorder_healthy.txt")).contains("which is correct"))
    }

    @Test
    fun `more than one recorder is called out as the orphan it is`() {
        // Arrange — a daemon that outlived its replacement, which is what the reporting device showed.
        val ps = """
            u0_a546 8483 com.baba.callvault
            shell 3484 app_process / com.baba.callvault.server.RecorderServer /data/app/base.apk
            shell 3492 app_process / com.baba.callvault.server.RecorderServer /data/app/base.apk
        """.trimIndent()

        // Act
        val rendered = RecorderProcessReport.render(ps)

        // Assert
        assertEquals(2, RecorderProcessReport.parse(ps).size)
        assertTrue(rendered, "only ONE should be" in rendered)
    }

    @Test
    fun `a leftover scrcpy server counts too`() {
        val ps = "shell 999 app_process / com.genymobile.scrcpy.Server"
        assertEquals(1, RecorderProcessReport.parse(ps).size)
    }

    @Test
    fun `no daemon at all is reported rather than passed over`() {
        assertTrue(RecorderProcessReport.render("u0_a546 8483 com.baba.callvault").contains("not up"))
    }

    @Test
    fun `an unreadable ps says so instead of claiming everything is fine`() {
        assertTrue(RecorderProcessReport.render(null).contains("could not read"))
    }

    @Test
    fun `the Shizuku hosted recorder is counted (BabApps 417)`() {
        // Arrange - real ps -A -o USER,PID,ARGS format: the Shizuku user service is named <package>:recorder
        val ps = """
            USER           PID ARGS
            u0_a546       8483 com.baba.callvault
            shell        15310 com.baba.callvault:recorder
            shell        15200 sh -c exec app_process / rikka.shizuku.server.ShizukuService
        """.trimIndent()

        // Act
        val procs = RecorderProcessReport.parse(ps)
        val rendered = RecorderProcessReport.render(ps)

        // Assert
        assertEquals(listOf("15310"), procs.map { it.pid })
        assertTrue(rendered, "which is correct" in rendered)
    }

    @Test
    fun `a launcher shell that only mentions app_process is not a recorder`() {
        val ps = "shell 4001 sh -c setsid sh -c 'exec app_process / com.baba.callvault.server.RecorderServer' & sleep 3"
        assertEquals(0, RecorderProcessReport.parse(ps).size)
    }

    @Test
    fun `daemon plus Shizuku recorder is two`() {
        val ps = """
            shell 13035 app_process / com.baba.callvault.server.RecorderServer /data/app/x/base.apk
            shell 15310 com.baba.callvault:recorder
        """.trimIndent()
        assertEquals(2, RecorderProcessReport.parse(ps).size)
    }

    @Test
    fun `the report calls a daemon ours by the same rule the clearing step uses (W3-G13 4_1)`() {
        val fq = "com.baba.callvault.server.RecorderServer"
        assertEquals("app_process (CallVault's recorder)", RecorderProcessReport.shownName("app_process / $fq /data/app/~~r/com.baba.callvault-AbC==/base.apk"))
        // Another build's daemon carries the same class name but is not this app's: said so, and not cleared by this app.
        assertEquals("app_process (not CallVault's)", RecorderProcessReport.shownName("app_process / $fq /data/app/~~r/com.baba.callvault.instrtest-xyz==/base.apk"))
    }
}
