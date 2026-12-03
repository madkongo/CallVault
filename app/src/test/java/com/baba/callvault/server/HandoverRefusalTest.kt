/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.HandoverRefusal.Code
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoverRefusalTest {
    private val nonce = "ab".repeat(16)
    private val own = "/data/app/~~x==/com.baba.callvault-OLD==/base.apk"
    private val installed = "/data/app/~~y==/com.baba.callvault-NEW==/base.apk"
    private val names = OwnProcessNames("com.baba.callvault")
    private val isOwn: (String) -> Boolean = names::isOwnApkPath

    private fun check(
        canRespawn: Boolean = true, busy: String? = null, n: String? = nonce, apk: String? = installed, readable: Boolean = true,
        ownCheck: (String) -> Boolean = isOwn, provider: String? = apk,
    ) = HandoverRefusal.check(canRespawn, busy, n, apk, own, readable, ownCheck, provider)

    @Test fun `a clean request is accepted`() = assertNull(check())

    @Test fun `each refusal in order`() {
        assertEquals(Code.NOT_STANDALONE, check(canRespawn = false))
        assertEquals(Code.BUSY, check(busy = "a recording is running"))
        assertEquals(Code.BAD_NONCE, check(n = null))
        assertEquals(Code.BAD_NONCE, check(n = "XYZ"))
        assertEquals(Code.SAME_APK, check(apk = own))
        assertEquals(Code.SAME_APK, check(apk = null))
        assertEquals(Code.SAME_APK, check(apk = ""))
        assertEquals(Code.NOT_READABLE, check(readable = false))
        assertEquals(Code.NOT_APP_PATH, check(apk = "/sdcard/evil/base.apk"))
        assertEquals(Code.NOT_APP_PATH, check(apk = "/data/app/../../tmp/x/base.apk"))
        assertEquals(Code.NOT_BASE_APK, check(apk = "/data/app/~~y==/com.baba.callvault-NEW==/split_config.apk"))
        assertEquals(Code.NOT_OWN_APK_PATH, check(apk = "/data/app/~~y==/com.evil.app-NEW==/base.apk"))
    }

    @Test fun `the daemon refuses an apk that is not the one the provider's package runs from, and an unreadable provider is refused`() {
        assertEquals(Code.NOT_PROVIDER_APK, check(provider = "/data/app/~~z==/com.baba.callvault-OTHER==/base.apk"))
        assertNull(check(provider = installed))
        assertEquals("an unreadable provider path fails closed (r2 Kotlin L5)", Code.PROVIDER_UNREADABLE, check(provider = null))
        assertEquals("the path checks come first", Code.NOT_OWN_APK_PATH, check(apk = "/data/app/~~y==/com.evil.app-NEW==/base.apk", provider = "/data/app/q/base.apk"))
    }

    @Test fun `an adopted-storage install under mnt expand is a valid app path`() {
        assertNull(check(apk = "/mnt/expand/1234-abcd/app/~~y==/com.baba.callvault-NEW==/base.apk"))
        assertEquals(Code.NOT_APP_PATH, check(apk = "/mnt/expand/1234-abcd/other/com.baba.callvault-NEW==/base.apk"))
    }

    @Test fun `the real own-path filter is the one a refusal uses, a sibling package is not ours`() {
        assertEquals(Code.NOT_OWN_APK_PATH, check(apk = "/data/app/~~y==/foo-com.baba.callvault-/base.apk", ownCheck = isOwn))
    }

    @Test fun `answers round-trip through their closed codes, started and null are not refusals`() {
        for (c in Code.values()) assertEquals(c, HandoverRefusal.codeOf(HandoverRefusal.answer(c)))
        assertNull(HandoverRefusal.codeOf(HandoverRefusal.ANSWER_STARTED))
        assertNull(HandoverRefusal.codeOf(null))
        assertNull(HandoverRefusal.codeOf("refused:SOMETHING_NEW"))
        assertTrue(HandoverRefusal.answer(Code.BUSY).startsWith("refused:"))
    }

    // ---- the spawn command and the successor's arguments (§2.7, §2.10) ----
    @Test fun `the hand-over command carries ho and the stale pid as positional arguments, never inside the script`() {
        val cmd = SuccessorSpawn.handoverCommand(installed, "auth", nonce, 4321)
        assertEquals(listOf("sh", installed, "auth", nonce, "ho", "4321"), cmd.takeLast(6))
        assertTrue("no value is part of the script", cmd.single { it.contains("app_process") }.let { !it.contains(installed) && !it.contains(nonce) && !it.contains("4321") })
    }

    @Test fun `mic heal's command is unchanged and has no hand-over argument`() {
        val cmd = SuccessorSpawn.command(installed, "auth", nonce)
        assertEquals(listOf("sh", installed, "auth", nonce), cmd.takeLast(4))
    }

    @Test fun `the successor reads ho and the stale pid, and a heal successor reads neither`() {
        val ho = RecorderArgs.parse(arrayOf(installed, "auth", nonce, "ho", "4321"))!!
        assertEquals(true, ho.handover); assertEquals(4321, ho.stalePid)
        val heal = RecorderArgs.parse(arrayOf(installed, "auth", nonce))!!
        assertEquals(false, heal.handover); assertNull(heal.stalePid)
        assertNull("a pid without ho is ignored", RecorderArgs.parse(arrayOf(installed, "auth", nonce, "x", "4321"))!!.stalePid)
        assertNull("a bad pid is absent, not zero", RecorderArgs.parse(arrayOf(installed, "auth", nonce, "ho", "-5"))!!.stalePid)
        assertNull(RecorderArgs.parse(arrayOf(installed, "auth", nonce, "ho", "abc"))!!.stalePid)
    }
}
