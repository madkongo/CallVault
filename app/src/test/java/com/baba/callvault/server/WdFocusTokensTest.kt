package com.baba.callvault.server

import com.baba.callvault.integrations.adb.Probe
import com.baba.callvault.integrations.adb.WdDaemonRecords
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * BabApps #484 A2 (design W3-G12B2 §3.2): the recorder decides the developer-settings focus itself, and the app reads all nine focus tokens
 * through the same table. A failed query is UNAVAILABLE, never NO; an old record holding a hash keeps its old path.
 */
class WdFocusTokensTest {

    private val hashOfSettings = WdWatchRecord.focusPackage("com.android.settings")
    private fun userSurface(focus: String, hashes: Set<String> = setOf(hashOfSettings)) =
        WdDaemonRecords.evidenceOf(WdWatchRecord(1, 1, WdWatchRecord.Kind.CHANGE, 0, 1_000L, 1_000L, focus = focus), hashes).userSurface

    @Test
    fun `the recorder's own tokens decide the user surface`() {
        assertEquals(Probe.YES, userSurface("pkg:devsettings"))
        assertEquals(Probe.NO, userSurface("pkg:other"))
        assertEquals(Probe.UNAVAILABLE, userSurface("pkg:unknown"))
    }

    @Test
    fun `the recorder's own tokens do not depend on the app's hashes`() {
        assertEquals(Probe.YES, userSurface("pkg:devsettings", emptySet()))
        assertEquals(Probe.NO, userSurface("pkg:other", emptySet()))
        assertEquals(Probe.UNAVAILABLE, userSurface("pkg:unknown", emptySet()))
    }

    @Test
    fun `an old record holding a hash judges exactly as it did`() {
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
    fun `the token for the package in front names no package`() {
        val settings = setOf("com.android.settings")
        assertEquals("pkg:devsettings", WdFocusToken.of("com.android.settings", settings))
        assertEquals("pkg:other", WdFocusToken.of("com.bank.app", settings))
        assertEquals("pkg:unknown", WdFocusToken.of("com.android.settings", null))
        for (front in listOf("com.android.settings", "com.bank.app")) {
            for (set in listOf(settings, null)) {
                val token = WdFocusToken.of(front, set)
                assertEquals(token, false, token.contains(front))
            }
        }
    }

    @Test
    fun `a record with a new token round-trips through the file format`() {
        val record = WdWatchRecord(7, 3, WdWatchRecord.Kind.CHANGE, 0, 5_000L, 4_000L, focus = "pkg:devsettings")
        assertEquals(record, WdWatchRecord.parse(record.encode()))
    }
}
