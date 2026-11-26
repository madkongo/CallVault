package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G04-A (BabApps #434): who changed the switch is decided by positive evidence only. "The user" is never what is left over.
 * Pure: every cause of the design table, and the cases the review named (roam, no evidence, the Shizuku on/off pair, shutdown at settle).
 */
class WdAttributionTest {
    private val none = WdEvidence.ABSENT
    private val noneKnown = WdEvidence(Probe.NO, Probe.NO, Probe.NO)
    private val userInSettings = WdEvidence(Probe.UNAVAILABLE, Probe.NO, Probe.YES)
    private val roam = WdEvidence(Probe.YES, Probe.NO, Probe.NO)
    private val foreignTool = WdEvidence(Probe.NO, Probe.YES, Probe.NO)

    private fun off(
        ours: Boolean = false, refused: Boolean = false, wifi: WifiState = WifiState.CONNECTED, lost: Boolean = false, restarted: Boolean = false,
        sinceOn: Long? = null, lastOn: Boolean? = true, blocker: Boolean = false, shutdown: Boolean = false, pair: Boolean = false,
    ) = WdEvent(0, ours, refused, wifi, lost, restarted, sinceOn, lastOn, blocker, shutdown, pair)

    private fun cause(e: WdEvent, ev: WdEvidence) = WdAttribution.decide(e, ev).offCause

    @Test
    fun `an off nothing explains is unknown, never the user's`() {
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, cause(off(), none))
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, cause(off(), noneKnown))
        assertEquals(WdActor.UNKNOWN, WdAttribution.decide(off(), none).actor)
    }

    @Test
    fun `an off with the user in front of Settings is the user's`() {
        assertEquals(WirelessDebuggingOffCause.USER, cause(off(), userInSettings))
        assertEquals(WdActor.USER, WdAttribution.decide(off(), userInSettings).actor)
    }

    @Test
    fun `a mesh roam is Android's, even with the user in front of Settings`() {
        assertEquals(WirelessDebuggingOffCause.ANDROID_NETWORK_CHANGED, cause(off(), roam))
        assertEquals(WirelessDebuggingOffCause.ANDROID_NETWORK_CHANGED, cause(off(), roam.copy(userSurface = Probe.YES)))
        assertEquals(WdActor.ANDROID, WdAttribution.decide(off(), roam).actor)
    }

    @Test
    fun `a foreign tool is neither the user nor us`() {
        assertEquals(WirelessDebuggingOffCause.THIRD_PARTY, cause(off(), foreignTool))
        assertEquals(WdActor.THIRD_PARTY, WdAttribution.decide(off(), foreignTool).actor)
    }

    @Test
    fun `a tool and the user at once is asked about, not guessed`() {
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, cause(off(), WdEvidence(Probe.NO, Probe.YES, Probe.YES)))
    }

    @Test
    fun `the off that follows another tool's on is that tool's, the Shizuku pair`() {
        assertEquals(WirelessDebuggingOffCause.THIRD_PARTY, cause(off(pair = true), none))
        // A person in front of Settings at that moment turns it into a question.
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, cause(off(pair = true), WdEvidence(Probe.NO, Probe.NO, Probe.YES)))
    }

    @Test
    fun `our own off, a refusal, no Wi-Fi, a lost network, Auto Blocker, a revert and an on-off pair keep their causes`() {
        assertEquals(WirelessDebuggingOffCause.OURS, cause(off(ours = true), userInSettings))
        assertEquals(WirelessDebuggingOffCause.ANDROID_REFUSED, cause(off(refused = true), userInSettings))
        assertEquals(WirelessDebuggingOffCause.ANDROID_NO_WIFI, cause(off(wifi = WifiState.NOT_CONNECTED), userInSettings))
        assertEquals(WirelessDebuggingOffCause.ANDROID_NETWORK_CHANGED, cause(off(lost = true), userInSettings))
        assertEquals(WirelessDebuggingOffCause.ANDROID_AUTO_BLOCKER, cause(off(blocker = true), userInSettings))
        assertEquals(WirelessDebuggingOffCause.AFTER_OUR_ADBD_RESTART, cause(off(restarted = true), none))
        assertEquals(WirelessDebuggingOffCause.ANDROID_REVERTED_AN_ON, cause(off(sinceOn = 1_000L), userInSettings))
        assertEquals(WirelessDebuggingOffCause.OFF_WHILE_ALREADY_OFF, cause(off(lastOn = false), userInSettings))
        assertEquals(WirelessDebuggingOffCause.ANDROID_SHUTDOWN, cause(off(shutdown = true), userInSettings))
    }

    @Test
    fun `an on is ours, a foreign tool's, the user's or unknown`() {
        val on = WdEvent(1, weJustSetIt = false)
        assertEquals(WdActor.OURS, WdAttribution.decide(on.copy(weJustSetIt = true), foreignTool).actor)
        assertEquals(WdActor.THIRD_PARTY, WdAttribution.decide(on, foreignTool).actor)
        assertEquals(WdActor.USER, WdAttribution.decide(on, userInSettings).actor)
        assertEquals(WdActor.UNKNOWN, WdAttribution.decide(on, none).actor)
        assertEquals("a tool and a person at once", WdActor.UNKNOWN, WdAttribution.decide(on, WdEvidence(Probe.NO, Probe.YES, Probe.YES)).actor)
    }

    @Test
    fun `only the user's own on moves the wish`() {
        for (actor in WdActor.values()) {
            val expected = if (actor == WdActor.USER) UserWdWish.WANTS_ON else UserWdWish.WANTS_OFF
            assertEquals(actor.name, expected, WdAttribution.wishAfterOn(actor, UserWdWish.WANTS_OFF))
        }
    }

    @Test
    fun `a settled off is the user's only with evidence, otherwise it is a question`() {
        val user = WirelessDebuggingSettledVerdict.USER
        assertEquals(UserWdWish.WANTS_OFF, WdAttribution.wishAfterSettle(WirelessDebuggingOffCause.USER, user, UserWdWish.NONE))
        assertEquals(UserWdWish.ASKING, WdAttribution.wishAfterSettle(WirelessDebuggingOffCause.UNKNOWN, user, UserWdWish.NONE))
        assertEquals(UserWdWish.ASKING, WdAttribution.wishAfterSettle(WirelessDebuggingOffCause.UNKNOWN, user, UserWdWish.WANTS_ON))
        assertEquals("what the user already said stays", UserWdWish.WANTS_OFF, WdAttribution.wishAfterSettle(WirelessDebuggingOffCause.UNKNOWN, user, UserWdWish.WANTS_OFF))
    }

    @Test
    fun `a settled off that Android explains never moves the wish`() {
        for (settled in WirelessDebuggingSettledVerdict.values().filter { it != WirelessDebuggingSettledVerdict.USER }) {
            for (pending in listOf(WirelessDebuggingOffCause.USER, WirelessDebuggingOffCause.UNKNOWN)) {
                assertEquals("$settled/$pending", UserWdWish.WANTS_ON, WdAttribution.wishAfterSettle(pending, settled, UserWdWish.WANTS_ON))
            }
        }
    }

    @Test
    fun `the settle step puts a shutdown first`() {
        val v = WirelessDebuggingSettledVerdict.of(
            identityAtOff = "a", identityNow = "a", wifiNow = WifiState.CONNECTED, wifiLostInWindow = false, shutdownOpenNow = true,
        )
        assertEquals(WirelessDebuggingSettledVerdict.ANDROID_SHUTDOWN, v)
        assertEquals(WirelessDebuggingSettledVerdict.USER, WirelessDebuggingSettledVerdict.of("a", "a", WifiState.CONNECTED, false))
    }

    @Test
    fun `the old default is gone, no flag means unknown`() {
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, WirelessDebuggingOffCause.of(weJustTurnedItOff = false, weJustTurnedItOn = false, wifi = WifiState.CONNECTED))
    }
}
