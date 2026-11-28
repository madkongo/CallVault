/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.ChannelMap
import com.baba.callvault.system.interop.BcrMetadata
import com.baba.callvault.system.storage.DriveCopyProtocol
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.transcription.RenameForwarding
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
 * G10 §11 Summaries (D) `SpeakerMapForTest` (§6.4, #320, review G10-D r1 M2/M3): speaker names per call family. An app call is
 * "you on channel A" by construction, whatever the carrier map says; a Swap acts on one family; a carrier name's family comes
 * from the LOCAL mark written at call end, so no display lists the folder; the details file is only a bounded fallback, at
 * most one listing per batch, and never read while details files are off.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeakerMapForTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs get() = AppPreferences(context)
    private var listings = 0
    private val folder = Uri.parse("content://tree/recordings")

    @Before
    fun setUp() {
        reset()
        // The carrier layout on this phone is the other way round (A is the far party).
        prefs.setSpeakerMapOverride(ChannelMap.A_IS_FAR.key)
        prefs.setRecordingFolderUri(folder)
        CallFamily.listFolder = { _, _ -> listings++; DriveCopyProtocol.Listing(emptyList(), emptyList(), emptyList()) }
    }

    @After
    fun tearDown() = reset()

    private fun reset() {
        CallFamily.resetForTest()
        CallFamilyMarks.clearForTest(context)
        context.getSharedPreferences(RenameForwarding.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        prefs.setSpeakerMapOverride(null)
        prefs.setSpeakerMapOverrideApp(null)
        prefs.setWriteMetadataFileEnabled(false)
        prefs.setRecordingFolderUri(null)
    }

    @Test
    fun `an app call is labelled you-on-A, never through the carrier map`() = runBlocking {
        assertEquals(ChannelMap.B_IS_FAR, SpeakerTurnsRepository.mapFor(context, APP_CALL))
        assertEquals(ChannelMap.A_IS_FAR, SpeakerTurnsRepository.mapFor(context, CARRIER_CALL))
        assertEquals("a display listed the folder", 0, listings)
    }

    @Test
    fun `a Swap on an app call moves the app family only`() = runBlocking {
        prefs.setSpeakerMapOverrideApp(ChannelMap.A_IS_FAR.key)
        prefs.setSpeakerMapOverride(ChannelMap.B_IS_FAR.key)

        assertEquals(ChannelMap.A_IS_FAR, SpeakerTurnsRepository.mapFor(context, APP_CALL))
        assertEquals(ChannelMap.B_IS_FAR, SpeakerTurnsRepository.mapFor(context, CARRIER_CALL))
    }

    @Test
    fun `the local mark labels a Wi-Fi Calling mix as an app call, with details files off and no listing`() = runBlocking {
        CallFamilyMarks.record(context, CARRIER_CALL, appCallMix = true)
        CallFamilyMarks.record(context, OTHER_CARRIER, appCallMix = false)

        assertEquals(ChannelMap.B_IS_FAR, SpeakerTurnsRepository.mapFor(context, CARRIER_CALL))
        assertEquals(ChannelMap.A_IS_FAR, SpeakerTurnsRepository.mapFor(context, OTHER_CARRIER))
        assertEquals(0, listings)
    }

    @Test
    fun `the mark is found under the name the call had before a rename`() = runBlocking {
        CallFamilyMarks.record(context, CARRIER_CALL, appCallMix = true)
        RenameForwarding.commit(context, CARRIER_CALL, "Ann renamed.ogg")

        assertEquals(CallFamily.Family.APP, CallFamily.of(context, "Ann renamed.ogg"))
    }

    @Test
    fun `with details files on and no marks, a share of three calls lists the folder once`() = runBlocking {
        prefs.setWriteMetadataFileEnabled(true)
        val json = Uri.parse("content://tree/recordings/one.json")
        CallFamily.listFolder = { _, _ ->
            listings++
            DriveCopyProtocol.Listing(listOf("Ann_in_20261128_101500.json"), listOf(json), listOf(10L))
        }
        CallFamily.readFile = { _, _ -> BcrMetadata.build(input(appCallMix = true)) }
        val batch = CallFamily.Resolver(context)

        val families = listOf(CARRIER_CALL, OTHER_CARRIER, "Cat_out_20261128_111500.ogg").map { batch.of(it) }

        assertEquals(listOf(CallFamily.Family.APP, CallFamily.Family.CARRIER, CallFamily.Family.CARRIER), families)
        assertEquals(1, listings)
    }

    @Test
    fun `a details file that cannot be read in time gives neutral labels, never a stored guess`() = runBlocking {
        prefs.setWriteMetadataFileEnabled(true)
        CallFamily.listFolder = { _, _ -> listings++; null }

        assertEquals(ChannelMap.UNKNOWN, SpeakerTurnsRepository.mapFor(context, CARRIER_CALL))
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
        const val OTHER_CARRIER = "Bob_out_20261128_103000.ogg"
    }
}
