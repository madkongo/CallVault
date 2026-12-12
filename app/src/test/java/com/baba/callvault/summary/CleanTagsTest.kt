/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.summary

import com.baba.callvault.data.transcripts.TagName
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #295 (BabApps #441, G11-D): suggested tags are told apart by [TagName.key], so Turkish case never makes two chips. */
@RunWith(RobolectricTestRunner::class) // org.json is a stub on the plain JVM
@Config(sdk = [35])
class CleanTagsTest {

    private fun summaryWithTags(vararg tags: String): String {
        val list = tags.joinToString(",") { "\"$it\"" }
        return """
            {"intent": "x", "summary": "A call.", "keyPoints": [], "decisions": [], "actionItems": [], "keyFacts": [],
             "tags": [$list]}
        """.trimIndent()
    }

    @Test
    fun `dotted capital I and plain i give one suggested tag`() {
        val parsed = CallSummary.parse(summaryWithTags("İnşaat", "inşaat"))!!
        assertEquals(listOf("İnşaat"), parsed.tags)
    }

    @Test
    fun `dotless i and plain i give one suggested tag`() {
        val parsed = CallSummary.parse(summaryWithTags("ınşaat", "inşaat", "Work"))!!
        assertEquals(listOf("ınşaat", "Work"), parsed.tags)
    }

    @Test
    fun `ordinary case duplicates still collapse to the first spelling`() {
        val parsed = CallSummary.parse(summaryWithTags("NDA", "nda", "Nda"))!!
        assertEquals(listOf("NDA"), parsed.tags)
    }

    @Test
    fun `the add-tag offer hides a known tag the recording already has in any Turkish case`() {
        // PlaybackScreen's add-tag dialog offers known tags not yet on the recording. A ROOT-lowercased spelling
        // ("i" + U+0307) is the same tag as "İnşaat" by TagName.key, and must not be offered again.
        val decomposed = "i̇nşaat"
        assertEquals(listOf("Work"), TagName.notYetOn(known = listOf("İnşaat", "Work"), current = listOf(decomposed)))
        assertEquals(listOf("Work"), TagName.notYetOn(known = listOf("ınşaat", "Work"), current = listOf("İNŞAAT")))
    }
}
