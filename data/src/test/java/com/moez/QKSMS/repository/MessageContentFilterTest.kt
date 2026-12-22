package dev.octoshrimpy.quik.repository

import dev.octoshrimpy.quik.model.MessageContentFilter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageContentFilterTest {

    private fun filter(value: String, caseSensitive: Boolean = false, isRegex: Boolean = false) =
        MessageContentFilter(0, value, caseSensitive, isRegex, false)

    @Test
    fun matchesWholeWordsAnywhereInMessage() {
        assertTrue(filter("win").matches("You could\nWIN a prize"))
        assertFalse(filter("win").matches("look out of the window"))
    }

    @Test
    fun caseSensitiveOnlyMatchesSameCase() {
        assertTrue(filter("WIN", caseSensitive = true).matches("WIN a prize"))
        assertFalse(filter("WIN", caseSensitive = true).matches("win a prize"))
    }

    @Test
    fun wordsAreNotTreatedAsRegex() {
        assertFalse(filter("w.n").matches("win a prize"))
        assertTrue(filter("50% off (today").matches("get 50% off (today only"))
    }

    @Test
    fun regexMustMatchTheWholeMessage() {
        assertTrue(filter("win.*", isRegex = true).matches("win a prize"))
        assertFalse(filter("win", isRegex = true).matches("win a prize"))
    }

    @Test
    fun invalidRegexMatchesNothing() =
        assertFalse(filter("win (", isRegex = true).matches("win ("))

}
