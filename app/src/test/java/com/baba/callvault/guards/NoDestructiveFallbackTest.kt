/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G17-C (N2-047, BabApps #447): no Room database in main may have a destructive fallback. Room applies
 * `fallbackToDestructiveMigration` to a DOWNGRADE too, so an older build that opens a newer file drops every table: the merge
 * manifests, the pending user deletes, the repair queue. Every version step is a migration (the chain tests), and a newer file is
 * refused before Room opens it (SchemaGuard). Absolute: no baseline, any call in code fails.
 */
class NoDestructiveFallbackTest {

    object Scanner {
        private val call = Regex("""\bfallbackToDestructiveMigration\w*\s*\(""")

        fun scan(src: String): List<Hit> {
            val cl = GuardKit.clean(src)
            return call.findAll(cl.masked).map { cl.hit(it.range.first) }.toList()
        }
    }

    @Test
    fun noDatabaseInMainHasADestructiveFallback() {
        val hits = GuardKit.mainSources().flatMap { (path, src) -> Scanner.scan(src).map { "$path:${it.line}: ${it.text}" } }
        assertTrue(
            "A destructive fallback wipes the user's data on a downgrade (N2-047). Write a migration instead:\n" + hits.joinToString("\n"),
            hits.isEmpty(),
        )
    }

    @Test
    fun theScannerTripsOnEveryFormButNotOnCommentsOrStrings() {
        val sample = """
            val a = Room.databaseBuilder(c, X::class.java, "x.db").fallbackToDestructiveMigration(dropAllTables = true).build()
            val b = builder.fallbackToDestructiveMigrationOnDowngrade(true)
            val c = builder.fallbackToDestructiveMigrationFrom(true, 1, 2)
            // fallbackToDestructiveMigration(true) in a comment
            val s = "fallbackToDestructiveMigration(true)"
        """.trimIndent()
        assertEquals(3, Scanner.scan(sample).size)
    }
}
