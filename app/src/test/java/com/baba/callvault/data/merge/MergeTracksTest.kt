/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.net.Uri
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.merge.MergeService.Outcome
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.StorageRouter
import com.baba.callvault.ui.common.RunStop
import com.baba.callvault.ui.common.UnMergeResume
import io.mockk.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FileDescriptor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MergeTracksTest : MergeHarness() {

    @Test fun distinguishTracks() = runBlocking<Unit> {
        val j = merge(partA,partB)
        unmockkObject(MergeFormat)
        val extractor = mockk<android.media.MediaExtractor>()
        every { extractor.trackCount } returns 2
        every { extractor.getTrackFormat(0) } returns android.media.MediaFormat.createAudioFormat("audio/mp4a-latm",48000,2)
        every { extractor.getTrackFormat(1) } returns android.media.MediaFormat.createAudioFormat("audio/opus",48000,1)
        try {
            MergeFormat.audioTrackOf(extractor)
            fail("two tracks")
        } catch (e: MergeFormat.Incompatible) { assertEquals(MergeFailure.MULTIPLE_TRACKS,e.failure) }
        every { extractor.trackCount } returns 1
        assertEquals(0,MergeFormat.audioTrackOf(extractor))
        mockkObject(MergeFormat)
        every { MergeFormat.frameCount(any()) } throws MergeFormat.Incompatible(MergeFailure.MULTIPLE_TRACKS,"tracks")
        assertEquals(Outcome.Refused(MergeFailure.MULTIPLE_TRACKS),MergeService.unMerge(context,j))
        assertEquals(Outcome.Refused(MergeFailure.MULTIPLE_TRACKS),MergeService.merge(context,j,listOf(partC)))
        assertEquals(1,published.size)
    }

}
