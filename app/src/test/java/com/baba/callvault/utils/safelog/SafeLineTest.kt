package com.baba.callvault.utils.safelog

import com.baba.callvault.utils.safelog.templates.RecorderLines
import com.baba.callvault.utils.safelog.templates.WriterLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** G12-B2 F0a (BabApps #484, design W3-G12B2 §1.1, §10): how a line renders. */
class SafeLineTest {

    @Test
    fun eachPlaceholderTakesTheNextArgument() {
        assertEquals("a 1 b 2 c", TemplateText.render("a {} b {} c", listOf("1", "2")))
        assertEquals(2, TemplateText.placeholders("a {} b {} c"))
        assertEquals(0, TemplateText.placeholders("no placeholder {"))
    }

    @Test
    fun aMissingArgumentPrintsAMarkAndSpareOnesACount() {
        assertEquals("a 1 b {?} c", TemplateText.render("a {} b {} c", listOf("1")))
        assertEquals("a 1 [+2]", TemplateText.render("a {}", listOf("1", "Dana", "Cohen")))
        assertEquals("{?}{?}", TemplateText.render("{}{}", emptyList()))
    }

    /** Single pass (security L7): an argument holding `{}` is text, never a placeholder, so it cannot pull in the next one. */
    @Test
    fun anArgumentHoldingAPlaceholderStaysText() {
        assertEquals("x {} y {?}", TemplateText.render("x {} y {}", listOf("{}")))
        assertEquals("{} {}", TemplateText.render("{} {}", listOf("{}", "{}")))
    }

    @Test
    fun aLineRendersItsTemplateWithItsArguments() {
        val line = SafeLine.of(WriterLines.VOCABULARY_HASH_MISMATCH, Arg.bytes(123))
        assertEquals("framework vocabulary not used: its hash does not match this build (123 bytes); skeletons print placeholders only", line.render())
        assertEquals(line.render(), line.toString())
        assertSame(WriterLines.VOCABULARY_HASH_MISMATCH, line.template)
        assertEquals("<word> [+1]", SafeLine.of(RecorderLines.UNTRUSTED_TEXT, Arg.skeleton("Dana"), Arg.count(5)).render())
        assertEquals("{?}", SafeLine.of(RecorderLines.UNTRUSTED_TEXT).render())
    }

    /** The vararg is copied (general review LOW): changing the caller's array later cannot change the line. */
    @Test
    fun theArgumentsAreCopied() {
        val args = arrayOf(Arg.count(1))
        val line = SafeLine.of(RecorderLines.UNTRUSTED_TEXT, *args)
        args[0] = Arg.count(2)
        assertEquals("1", line.render())
    }

    @Test
    fun aNestedLineRendersInPlace() {
        val inner = SafeLine.of(RecorderLines.UNTRUSTED_TEXT, Arg.count(7))
        assertEquals("7", SafeLine.of(RecorderLines.UNTRUSTED_TEXT, Arg.line(inner)).render())
    }
}
