package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
        ourOn: Boolean = false,
    ) = WdEvent(0, ours, refused, wifi, lost, restarted, sinceOn, lastOn, blocker, shutdown, pair, ourOn)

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
        assertEquals("both could be true: asked, never settled as Android's", WirelessDebuggingOffCause.UNKNOWN, cause(off(), roam.copy(userSurface = Probe.YES)))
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
    fun `the off that follows another tool's on is that tool's only when the probe says nobody was at Settings`() {
        assertEquals(WirelessDebuggingOffCause.THIRD_PARTY, cause(off(pair = true), WdEvidence(Probe.NO, Probe.NO, Probe.NO)))
        assertEquals("with no probe answer the pair alone is asked about", WirelessDebuggingOffCause.UNKNOWN, cause(off(pair = true), none))
        assertEquals("a person at Settings turns it into a question", WirelessDebuggingOffCause.UNKNOWN, cause(off(pair = true), WdEvidence(Probe.NO, Probe.NO, Probe.YES)))
    }

    @Test
    fun `an Android cause with the user seen at Settings is asked about, for each cause the probe can check`() {
        for (e in listOf(
            off(lost = true), off(wifi = WifiState.NOT_CONNECTED), off(blocker = true),
            // a timing explanation is as weak: a person at Settings right after our on, or after our adbd restart, may be the one who tapped
            off(refused = true), off(sinceOn = 1_000L, ourOn = true), off(lastOn = false), off(restarted = true),
        )) {
            assertEquals(WirelessDebuggingOffCause.UNKNOWN, cause(e, userInSettings))
        }
        assertTrue(WirelessDebuggingOffCause.UNKNOWN in WdAttribution.PROBED_CAUSES && WirelessDebuggingOffCause.ANDROID_NETWORK_CHANGED in WdAttribution.PROBED_CAUSES)
    }

    @Test
    fun `our own off, a refusal, no Wi-Fi, a lost network, Auto Blocker, a revert and an on-off pair keep their causes`() {
        assertEquals(WirelessDebuggingOffCause.OURS, cause(off(ours = true), userInSettings))
        assertEquals(WirelessDebuggingOffCause.ANDROID_REFUSED, cause(off(refused = true), noneKnown))
        assertEquals(WirelessDebuggingOffCause.ANDROID_NO_WIFI, cause(off(wifi = WifiState.NOT_CONNECTED), noneKnown))
        assertEquals(WirelessDebuggingOffCause.ANDROID_NETWORK_CHANGED, cause(off(lost = true), noneKnown))
        assertEquals(WirelessDebuggingOffCause.ANDROID_AUTO_BLOCKER, cause(off(blocker = true), noneKnown))
        assertEquals(WirelessDebuggingOffCause.AFTER_OUR_ADBD_RESTART, cause(off(restarted = true), none))
        assertEquals(WirelessDebuggingOffCause.ANDROID_REVERTED_AN_ON, cause(off(sinceOn = 1_000L, ourOn = true), noneKnown))
        assertEquals(WirelessDebuggingOffCause.OFF_WHILE_ALREADY_OFF, cause(off(lastOn = false), noneKnown))
        assertEquals("an unanswered probe asks about a coalesced pair", WirelessDebuggingOffCause.UNKNOWN, cause(off(lastOn = false), none))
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
            assertEquals("$settled", UserWdWish.WANTS_ON, WdAttribution.wishAfterSettle(WirelessDebuggingOffCause.UNKNOWN, settled, UserWdWish.WANTS_ON))
        }
    }

    @Test
    fun `the user seen and then an Android explanation at the settle step is asked about, whatever the Android verdict`() {
        for (settled in WirelessDebuggingSettledVerdict.values().filter { it != WirelessDebuggingSettledVerdict.USER }) {
            assertEquals("$settled", UserWdWish.ASKING, WdAttribution.wishAfterSettle(WirelessDebuggingOffCause.USER, settled, UserWdWish.NONE))
            assertEquals("what the user already said stays", UserWdWish.WANTS_OFF, WdAttribution.wishAfterSettle(WirelessDebuggingOffCause.USER, settled, UserWdWish.WANTS_OFF))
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

    @Test
    fun `a third party needs the probe's positive word that the user was not at Settings, an unanswered focus read is unknown`() {
        val toolNoFocus = WdEvidence(Probe.NO, Probe.YES, Probe.UNAVAILABLE)
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, cause(off(), toolNoFocus))
        assertEquals(WdActor.UNKNOWN, WdAttribution.decide(off(), toolNoFocus).actor)
        assertEquals("the same on the on side", WdActor.UNKNOWN, WdAttribution.decide(WdEvent(1, weJustSetIt = false), toolNoFocus).actor)
        assertEquals(WdActor.THIRD_PARTY, WdAttribution.decide(WdEvent(1, weJustSetIt = false), foreignTool).actor)
        assertEquals("the pairing alone, with no focus answer", WirelessDebuggingOffCause.UNKNOWN, cause(off(pair = true), WdEvidence(Probe.NO, Probe.NO, Probe.UNAVAILABLE)))
    }

    @Test
    fun `the user seen at an Android-explained off overrules the settle step unless the system log's own line is there`() {
        val settled = WirelessDebuggingSettledVerdict.ANDROID_WIFI_DROPPED
        assertEquals(UserWdWish.ASKING, WdAttribution.wishAfterSettle(WirelessDebuggingOffCause.UNKNOWN, settled, UserWdWish.NONE, userSeenOverruled = true))
        assertEquals(UserWdWish.NONE, WdAttribution.wishAfterSettle(WirelessDebuggingOffCause.UNKNOWN, settled, UserWdWish.NONE, userSeenOverruled = false))
    }

    @Test
    fun `a quick off after an on that was not ours is asked about, timing alone is not Android's`() {
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, cause(off(sinceOn = 1_000L, ourOn = false), noneKnown))
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, cause(off(sinceOn = 1_000L, ourOn = false), none))
    }

    @Test
    fun `a revert after our own on stands as Android's with no probe answer, and is asked about when the user is seen`() {
        assertEquals(WirelessDebuggingOffCause.ANDROID_REVERTED_AN_ON, cause(off(sinceOn = 1_000L, ourOn = true), none))
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, cause(off(sinceOn = 1_000L, ourOn = true), userInSettings))
    }

    @Test
    fun `the reaction to our own adbd restart is our own side effect, and a person at Settings makes it a question`() {
        assertEquals(WdActor.OURS, WdAttribution.decide(off(restarted = true), none).actor)
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, cause(off(restarted = true), userInSettings))
        assertEquals("with no restart record of ours it is asked about", WirelessDebuggingOffCause.UNKNOWN, cause(off(restarted = false), none))
    }
}
