package com.baba.callvault.server

import com.baba.callvault.integrations.adb.Probe
import com.baba.callvault.integrations.adb.WdDaemonRecords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #484 A2 round 2: the recorder's in-process query names a LOG word only. The record's focus (the attribution input) stays
 * the hash it was before A2, and an old record judges exactly as it did.
 */
class WdFocusTokensTest {

    private val settings = "com.android.settings"
    private val hashOfSettings = WdWatchRecord.focusPackage(settings)
    private fun userSurface(focus: String, hashes: Set<String> = setOf(hashOfSettings)) =
        WdDaemonRecords.evidenceOf(WdWatchRecord(1, 1, WdWatchRecord.Kind.CHANGE, 0, 1_000L, 1_000L, focus = focus), hashes).userSurface

    @Test
    fun `a record holding a hash judges as it did before A2`() {
        assertEquals(Probe.YES, userSurface(hashOfSettings))
        assertEquals(Probe.NO, userSurface(WdWatchRecord.focusPackage("com.bank.app")))
        assertEquals(Probe.UNAVAILABLE, userSurface(hashOfSettings, emptySet()))
    }

    @Test
    fun `the screen words keep their rows`() {
        assertEquals(Probe.YES, userSurface("shade"))
        assertEquals(Probe.NO, userSurface("asleep"))
        assertEquals(Probe.UNAVAILABLE, userSurface("locked"))
        assertEquals(Probe.UNAVAILABLE, userSurface("na"))
    }

    @Test
    fun `the words the old tokens had are no longer special`() {
        // pkg:devsettings, pkg:other and pkg:unknown were A2 round 1's tokens; they are never written now, so an unmatched one is an unknown hash, not a verdict.
        for (token in listOf("pkg:devsettings", "pkg:other", "pkg:unknown")) {
            assertEquals(token, Probe.NO, userSurface(token))
            assertEquals(token, Probe.UNAVAILABLE, userSurface(token, emptySet()))
        }
    }

    @Test
    fun `the record's token names no package and does not depend on the query`() {
        assertEquals(hashOfSettings, WdFocusToken.of(settings))
        assertFalse(WdFocusToken.of(settings).contains("settings"))
    }

    @Test
    fun `the log word follows the query and a failure carries its closed reason`() {
        val names = DevSettingsQuery.Answer.Packages(setOf(settings))
        assertEquals(FocusWord.DEVSETTINGS, WdFocusToken.report(settings, names).word)
        assertEquals(FocusWord.OTHER, WdFocusToken.report("com.bank.app", names).word)
        val failed = WdFocusToken.report(settings, DevSettingsQuery.Answer.Failed(FocusWhy.NULL_ANSWER))
        assertEquals(FocusWord.UNKNOWN, failed.word)
        assertEquals(FocusWhy.NULL_ANSWER, failed.why)
        assertEquals(FocusWhy.TIMEOUT, WdFocusToken.report(settings, null).why)
    }

    @Test
    fun `a missing or renamed hidden API is told from a thrown one`() {
        assertEquals(FocusWhy.MISSING_API, DevSettingsQuery.whyOf(ClassNotFoundException("x")))
        assertEquals(FocusWhy.MISSING_API, DevSettingsQuery.whyOf(NoSuchMethodException("x")))
        assertEquals(FocusWhy.MISSING_API, DevSettingsQuery.whyOf(NoClassDefFoundError("x")))
        assertEquals(FocusWhy.MISSING_API, DevSettingsQuery.whyOf(java.lang.reflect.InvocationTargetException(NoSuchMethodException("x"))))
        assertEquals(FocusWhy.THREW, DevSettingsQuery.whyOf(SecurityException("x")))
        assertEquals(FocusWhy.THREW, DevSettingsQuery.whyOf(java.lang.reflect.InvocationTargetException(IllegalStateException("x"))))
    }

    @Test
    fun `off the device the lookup never throws and says why`() {
        val answer = DevSettingsQuery.lookup()
        assertTrue(answer.toString(), answer is DevSettingsQuery.Answer.Failed)
    }

    @Test
    fun `a record with a hash round-trips through the file format`() {
        val record = WdWatchRecord(7, 3, WdWatchRecord.Kind.CHANGE, 0, 5_000L, 4_000L, focus = hashOfSettings)
        assertEquals(record, WdWatchRecord.parse(record.encode()))
    }
}
