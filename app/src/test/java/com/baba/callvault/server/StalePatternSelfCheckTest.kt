/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G06-D r2 M2, against the merged G13-D1 pattern ([OwnDaemonPattern]): the launcher's stale-kill and list commands must not match the launch
 * self-check's process, or any other launch ends the check mid-run and its one verdict reads NO_OUTPUT / TIMED_OUT. The pattern is run as a
 * regular expression over real command lines (pgrep -f searches the whole command line).
 */
class StalePatternSelfCheckTest {

    private val appId = "com.baba.callvault"
    private val fqcn = "com.baba.callvault.server.RecorderServer"
    private val apk = "/data/app/~~x/$appId-1/base.apk"
    private val pattern = Regex(OwnDaemonPattern.pgrepPattern(appId))

    @Test
    fun `a recorder host and its launcher shell still match`() {
        assertTrue(pattern.containsMatchIn("app_process / $fqcn $apk $appId.auth"))
        assertTrue(pattern.containsMatchIn("sh -c CLASSPATH=$apk exec app_process / $fqcn $apk"))
    }

    @Test
    fun `the self-check process and its shell never match`() {
        assertFalse(pattern.containsMatchIn("app_process / $fqcn --selfcheck"))
        assertFalse(pattern.containsMatchIn("sh -c CLASSPATH=$apk app_process / $fqcn --selfcheck"))
        assertFalse(pattern.containsMatchIn("sh -c CLASSPATH=$apk app_process / $fqcn --selfcheck; echo $appId-1/x"))
    }

    @Test
    fun `both commands scan with that pattern and do not match their own line`() {
        val kill = OwnDaemonPattern.killStale(appId)
        val list = OwnDaemonPattern.listDaemons(appId, "END")
        assertTrue(kill.contains("'${OwnDaemonPattern.pgrepPattern(appId)}'"))
        assertTrue(list.contains("'${OwnDaemonPattern.pgrepPattern(appId)}'"))
        assertFalse(pattern.containsMatchIn(kill))
        assertFalse(pattern.containsMatchIn(list))
    }
}
