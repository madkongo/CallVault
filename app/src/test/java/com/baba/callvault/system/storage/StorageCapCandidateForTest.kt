package com.baba.callvault.system.storage

import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.RecordingEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #426: the one place sweep and unstar check build cap candidates. */
class StorageCapCandidateForTest {

    private val template = AppPreferences.DefaultsValue.FILE_NAME_TEMPLATE
    private val ours = "20260804_101010.123+0300_in_5551234.ogg"

    private fun entry(name: String = ours, local: String? = "content://d/x", size: Long? = 10L, drive: String? = null, driveSize: Long? = null, origin: RecordingOrigin = RecordingOrigin.RECORDED) =
        RecordingEntry(displayName = name, localUri = local, driveUri = drive, localSizeBytes = size, driveSizeBytes = driveSize, lastModified = 5L, origin = origin,
            // Round 4 (Q36): a "proven" Drive copy carries strong evidence for its size; a listed size alone never counts.
            driveEvidenceUri = drive, driveEvidenceSize = driveSize, driveEvidenceKind = driveSize?.let { DriveEvidence.PROOF }, driveEvidenceMtime = driveSize?.let { 77L })

    private fun cand(e: RecordingEntry, fav: Boolean = false, target: StorageTarget = StorageTarget.LOCAL, merged: Set<String> = emptySet()) =
        StorageCapPolicy.candidateFor(e, fav, target, template, merged)

    @Test fun `no device copy is not a candidate`() = assertNull(cand(entry(local = null)))

    @Test fun `an unmeasured size is not a candidate`() = assertNull(cand(entry(size = null)))

    @Test fun `a plain call carries no protection flag and its fields`() {
        val c = cand(entry())!!
        assertEquals(ours, c.displayName)
        assertEquals(10L, c.sizeBytes)
        assertEquals(5L, c.lastModified)
        assertFalse(c.isFavourite || c.isImported || c.isOnlyCopy || c.isForeign)
    }

    @Test fun `favourite flag is passed through`() = assertTrue(cand(entry(), fav = true)!!.isFavourite)

    @Test fun `an import is flagged imported`() =
        assertTrue(cand(entry(name = "20260804_101010.123+0300_import_Standup.m4a"))!!.isImported)

    @Test fun `Both target with an unproven Drive copy is only-copy, proven is not`() {
        assertTrue(cand(entry(drive = "content://drv/x", driveSize = null), target = StorageTarget.BOTH)!!.isOnlyCopy)
        assertFalse(cand(entry(drive = "content://drv/x", driveSize = 10L), target = StorageTarget.BOTH)!!.isOnlyCopy)
    }

    @Test fun `a file nobody proved CallVault wrote is foreign unless it is a merge output`() {
        assertTrue(cand(entry(name = "album.mp3", origin = RecordingOrigin.FOUND))!!.isForeign)
        assertFalse(cand(entry(name = "album.mp3", origin = RecordingOrigin.FOUND), merged = setOf("album.mp3"))!!.isForeign)
    }

    @Test fun `a file CallVault wrote is never foreign, whatever its name (BabApps #157)`() =
        assertFalse(cand(entry(name = "album.mp3", origin = RecordingOrigin.RECORDED))!!.isForeign)

    @Test fun `a found file with a CallVault-looking name is still foreign (BabApps #157)`() =
        assertTrue(cand(entry(origin = RecordingOrigin.FOUND))!!.isForeign)
}
