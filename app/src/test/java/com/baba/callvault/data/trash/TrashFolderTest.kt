/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #539 part A: the phone trash folder, through the real DocumentsContract calls against a provider with real folders. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TrashFolderTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val p = TrashTestProvider
    private val name = "20240101_101010.000+0200_in_0501111111.ogg"
    private val trashId = "dev/${TrashFolder.NAME}"

    @Before
    fun setUp() {
        p.reset()
        Robolectric.setupContentProvider(TrashTestProvider::class.java, TrashTestProvider.AUTHORITY)
        p.files["dev/$name"] = TrashTestProvider.Doc(100L, 1_000L)
    }

    @Test
    fun `ensure makes the folder with a nomedia inside, once`() = runBlocking {
        val first = TrashFolder.ensure(context, p.tree("dev"))
        val second = TrashFolder.ensure(context, p.tree("dev"))

        assertEquals(p.uri(trashId), first)
        assertEquals("the second call finds the folder, it does not make another", first, second)
        assertEquals(setOf("dev", "drive", trashId), p.dirs.toSet())
        assertTrue(p.files.containsKey("$trashId/${TrashFolder.NOMEDIA}"))
    }

    @Test
    fun `a tree that cannot be written gives no folder, so the caller marks in place`() = runBlocking {
        p.refuseCreate += "dev"

        assertNull(TrashFolder.ensure(context, p.tree("dev")))
    }

    @Test
    fun `a tree that cannot be listed makes no folder, never a second one beside a folder it could not see`() = runBlocking {
        p.failChildren += "dev"

        assertNull(TrashFolder.ensure(context, p.tree("dev")))
        assertEquals(setOf("dev", "drive"), p.dirs.toSet())
    }

    @Test
    fun `moveIn moves on the same provider, and moveOut puts it back`() = runBlocking {
        val folder = TrashFolder.ensure(context, p.tree("dev"))!!

        val moved = TrashFolder.moveIn(context, p.uri("dev/$name"), p.uri("dev"), folder)

        assertEquals(TrashFolder.MoveResult.Moved(p.uri("$trashId/$name")), moved)
        assertTrue(p.files.containsKey("$trashId/$name"))
        val back = TrashFolder.moveOut(context, p.uri("$trashId/$name"), folder, p.uri("dev"))
        assertEquals(TrashFolder.MoveResult.Moved(p.uri("dev/$name")), back)
        assertEquals("never a copy: one file all along", listOf("dev/$name"), p.files.keys.filter { it.endsWith(name) })
    }

    @Test
    fun `a provider without move marks in place and never copies`() = runBlocking {
        val folder = TrashFolder.ensure(context, p.tree("dev"))!!
        p.noMoveRoots += "dev"

        val moved = TrashFolder.moveIn(context, p.uri("dev/$name"), p.uri("dev"), folder)

        assertEquals(TrashFolder.MoveResult.MarkInPlace, moved)
        assertEquals(listOf("dev/$name"), p.files.keys.filter { it.endsWith(name) })
        assertTrue("no move was even tried", p.moves.isEmpty())
    }

    @Test
    fun `a refused move marks in place`() = runBlocking {
        val folder = TrashFolder.ensure(context, p.tree("dev"))!!
        p.refuseMove += "dev/$name"

        assertEquals(TrashFolder.MoveResult.MarkInPlace, TrashFolder.moveIn(context, p.uri("dev/$name"), p.uri("dev"), folder))
        assertTrue(p.files.containsKey("dev/$name"))
    }

    @Test
    fun `a file of the same name already in the trash folder is never moved over`() = runBlocking {
        val folder = TrashFolder.ensure(context, p.tree("dev"))!!
        p.files["$trashId/$name"] = TrashTestProvider.Doc(50L, 9L)

        assertEquals(TrashFolder.MoveResult.MarkInPlace, TrashFolder.moveIn(context, p.uri("dev/$name"), p.uri("dev"), folder))
        assertEquals(TrashTestProvider.Doc(50L, 9L), p.files["$trashId/$name"])
    }

    @Test
    fun `moveOut never lands on a file of the same name in the library folder`() = runBlocking {
        val folder = TrashFolder.ensure(context, p.tree("dev"))!!
        TrashFolder.moveIn(context, p.uri("dev/$name"), p.uri("dev"), folder)
        p.files["dev/$name"] = TrashTestProvider.Doc(7L, 7L)

        assertEquals(TrashFolder.MoveResult.MarkInPlace, TrashFolder.moveOut(context, p.uri("$trashId/$name"), folder, p.uri("dev")))
        assertNotNull(p.files["$trashId/$name"])
    }

    @Test
    fun `a document the provider cannot answer for is unknown, nothing moves`() = runBlocking {
        val folder = TrashFolder.ensure(context, p.tree("dev"))!!
        p.failQuery += "dev/$name"

        assertEquals(TrashFolder.MoveResult.Unknown, TrashFolder.moveIn(context, p.uri("dev/$name"), p.uri("dev"), folder))
        assertTrue(p.moves.isEmpty())
    }
}
