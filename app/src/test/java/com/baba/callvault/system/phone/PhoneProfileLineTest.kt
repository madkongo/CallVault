/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.phone

import android.os.Build
import com.baba.callvault.utils.safelog.ArgKind
import com.baba.callvault.utils.safelog.ArgText
import com.baba.callvault.utils.safelog.LogSalt
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/**
 * BabApps #484 D2 round 2 (M4): the phone-profile always-on line keeps the maker, names OUR rules and OUR blocked channels as closed
 * words with the time of a change, and names a conflicting app from our fixed table (else a salted key).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhoneProfileLineTest {

    @Before
    fun salt() {
        LogSalt.resetForTest()
        LogSalt.install("0123456789abcdef0123")
    }

    @After
    fun unsalt() = LogSalt.resetForTest()

    private fun withBuild(block: () -> Unit) {
        val old = Triple(Build.MANUFACTURER, Build.MODEL, Build.DISPLAY)
        try {
            ReflectionHelpers.setStaticField(Build::class.java, "MANUFACTURER", "OnePlus")
            ReflectionHelpers.setStaticField(Build::class.java, "MODEL", "LE2123")
            ReflectionHelpers.setStaticField(Build::class.java, "DISPLAY", "LE2123_14.0.0")
            block()
        } finally {
            ReflectionHelpers.setStaticField(Build::class.java, "MANUFACTURER", old.first)
            ReflectionHelpers.setStaticField(Build::class.java, "MODEL", old.second)
            ReflectionHelpers.setStaticField(Build::class.java, "DISPLAY", old.third)
        }
    }

    private val base = PhoneProfile.UNKNOWN.copy(
        rom = Rom(RomFamily.COLOROS, "14"), sdk = 34, phoneCallsOn = Tri.YES, appCallsOn = Tri.NO, batteryExempt = Tri.NO,
    )

    @Test
    fun theProfileLineKeepsTheMakerAndNamesTheBlockedChannelsAndTheKnownApps() = withBuild {
        val profile = base.copy(
            blockedChannels = listOf("keepalive_channel_x", com.baba.callvault.services.recording.RecordingNotificationHelper.CHANNEL_ID_ERROR),
            conflictingApps = listOf("com.jemcik.jemrec", "com.truecaller", "com.unlisted.recorder"),
        )
        val line = profile.safeLine().render()
        assertTrue(line, line.startsWith("maker=OnePlus model=LE2123 rom=COLOROS (LE2123:14:0:0) sdk=34 "))
        // One blocked id is not ours: it is in the count (2) and has no word; the other is ours (ERROR).
        assertTrue(line, line.contains("blockedch=2 ERROR usb="))
        // Two apps are in our fixed table and keep their names; the third is not, so it is a salted key, never the raw package.
        assertTrue(line, line.contains("apps=com.jemcik.jemrec,com.truecaller,pkg:k:"))
        assertFalse(line, line.contains("com.unlisted.recorder"))
    }

    @Test
    fun aProfileWithNoBlockedChannelOrAppReadsDashes() = withBuild {
        val line = base.safeLine().render()
        assertTrue(line, line.contains("blockedch=0 - usb="))
        assertTrue(line, line.endsWith("apps=- perm=phone:UNKNOWN,calllog:UNKNOWN,contacts:UNKNOWN"))
    }

    @Test
    fun aRuleChangeNamesTheRuleAndWhenItChanged() {
        val on = base.copy(hibernation = Tri.YES, batteryExempt = Tri.NO)
        val at = 1_760_000_000_000L
        val lines = PhoneProfileReport.changeLines(on.hash(), emptySet(), on, at).map { it.render() }
        assertEquals(listOf("rules: Q54,Q55 on changedAt=1760000000000"), lines)
        val off = PhoneProfileReport.changeLines(base.copy(batteryExempt = Tri.YES).hash(), setOf("Q54", "Q55"), base.copy(batteryExempt = Tri.YES), at).map { it.render() }
        assertEquals(listOf("rules: Q54,Q55 off changedAt=1760000000000"), off)
    }

    @Test
    fun aStoredRuleThisBuildDoesNotKnowIsAQuestionMarkNotItsText() {
        val quiet = base.copy(batteryExempt = Tri.YES)
        val lines = PhoneProfileReport.changeLines(quiet.hash(), setOf("Q99 Dana 0544557278"), quiet, 1_760_000_000_000L).map { it.render() }
        assertEquals(listOf("rules: ? off changedAt=1760000000000"), lines)
    }

    @Test
    fun theRuleWordsAreExactlyTheRulesThatHaveACheck() {
        assertEquals(PhoneRules.entries.filter { it.applies != null }.map { it.id }.toSet(), ProfileRule.entries.map { it.id }.toSet())
        assertEquals(ProfileRule.entries.map { it.name }, ProfileRule.entries.map { it.id })
    }

    @Test
    fun theChannelWordsAreTheChannelsTheProfileAsksAbout() {
        assertEquals(3, RelevantChannel.entries.size)
        assertEquals(RelevantChannel.entries.size, RelevantChannel.entries.map { it.channelId }.toSet().size)
    }

    @Test
    fun aKnownAppIsNamedOnlyFromTheClosedTables() {
        assertTrue(ArgText.pkg("com.jemcik.jemrec", "salt").startsWith("pkg:k:"))
        assertEquals("com.jemcik.jemrec", ArgText.knownAppOrKey("com.jemcik.jemrec", "salt"))
        assertTrue(ArgText.isValidOutput(ArgKind.KNOWNAPP, "com.jemcik.jemrec"))
        assertFalse(ArgText.isValidOutput(ArgKind.PKG, "com.jemcik.jemrec"))
        assertTrue(ArgText.pkg("com.dana.private", "salt").startsWith("pkg:k:"))
        assertFalse(ArgText.isValidOutput(ArgKind.PKG, "com.dana.private"))
        assertEquals("<pkg>", ArgText.pkg("com.dana.private", ""))
    }
}
