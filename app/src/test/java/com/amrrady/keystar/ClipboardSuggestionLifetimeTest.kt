package com.amrrady.keystar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardSuggestionLifetimeTest {

    @Test
    fun aCopyArmsTheChip() {
        val l = ClipboardSuggestionLifetime()
        assertFalse(l.isOfferable)
        l.onCopied("hello world")
        assertTrue(l.isOfferable)
        assertEquals("hello world", l.text)
    }

    @Test
    fun shownThenDismissedIsNeverOfferedAgain() {
        val l = ClipboardSuggestionLifetime()
        l.onCopied("hello world")
        l.onChipRendered()
        l.onKeyboardHidden()
        assertFalse("a showing that was dismissed must not come back", l.isOfferable)
        assertNull(l.text)
    }

    @Test
    fun shownAndDismissedStaysGoneAcrossRepeatedShows() {
        val l = ClipboardSuggestionLifetime()
        l.onCopied("hello world")
        l.onChipRendered()
        l.onKeyboardHidden()
        l.onKeyboardHidden()
        assertFalse(l.isOfferable)
    }

    @Test
    fun usingTheChipClearsIt() {
        val l = ClipboardSuggestionLifetime()
        l.onCopied("hello world")
        l.onChipRendered()
        l.onChipUsed()
        assertFalse(l.isOfferable)
        l.onKeyboardHidden()
        assertFalse(l.isOfferable)
    }

    @Test
    fun aFreshCopyReArmsAfterUse() {
        val l = ClipboardSuggestionLifetime()
        l.onCopied("first")
        l.onChipRendered()
        l.onChipUsed()
        l.onCopied("second")
        assertTrue(l.isOfferable)
        assertEquals("second", l.text)
    }

    @Test
    fun aFreshCopyReArmsInTheSameSession() {
        val l = ClipboardSuggestionLifetime()
        l.onCopied("first")
        l.onChipRendered()
        l.onCopied("second")
        assertTrue(l.isOfferable)
        assertEquals("second", l.text)
    }

    @Test
    fun typingConsumesTheChip() {
        val l = ClipboardSuggestionLifetime()
        l.onCopied("hello world")
        l.onTypedKey()
        assertFalse(l.isOfferable)
    }

    @Test
    fun aCopyThatNeverShowedSurvivesADismissal() {
        // Copied while he was already typing, so the chip was suppressed for that session.
        val l = ClipboardSuggestionLifetime()
        l.onCopied("hello world")
        l.onKeyboardHidden()
        assertTrue("a copy that never got its showing still gets one later", l.isOfferable)
        l.onChipRendered()
        l.onKeyboardHidden()
        assertFalse(l.isOfferable)
    }

    @Test
    fun blankCopiesAreIgnored() {
        val l = ClipboardSuggestionLifetime()
        l.onCopied("   ")
        assertFalse(l.isOfferable)
        l.onCopied("real")
        l.onCopied("")
        assertEquals("real", l.text)
    }

    @Test
    fun renderingWithoutACopyDoesNothing() {
        val l = ClipboardSuggestionLifetime()
        l.onChipRendered()
        l.onKeyboardHidden()
        assertFalse(l.isOfferable)
        assertEquals(ClipboardSuggestionLifetime.State.IDLE, l.state)
    }
}
