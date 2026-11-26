package com.baba.callvault.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class ShellArgTest {
    @Test
    fun wrapsInSingleQuotes() = assertEquals("'abc'", ShellArg.quote("abc"))

    @Test
    fun aQuoteInsideCannotEndTheQuote() = assertEquals("'it'\\''s'", ShellArg.quote("it's"))

    @Test
    fun shellMetacharactersStayLiteral() = assertEquals("'a; rm -rf / \$(x) `y` \"z\"'", ShellArg.quote("a; rm -rf / \$(x) `y` \"z\""))

    @Test
    fun emptyIsAnEmptyWord() = assertEquals("''", ShellArg.quote(""))
}
