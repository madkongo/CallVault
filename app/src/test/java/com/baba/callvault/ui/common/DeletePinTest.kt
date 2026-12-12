/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.DeleteScope
import com.baba.callvault.data.recordings.FileFingerprint
import com.baba.callvault.data.recordings.PinnedCopyResolver
import com.baba.callvault.data.recordings.PinnedCopyResolver.CopyPin
import com.baba.callvault.data.recordings.PinnedCopyResolver.Resolution
import com.baba.callvault.data.recordings.RecordingDeleter.CopyKind
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingSource
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.system.storage.DocState
import com.baba.callvault.system.storage.DriveCopyProtocol
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * N2-026, H2 and R2-M2 (G11-A §2.2): a single-recording delete is pinned to the copies it opened with; any change asks
 * again, and one side of a two-copy row is resolved before anything is deleted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeletePinTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "20261127_121212.000+0200_in_0501111111.ogg"
    private val dev = "content://dev/tree/d/document/d%2F$name"
    private val drv = "content://drv/tree/r/document/r%2F$name"
    private val originalIo = PinnedCopyResolver.io

    private fun item(source: RecordingSource, devSize: Long? = 100L, drvSize: Long? = 200L) = RecordingItem(
        uri = (if (source == RecordingSource.DRIVE) drv else dev).toUri(), displayName = name, sizeBytes = devSize ?: 0L,
        lastModified = 1L, direction = null, displayDate = null, startedAtMillis = null, number = null, source = source,
        localUri = dev.toUri().takeIf { source != RecordingSource.DRIVE }, driveUri = drv.toUri().takeIf { source != RecordingSource.LOCAL },
        localSizeBytes = devSize.takeIf { source != RecordingSource.DRIVE }, driveSizeBytes = drvSize.takeIf { source != RecordingSource.LOCAL },
    )

    @After
    fun tearDown() = runBlocking {
        PinnedCopyResolver.io = originalIo
        RecordingDatabase.get(context).recordingDao().deleteByName(name)
    }

    // ---- the pin ----

    @Test
    fun `open BOTH, choose DEVICE, the row re-emits DRIVE-only - Delete does nothing and the dialog asks again`() {
        val chosen = DeleteDialogState.opened(item(RecordingSource.BOTH)).copy(scope = DeleteScope.DEVICE)
        val live = item(RecordingSource.DRIVE)
        assertEquals(DeleteAction.Nothing, DeleteAction.of(chosen, live))
        val shown = DeleteDialogState.settle(chosen, live)
        assertTrue(shown.reasked)
        assertNull("no option pre-selected", shown.scope)
        // r2: the re-asked dialog is the plain one-copy one, whose Delete acts on that copy (through the resolver).
        assertEquals(DeleteAction.PinnedCopy(CopyKind.DRIVE, CopyPin(drv, 200L)), DeleteAction.of(shown, live))
    }

    @Test
    fun `a LOCAL row that becomes BOTH while open - asks again, never deletes the new backup silently`() {
        val opened = DeleteDialogState.opened(item(RecordingSource.LOCAL))
        val live = item(RecordingSource.BOTH)
        assertEquals(DeleteAction.Nothing, DeleteAction.of(opened, live))
        assertTrue(DeleteDialogState.settle(opened, live).reasked)
    }

    @Test
    fun `r2 - BOTH drops to one copy - the re-asked plain dialog's Delete acts on that copy, through the resolver`() {
        val chosen = DeleteDialogState.opened(item(RecordingSource.BOTH)).copy(scope = DeleteScope.DEVICE)
        val live = item(RecordingSource.DRIVE)
        val shown = DeleteDialogState.settle(chosen, live)
        assertTrue(shown.reasked)
        assertEquals(DeleteAction.PinnedCopy(CopyKind.DRIVE, CopyPin(drv, 200L)), DeleteAction.of(shown, live))
    }

    @Test
    fun `r2 M4 - a stale one-copy URI is resolved in its own folder, never read as gone`() = runBlocking {
        seedRow()
        val moved = "content://dev/tree/d/document/d%2Fmoved".toUri()
        PinnedCopyResolver.io = FakeIo(DocState.MISSING, null, DriveCopyProtocol.Listing(listOf(name), listOf(moved), listOf(100L)))
        val action = DeleteAction.of(DeleteDialogState.opened(item(RecordingSource.LOCAL)), item(RecordingSource.LOCAL)) as DeleteAction.PinnedCopy
        assertEquals(Resolution.Resolved(moved), PinnedCopyResolver.resolve(context, name, action.kind, action.pin))
        PinnedCopyResolver.io = FakeIo(DocState.MISSING, null, DriveCopyProtocol.Listing(emptyList(), emptyList(), emptyList()))
        assertEquals(Resolution.Unknown, PinnedCopyResolver.resolve(context, name, action.kind, action.pin))
    }

    @Test
    fun `557 - the search by name and size runs first, and a copy proven gone is used only when the listing found nothing`() = runBlocking {
        seedRow()
        val moved = "content://dev/tree/d/document/d%2Fmoved".toUri()
        val pin = CopyPin(dev, 100L)
        PinnedCopyResolver.io = FakeIo(DocState.MISSING, null, DriveCopyProtocol.Listing(listOf(name), listOf(moved), listOf(100L)), gone = true)
        assertEquals("a moved copy wins over 'gone'", Resolution.Resolved(moved), PinnedCopyResolver.resolve(context, name, CopyKind.DEVICE, pin))
        PinnedCopyResolver.io = FakeIo(DocState.MISSING, null, null, gone = true)
        assertEquals("no listing: never gone", Resolution.Unknown, PinnedCopyResolver.resolve(context, name, CopyKind.DEVICE, pin))
        PinnedCopyResolver.io = FakeIo(DocState.MISSING, null, DriveCopyProtocol.Listing(emptyList(), emptyList(), emptyList()), gone = true)
        assertEquals(Resolution.Resolved(dev.toUri()), PinnedCopyResolver.resolve(context, name, CopyKind.DEVICE, pin))
    }

    @Test
    fun `r2 L3 - a pin with no stored size resolves when its URI reads present`() = runBlocking {
        seedRow()
        PinnedCopyResolver.io = FakeIo(DocState.PRESENT, 100L, null)
        assertEquals(Resolution.Resolved(dev.toUri()), PinnedCopyResolver.resolve(context, name, CopyKind.DEVICE, CopyPin(dev, null)))
        PinnedCopyResolver.io = FakeIo(DocState.MISSING, null, null)
        assertEquals(Resolution.Unknown, PinnedCopyResolver.resolve(context, name, CopyKind.DEVICE, CopyPin(dev, null)))
    }

    @Test
    fun `a size change asks again`() {
        val opened = DeleteDialogState.opened(item(RecordingSource.BOTH))
        assertTrue(DeleteDialogState.settle(opened, item(RecordingSource.BOTH, drvSize = 999L)).reasked)
    }

    @Test
    fun `equal - the choice acts on exactly the pinned copy`() {
        val chosen = DeleteDialogState.opened(item(RecordingSource.BOTH)).copy(scope = DeleteScope.DEVICE)
        assertEquals(DeleteAction.PinnedCopy(CopyKind.DEVICE, CopyPin(dev, 100L)), DeleteAction.of(chosen, item(RecordingSource.BOTH)))
        // r2 M4: the plain one-copy dialog goes through the resolver too, never a bare URI.
        assertEquals(DeleteAction.PinnedCopy(CopyKind.DEVICE, CopyPin(dev, 100L)), DeleteAction.of(DeleteDialogState.opened(item(RecordingSource.LOCAL)), item(RecordingSource.LOCAL)))
    }

    @Test
    fun `R2-M2 - BOTH unchanged with both chosen goes through the name walk`() {
        assertEquals(DeleteAction.WholeRecording, DeleteAction.of(DeleteDialogState.opened(item(RecordingSource.BOTH)), item(RecordingSource.BOTH)))
    }

    @Test
    fun `the row is gone - nothing`() {
        assertEquals(DeleteAction.Nothing, DeleteAction.of(DeleteDialogState.opened(item(RecordingSource.BOTH)), null))
    }

    @Test
    fun `a saved pin that cannot be read back asks again`() {
        val restored = decodeDeleteDialogState(listOf("garbage"))
        assertEquals(DeleteAction.Nothing, DeleteAction.of(restored, item(RecordingSource.BOTH)))
        assertTrue(DeleteDialogState.settle(restored, item(RecordingSource.BOTH)).reasked)
        val chosen = DeleteDialogState.opened(item(RecordingSource.BOTH)).copy(scope = DeleteScope.DRIVE)
        assertEquals(chosen, decodeDeleteDialogState(DeleteDialogStateSaver.run { androidx.compose.runtime.saveable.SaverScope { true }.save(chosen) }))
    }

    // ---- the resolver ----

    private class FakeIo(
        val state: DocState, val size: Long?, val listing: DriveCopyProtocol.Listing?, val keys: Map<Uri, String> = emptyMap(),
        val gone: Boolean = false,
    ) : PinnedCopyResolver.Io {
        override fun deviceCopyGone(context: Context, uri: Uri, name: String) = gone
        override fun state(context: Context, uri: Uri) = state
        override fun size(context: Context, uri: Uri) = size
        override fun list(context: Context, folder: Uri) = listing
        override fun contentKey(context: Context, uri: Uri, size: Long, modifiedMs: Long) = keys[uri]
    }

    private fun seedRow(fingerprint: String? = null) = runBlocking {
        AppPreferences(context).setRecordingFolderUri("content://dev/tree/d".toUri())
        RecordingDatabase.get(context).recordingDao().upsert(
            RecordingEntry(name, localUri = dev, driveUri = drv, localSizeBytes = 100L, driveSizeBytes = 200L, lastModified = 1L, fingerprint = fingerprint, origin = RecordingOrigin.RECORDED),
        )
    }

    private fun resolve() = runBlocking { PinnedCopyResolver.resolve(context, name, CopyKind.DEVICE, CopyPin(dev, 100L)) }

    @Test
    fun `the pinned URI reads present with its size - that file`() {
        seedRow()
        PinnedCopyResolver.io = FakeIo(DocState.PRESENT, 100L, null)
        assertEquals(Resolution.Resolved(dev.toUri()), resolve())
    }

    @Test
    fun `R2-M2 - a stale pinned device copy resolved by size and fingerprint, and the row re-pointed`() = runBlocking {
        val fp = FileFingerprint.compute(100L, 1L) { _, n -> ByteArray(n) { 7 } }
        seedRow(fingerprint = "v1:100:1:${fp.contentKey().substringAfterLast(':')}")
        val moved = "content://dev/tree/d/document/d%2Fmoved".toUri()
        val twin = "content://dev/tree/d/document/d%2Ftwin".toUri()
        PinnedCopyResolver.io = FakeIo(
            DocState.MISSING, null,
            DriveCopyProtocol.Listing(listOf(name, name), listOf(moved, twin), listOf(100L, 100L)),
            keys = mapOf(moved to fp.contentKey(), twin to "v1:100:other"),
        )
        assertEquals(Resolution.Resolved(moved), resolve())
        assertEquals(moved.toString(), RecordingDatabase.get(context).recordingDao().findByName(name)?.localUri)
    }

    @Test
    fun `no candidate, two candidates, or a failed listing - UNKNOWN, nothing deleted`() {
        seedRow()
        val a = "content://dev/tree/d/document/d%2Fa".toUri()
        val b = "content://dev/tree/d/document/d%2Fb".toUri()
        PinnedCopyResolver.io = FakeIo(DocState.MISSING, null, DriveCopyProtocol.Listing(emptyList(), emptyList(), emptyList()))
        assertEquals(Resolution.Unknown, resolve())
        PinnedCopyResolver.io = FakeIo(DocState.UNKNOWN, null, DriveCopyProtocol.Listing(listOf(name, name), listOf(a, b), listOf(100L, 100L)))
        assertEquals(Resolution.Unknown, resolve())
        PinnedCopyResolver.io = FakeIo(DocState.MISSING, null, null)
        assertEquals(Resolution.Unknown, resolve())
        assertEquals("the row is untouched", dev, runBlocking { RecordingDatabase.get(context).recordingDao().findByName(name)?.localUri })
    }
}
