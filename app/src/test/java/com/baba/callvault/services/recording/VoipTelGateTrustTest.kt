/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.services.recording.VoipTelGateTrust.Evidence
import com.baba.callvault.services.recording.VoipTelGateTrust.State
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipJudgeLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #579 commit 6 (design D6, T-18 app side, RT-H2/RT-H4 units): the Telecom gate is trusted only on positive evidence about the
 * read's own app, distrusted only on two fresh disagreements 10 s apart, and both are per system build.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipTelGateTrustTest {

    private class MemStore(var trusted: String? = null, var distrusted: String? = null) : VoipTelGateTrust.Store {
        override fun trusted() = trusted
        override fun distrusted() = distrusted
        override fun writeTrusted(buildKey: String) { trusted = buildKey }
        override fun writeDistrusted(buildKey: String) { distrusted = buildKey; trusted = null }
    }

    private val key = VoipTelGateTrust.buildKey("brand/dev:15/AP1A/123:user/release-keys", "123", 1_700_000_000_000L)
    private val lines = mutableListOf<SafeLine>()
    private val uids = mapOf("com.a" to 10_100, "com.b" to 10_200, "com.android.phone" to 10_300, "com.sys" to 1_000)
    private val appUid = { pkg: String -> uids[pkg] }

    private fun trust(store: MemStore = MemStore(), k: String = key) = VoipTelGateTrust(store, k) { lines += it }

    private fun fields(extra: String) = CallCandidatesAnswer.parse("v1;cap=-;play=-;mode=not-read;tel=-;filtered=0;ms=3$extra").judge

    private val honest = fields(";tgate=in;tongoing=com.a;tself=com.a;tmanaged=0")
    private val lying = fields(";tgate=none;tongoing=com.a;tself=com.a;tmanaged=-")

    private fun said(t: VoipJudgeLines) = lines.count { it.template == t }

    @Test
    fun `the gate in with the owner's own self-managed call and no managed call trusts the build once`() {
        val store = MemStore()
        val t = trust(store)
        assertEquals(Evidence.TRUSTED_NOW, t.judge(honest, "com.a", fresh = true, nowMs = 0, appUid = appUid, carrierUp = false))
        assertEquals(key, store.trusted)
        assertEquals(State.TRUSTED, t.state())
        assertEquals(Evidence.AGREES, t.judge(honest, "com.a", fresh = false, nowMs = 1_000, appUid = appUid, carrierUp = false))
        assertEquals(1, said(VoipJudgeLines.DET_TEL_GATE_TRUSTED))
    }

    @Test
    fun `only the telephony package ongoing, or a managed call up, is never trust`() {
        val t = trust()
        assertEquals(Evidence.NONE, t.judge(fields(";tgate=in;tongoing=com.android.phone;tself=-;tmanaged=1"), "com.a", true, 0, appUid, false))
        assertEquals(Evidence.NONE, t.judge(fields(";tgate=in;tongoing=com.a;tself=com.a;tmanaged=1"), "com.a", true, 0, appUid, false))
        assertEquals(Evidence.NONE, t.judge(fields(";tgate=in;tongoing=com.a;tself=com.a;tmanaged=unread"), "com.a", true, 0, appUid, false))
        assertEquals(State.UNCALIBRATED, t.state())
    }

    @Test
    fun `another declared app's call is no evidence about the owner the read is about`() {
        val t = trust()
        assertEquals(Evidence.NONE, t.judge(fields(";tgate=in;tongoing=com.b;tself=com.b;tmanaged=0"), "com.a", true, 0, appUid, false))
        assertEquals(State.UNCALIBRATED, t.state())
    }

    @Test
    fun `an ongoing call that is not an installed app's self-managed call blocks the trust`() {
        val t = trust()
        assertEquals(Evidence.NONE, t.judge(fields(";tgate=in;tongoing=com.a,com.android.phone;tself=com.a,com.android.phone;tmanaged=0"), "com.a", true, 0, appUid, false))
        assertEquals(Evidence.NONE, t.judge(fields(";tgate=in;tongoing=com.a,com.sys;tself=com.a,com.sys;tmanaged=0"), "com.a", true, 0, appUid, false))
        assertEquals(Evidence.NONE, t.judge(fields(";tgate=in;tongoing=com.a,com.gone;tself=com.a,com.gone;tmanaged=0"), "com.a", true, 0, appUid, false))
        assertEquals(Evidence.NONE, t.judge(fields(";tgate=in;tongoing=com.a,com.b;tself=com.a;tmanaged=0"), "com.a", true, 0, appUid, false))
        assertEquals(State.UNCALIBRATED, t.state())
    }

    @Test
    fun `a gate that said none never trusts, whatever the rest of the read lists`() {
        val t = trust()
        assertEquals(Evidence.NONE, t.judge(fields(";tgate=none;tongoing=com.a;tself=com.a;tmanaged=0"), "com.a", fresh = false, nowMs = 0, appUid = appUid, carrierUp = false))
        assertEquals(State.UNCALIBRATED, t.state())
    }

    @Test
    fun `a fresh read listing no ongoing call of the owner is no disagreement`() {
        val t = trust()
        assertEquals(Evidence.NONE, t.judge(fields(";tgate=none;tongoing=-;tself=-;tmanaged=-"), "com.a", true, 0, appUid, false))
        assertEquals(Evidence.DISAGREE_FIRST, t.judge(lying, "com.a", true, 12_000, appUid, false))
    }

    @Test
    fun `two disagreements 5 s apart do not distrust, one 12 s after the first does, once`() {
        val store = MemStore(trusted = key)
        val t = trust(store)
        assertEquals(Evidence.DISAGREE_FIRST, t.judge(lying, "com.a", true, 1_000, appUid, false))
        assertEquals(Evidence.DISAGREE_TOO_SOON, t.judge(lying, "com.a", true, 6_000, appUid, false))
        assertEquals(State.TRUSTED, t.state())
        assertEquals(Evidence.DISTRUSTED_NOW, t.judge(lying, "com.a", true, 13_000, appUid, false))
        assertEquals(State.DISTRUSTED, t.state())
        assertEquals(key, store.distrusted)
        assertNull(store.trusted)
        assertEquals(Evidence.NONE, t.judge(lying, "com.a", true, 30_000, appUid, false))
        assertEquals(1, said(VoipJudgeLines.DET_TEL_GATE_DISTRUSTED))
    }

    @Test
    fun `a disagreement from a gated read that did not ask for the fresh dump is not counted`() {
        val t = trust()
        assertEquals(Evidence.NONE, t.judge(lying, "com.a", fresh = false, nowMs = 0, appUid = appUid, carrierUp = false))
        assertEquals(Evidence.NONE, t.judge(lying, "com.a", fresh = false, nowMs = 20_000, appUid = appUid, carrierUp = false))
        assertEquals(State.UNCALIBRATED, t.state())
    }

    @Test
    fun `while the app sees a carrier call up nothing is taken`() {
        val t = trust()
        assertEquals(Evidence.NONE, t.judge(honest, "com.a", true, 0, appUid, carrierUp = true))
        assertEquals(Evidence.NONE, t.judge(lying, "com.a", true, 0, appUid, carrierUp = true))
        assertEquals(Evidence.NONE, t.judge(lying, "com.a", true, 20_000, appUid, carrierUp = true))
        assertEquals(State.UNCALIBRATED, t.state())
    }

    @Test
    fun `a change of the fingerprint, the incremental or the build time alone starts the build uncalibrated`() {
        val store = MemStore(trusted = key)
        assertEquals(State.TRUSTED, trust(store).state())
        assertEquals(State.UNCALIBRATED, trust(store, VoipTelGateTrust.buildKey("brand/dev:15/AP1A/124:user/release-keys", "123", 1_700_000_000_000L)).state())
        assertEquals(State.UNCALIBRATED, trust(store, VoipTelGateTrust.buildKey("brand/dev:15/AP1A/123:user/release-keys", "124", 1_700_000_000_000L)).state())
        assertEquals(State.UNCALIBRATED, trust(store, VoipTelGateTrust.buildKey("brand/dev:15/AP1A/123:user/release-keys", "123", 1_700_000_000_001L)).state())
    }

    @Test
    fun `only a trusted build reads the gate alone`() {
        assertEquals(true, trust(MemStore()).readsFresh())
        assertEquals(false, trust(MemStore(trusted = key)).readsFresh())
        assertEquals(true, trust(MemStore(trusted = key, distrusted = key)).readsFresh())
    }

    @Test
    fun `the preferences store keeps both keys apart and a distrust removes the trust`() {
        val app: Application = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences(VoipTelGateTrust.PREFS_NAME, 0).edit().clear().commit()
        val store = VoipTelGateTrust.PrefsStore(app)
        store.writeTrusted(key)
        assertEquals(key, store.trusted())
        store.writeDistrusted(key)
        assertEquals(key, store.distrusted())
        assertNull(store.trusted())
    }
}
