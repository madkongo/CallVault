/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.ChannelMap
import com.baba.callvault.system.interop.BcrMetadata
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 Summaries (D) `SpeakerMapForTest` (§6.4, #320): speaker names per call family. An app call is "you on channel A" by
 * construction, whatever the carrier map says; a Swap acts on the family of the transcript on screen; a carrier name marked as
 * an app-call mix in its details file is the app family.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeakerMapForTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs get() = AppPreferences(context)

    @Before
    fun setUp() {
        CallFamily.resetForTest()
        prefs.setSpeakerMapOverride(null)
        prefs.setSpeakerMapOverrideApp(null)
        // The carrier layout on this phone is the other way round (A is the far party).
        prefs.setSpeakerMapOverride(ChannelMap.A_IS_FAR.key)
        CallFamily.mixMarker = { _, _ -> null }
    }

    @After
    fun tearDown() {
        prefs.setSpeakerMapOverride(null)
        prefs.setSpeakerMapOverrideApp(null)
        CallFamily.resetForTest()
    }

    @Test
    fun `an app call is labelled you-on-A, never through the carrier map`() = runBlocking {
        assertEquals(ChannelMap.B_IS_FAR, SpeakerTurnsRepository.mapFor(context, APP_CALL))
        assertEquals(ChannelMap.A_IS_FAR, SpeakerTurnsRepository.mapFor(context, CARRIER_CALL))
    }

    @Test
    fun `a Swap on an app call moves the app family only`() = runBlocking {
        prefs.setSpeakerMapOverrideApp(ChannelMap.A_IS_FAR.key)
        prefs.setSpeakerMapOverride(ChannelMap.B_IS_FAR.key)

        assertEquals(ChannelMap.A_IS_FAR, SpeakerTurnsRepository.mapFor(context, APP_CALL))
        assertEquals(ChannelMap.B_IS_FAR, SpeakerTurnsRepository.mapFor(context, CARRIER_CALL))
    }

    @Test
    fun `a carrier name marked as an app-call mix is the app family, unmarked or unreadable stays carrier`() = runBlocking {
        CallFamily.mixMarker = { _, _ -> true }
        assertEquals(ChannelMap.B_IS_FAR, SpeakerTurnsRepository.mapFor(context, CARRIER_CALL))
        CallFamily.mixMarker = { _, _ -> false }
        assertEquals(ChannelMap.A_IS_FAR, SpeakerTurnsRepository.mapFor(context, CARRIER_CALL))
        CallFamily.mixMarker = { _, _ -> null }
        assertEquals(ChannelMap.A_IS_FAR, SpeakerTurnsRepository.mapFor(context, CARRIER_CALL))
    }

    @Test
    fun `the details file carries the mix marker and reads it back`() {
        val json = BcrMetadata.build(input(appCallMix = true))
        assertEquals(true, JSONObject(json).getJSONObject("callvault").getBoolean("app_call_mix"))
        assertEquals(true, BcrMetadata.appCallMixOf(json))
        // A file written before the marker existed: the carrier family (Swap corrects such a mix recording).
        assertEquals(false, BcrMetadata.appCallMixOf(BcrMetadata.build(input(appCallMix = null))))
        assertNull(BcrMetadata.appCallMixOf("not json"))
    }

    private fun input(appCallMix: Boolean?) = BcrMetadata.Input(
        timestampUnixMs = 1L, packageName = "com.android.phone", direction = "in", phoneNumber = null, contactName = null,
        formatType = "OGG/Opus", mimeTypeContainer = "audio/ogg", mimeTypeAudio = "audio/opus", parameterType = "bitrate",
        parameter = 32000, sampleRate = null, channelCount = 2, durationSecsEncoded = null, nearChannel = "A", appCallMix = appCallMix,
    )

    private companion object {
        const val APP_CALL = "Ann_voip-whatsapp_20261128_101500.ogg"
        const val CARRIER_CALL = "Ann_in_20261128_101500.ogg"
    }
}
