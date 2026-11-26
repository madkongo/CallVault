package com.baba.callvault.data.recordings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** BabApps #426: one name looked up in a folder's child listing; the filtering is in code because many providers ignore a selection. */
class FolderLookupTest {
    private val rows = listOf("a.ogg" to 10L, "b.ogg" to 20L, "c.ogg" to 0L)

    @Test fun `finds the named file's own last-modified`() = assertEquals(20L, FolderLookup.pickModified(rows, "b.ogg"))
    @Test fun `an absent name is null`() = assertNull(FolderLookup.pickModified(rows, "z.ogg"))
    @Test fun `an undated file is found with zero, not treated as absent`() = assertEquals(0L, FolderLookup.pickModified(rows, "c.ogg"))
    @Test fun `an empty folder is null`() = assertNull(FolderLookup.pickModified(emptyList(), "a.ogg"))
    @Test fun `the match is exact, not a prefix or case-folded`() {
        assertNull(FolderLookup.pickModified(rows, "A.ogg"))
        assertNull(FolderLookup.pickModified(rows, "a"))
    }
}
